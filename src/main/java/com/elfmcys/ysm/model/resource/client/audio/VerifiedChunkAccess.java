package com.elfmcys.ysm.model.resource.client.audio;

import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.SharedBuffer;
import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.schema.model.views.SoundMedia;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.resource.client.SoundSource;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkFetcher;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelContent;

import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;

/**
 * One admitted playback's sequential capability for an exact representation and media item.
 *
 * <p>
 * <b>Invariant:</b> Each cursor requests indices from zero in order, with one pending request and at most two delivered
 * chunks. Captured content and fetcher identity cannot authorize another media item or replacement connection. Restart
 * creates a fresh cursor only after complete input consumption and release.
 *
 * <p>
 * <b>Ownership:</b> A successful interest transfers one Chunk to its receiver. Cursor close cancels pending interest
 * but does not close chunks already delivered. Chunk close returns its window slot; shared backing can remain alive
 * through other references. Playback, target and transfer have separate ends.
 *
 * <p>
 * <b>Seam:</b> [exact sequential audio reads](docs/architecture/model-management/audio/overview.md#接纳与读取).
 */
public final class VerifiedChunkAccess implements AutoCloseable {
    private final ModelFileIdentity representation;
    private final SoundMedia media;
    private SharedBuffer firstChunk;
    private ChunkReader reader;
    private final Executor ownerExecutor;
    private final Runnable recordDelivery;
    private final TraceContext trace;
    private int nextIndex;
    private int heldChunks;
    private Interest active;
    private volatile boolean sealed;

    private VerifiedChunkAccess(ModelFileIdentity representation, SoundMedia media, SharedBuffer firstChunk,
        ChunkReader reader, Executor ownerExecutor, Runnable recordDelivery, TraceContext trace) {
        this.representation = representation;
        this.media = media;
        this.firstChunk = firstChunk;
        this.reader = reader;
        this.ownerExecutor = ownerExecutor;
        this.recordDelivery = recordDelivery;
        this.trace = trace;
    }

    public static VerifiedChunkAccess create(SoundSource source, ModelContent content, RemoteChunkFetcher fetcher,
        Executor workers, Executor ownerExecutor) throws AssetLoadException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(content, "content");
        Objects.requireNonNull(workers, "workers");
        Objects.requireNonNull(ownerExecutor, "ownerExecutor");
        if (!source.representation().equals(content.representation().identity())) {
            throw AssetLoadException.access("Sound access does not match the current model representation");
        }
        var media = source.media();
        var firstChunk = source.acquireFirstChunk();
        var trace = ResourceTrace.current();
        if (content instanceof RemoteModelContent remote) {
            return new VerifiedChunkAccess(source.representation(), media, firstChunk,
                (cancelled, index, completion) -> remote.requestSoundChunk(media, index, fetcher, workers, completion),
                ownerExecutor, remote::recordDelivery, trace);
        }
        ChunkReader reader = (cancelled, index, completion) -> {
            workers.execute(() -> {
                final SharedBuffer bytes;
                try (var ignored = StorageTrace.use(trace)) {
                    bytes = content.chunks().readPayload(cancelled, media.chunkInfos().get(index), BufferType.NATIVE);
                    AudioResourceTrace.LOCAL_CHUNK.count(trace, media.mediaIdentity());
                } catch (Throwable failure) {
                    AudioResourceTrace.Failure.INPUT.report(trace, media.mediaIdentity(), failure);
                    completion.accept(null, failure);
                    return;
                }
                completion.accept(bytes, null);
            });
            return null;
        };
        return new VerifiedChunkAccess(source.representation(), media, firstChunk, reader, ownerExecutor, () -> {
        }, trace);
    }

    public ModelFileIdentity representation() {
        return representation;
    }

    public SoundMedia media() {
        return media;
    }

    /**
     * Starts the next sequential read without waiting for its bytes.
     *
     * @param index the next index in the media's chunk table, starting at zero
     * @param receiver returns true when it has taken ownership of the chunk; invoked outside the cursor lock
     * @return cancels this interest if its result has not been admitted
     */
    public Runnable request(int index, BiPredicate<Chunk, Throwable> receiver) {
        final Interest interest;
        synchronized (this) {
            if (sealed)
                throw new IllegalStateException("Sound chunk access is closed");
            if (index != nextIndex || index >= media.chunkInfos().size())
                throw new IllegalArgumentException("Expected sound chunk " + nextIndex + ", got " + index);
            if (active != null || heldChunks == 2)
                throw new IllegalStateException("Sound chunk window is full");
            interest = new Interest(index, Objects.requireNonNull(receiver));
            active = interest;
            nextIndex++;
        }
        try {
            ownerExecutor.execute(interest::start);
        } catch (RuntimeException | Error failure) {
            AudioResourceTrace.Failure.INPUT.report(trace, media.mediaIdentity(), failure);
            interest.complete(null, failure);
        }
        return interest::cancel;
    }

    public synchronized VerifiedChunkAccess restart() {
        if (sealed || active != null || heldChunks != 0 || nextIndex != media.chunkInfos().size())
            throw new IllegalStateException("Sound chunk access can restart only after complete consumption");
        var restarted =
            new VerifiedChunkAccess(representation, media, firstChunk, reader, ownerExecutor, recordDelivery, trace);
        seal();
        return restarted;
    }

    // A stopped backend must receive its cancel signal before any pending failure notification.
    synchronized void seal() {
        sealed = true;
        firstChunk = null;
        reader = null;
    }

    @Override
    public void close() {
        final Interest pending;
        synchronized (this) {
            seal();
            pending = active;
        }
        if (pending != null)
            pending.cancel();
    }

    private synchronized void release() {
        heldChunks--;
    }

    @FunctionalInterface
    private interface ChunkReader {
        Runnable read(BooleanSupplier cancelled, int index, BiConsumer<SharedBuffer, Throwable> completion);
    }

    private final class Interest {
        private final int index;
        private final BiPredicate<Chunk, Throwable> receiver;
        private Runnable cancelRead;

        Interest(int index, BiPredicate<Chunk, Throwable> receiver) {
            this.index = index;
            this.receiver = receiver;
        }

        void start() {
            final SharedBuffer first;
            final ChunkReader sourceReader;
            synchronized (VerifiedChunkAccess.this) {
                if (sealed || active != this)
                    return;
                first = firstChunk;
                sourceReader = reader;
            }
            if (index == 0) {
                AudioResourceTrace.PREFIX_REUSED.count(trace, media.mediaIdentity());
                complete(first, null);
                return;
            }
            final Runnable cancellation;
            try (var ignored = StorageTrace.use(trace)) {
                cancellation = sourceReader.read(() -> sealed, index, this::complete);
            } catch (RuntimeException | Error failure) {
                AudioResourceTrace.Failure.INPUT.report(trace, media.mediaIdentity(), failure);
                complete(null, failure);
                return;
            }
            synchronized (VerifiedChunkAccess.this) {
                if (active == this) {
                    cancelRead = cancellation;
                    return;
                }
            }
            if (cancellation != null)
                cancellation.run();
        }

        void complete(SharedBuffer buffer, Throwable failure) {
            final Chunk chunk;
            synchronized (VerifiedChunkAccess.this) {
                if (sealed || active != this)
                    return;
                active = null;
                cancelRead = null;
                Chunk token = null;
                if (failure == null) {
                    try {
                        token =
                            new Chunk(VerifiedChunkAccess.this, index, representation, media.mediaIdentity(), buffer);
                    } catch (RuntimeException | Error allocationFailure) {
                        AudioResourceTrace.Failure.INPUT.report(trace, media.mediaIdentity(), allocationFailure);
                        failure = allocationFailure;
                    }
                }
                chunk = token;
                if (chunk != null)
                    heldChunks++;
            }
            if (chunk == null) {
                receiver.test(null, failure);
                return;
            }
            boolean delivered = false;
            try (var ignored = StorageTrace.use(trace)) {
                delivered = receiver.test(chunk, null);
                if (delivered)
                    recordDelivery.run();
            } finally {
                if (!delivered)
                    chunk.close();
            }
        }

        void cancel() {
            final Runnable cancellation;
            synchronized (VerifiedChunkAccess.this) {
                if (active != this)
                    return;
                seal();
                active = null;
                cancellation = cancelRead;
                cancelRead = null;
            }
            try {
                if (cancellation != null)
                    cancellation.run();
            } finally {
                receiver.test(null, new CancellationException("Sound chunk interest was cancelled"));
            }
        }
    }

    public static final class Chunk implements AutoCloseable {
        private final VerifiedChunkAccess owner;
        private final int index;
        private final ModelFileIdentity representation;
        private final Hash256 mediaIdentity;
        private SharedBuffer buffer;

        private Chunk(VerifiedChunkAccess owner, int index, ModelFileIdentity representation, Hash256 mediaIdentity,
            SharedBuffer buffer) {
            this.owner = owner;
            this.index = index;
            this.representation = representation;
            this.mediaIdentity = mediaIdentity;
            this.buffer = Objects.requireNonNull(buffer, "buffer");
        }

        public int index() {
            return index;
        }

        public ModelFileIdentity representation() {
            return representation;
        }

        public Hash256 mediaIdentity() {
            return mediaIdentity;
        }

        public synchronized SharedBuffer acquireBuffer() {
            if (buffer == null) {
                throw new IllegalStateException("Sound chunk is closed");
            }
            return buffer;
        }

        /** Borrowed read-only bytes valid until this chunk is closed. */
        public synchronized java.nio.ByteBuffer borrowBuffer() {
            if (buffer == null) {
                throw new IllegalStateException("Sound chunk is closed");
            }
            var data = buffer.nio();
            return data.asReadOnlyBuffer().order(data.order());
        }

        @Override
        public synchronized void close() {
            if (buffer == null) {
                return;
            }
            buffer = null;
            owner.release();
        }
    }
}
