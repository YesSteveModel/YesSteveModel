package com.elfmcys.ysm.model.resource.client.remote;

import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.SharedBuffer;
import com.elfmcys.ysm.format.container.AssetContainerView.ChunkInfo;
import com.elfmcys.ysm.format.container.ChunkDecoding;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.DerivedStorageWork;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Location;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool;
import com.elfmcys.ysm.natives.storage.NativeArtifactIndex.ExactKind;
import com.elfmcys.ysm.natives.storage.StorageResult;
import com.elfmcys.ysm.util.CleanupFailures;

import java.io.Closeable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Each queued write owns its bytes independently of the transient handoff and the originating connection. */
final class RemoteChunkWrites {
    record Verified(SharedBuffer encoded, SharedBuffer decoded) {
        static Verified decode(SharedBuffer stored, ChunkInfo chunk) throws IOException {
            if (ChunkDecoding.isZstd(chunk))
                return new Verified(stored,
                    SharedBuffer.adopt(ChunkDecoding.decodeZstd(stored, chunk, BufferType.NATIVE)));
            ChunkDecoding.validateDirectPayload(stored, chunk);
            return new Verified(stored, stored);
        }
    }

    private record Handoff(WriteTask owner, Verified bytes) {
    }

    private final AtomicSharedCache cache;
    private final AtomicSharedCache.AtomicMove move;
    private final LinkedHashMap<String, Handoff> inFlightWrites = new LinkedHashMap<>();
    private static final int MAXIMUM_HANDOFFS = 128;

    RemoteChunkWrites(AtomicSharedCache cache, AtomicSharedCache.AtomicMove move) {
        this.cache = cache;
        this.move = move;
    }

    synchronized Verified find(String key) {
        var handoff = inFlightWrites.get(key);
        return handoff == null ? null : handoff.bytes();
    }

    void offer(String key, Verified bytes) {
        submit(Map.of(key, bytes));
    }

    /** Takes ownership of one verified transfer. A rejected page never retains the other pages' buffers. */
    void offerAll(Map<String, Verified> verified) {
        if (verified.isEmpty())
            return;
        if (verified.size() <= StorageResult.MAXIMUM_ROWS) {
            submit(verified);
            return;
        }
        var entries = verified.entrySet().iterator();
        while (entries.hasNext()) {
            var page = new LinkedHashMap<String, Verified>();
            while (entries.hasNext() && page.size() < StorageResult.MAXIMUM_ROWS) {
                var entry = entries.next();
                page.put(entry.getKey(), entry.getValue());
            }
            submit(page);
        }
    }

    private void submit(Map<String, Verified> verified) {
        var task = new WriteTask(verified);
        try {
            // The queue can call discarded() under its own lock. Never submit under the handoff lock.
            if (cache.derivedWork().submit(task) == null)
                return;
            synchronized (this) {
                if (task.finished)
                    return;
                for (var entry : verified.entrySet()) {
                    inFlightWrites.put(entry.getKey(), new Handoff(task, entry.getValue()));
                    if (inFlightWrites.size() > MAXIMUM_HANDOFFS)
                        inFlightWrites.remove(inFlightWrites.keySet().iterator().next());
                }
            }
        } catch (RuntimeException failure) {
            task.discarded();
            com.elfmcys.ysm.YesSteveModel.LOGGER.warn("Cannot schedule remote chunk persistence", failure);
        } catch (Error failure) {
            task.discarded();
            throw failure;
        }
    }

    private final class WriteTask implements DerivedStorageWork.Work {
        // Evicting a handoff releases its decoded bytes even if this page is still queued.
        private final Map<String, SharedBuffer> chunks;
        private boolean finished;

        WriteTask(Map<String, Verified> verified) {
            chunks = new LinkedHashMap<>(verified.size());
            verified.forEach((key, value) -> chunks.put(key, value.encoded()));
        }

        @Override
        public void discarded() {
            synchronized (RemoteChunkWrites.this) {
                finished = true;
                for (var key : chunks.keySet()) {
                    var handoff = inFlightWrites.get(key);
                    if (handoff != null && handoff.owner() == this)
                        inFlightWrites.remove(key);
                }
            }
        }

        @Override
        public void run(AtomicSharedCache.CommitGate gate) throws IOException {
            try {
                persist(gate);
            } finally {
                discarded();
            }
        }

        private void persist(AtomicSharedCache.CommitGate gate) throws IOException {
            // Reserve the full list before acquiring any handle. Each live staging pins the cache root.
            var staged = new ArrayList<AtomicSharedCache.Staging>(chunks.size());
            try (Closeable cleanup = () -> closeStaged(staged)) {
                var locations = new LinkedHashMap<String, Location>();
                for (var entry : chunks.entrySet()) {
                    var staging = cache.reserve(Pool.CHUNK);
                    staged.add(staging);
                    locations.put(entry.getKey(), staging.location());
                    var input = entry.getValue().nio();
                    while (input.hasRemaining())
                        staging.file().write(input);
                }
                cache.publishBatch(staged, move, replace -> gate.commit(() -> {
                    replace.run();
                    cache.remoteIndex().publishMany(ExactKind.CHUNK, locations);
                }));
            }
        }
    }

    private static void closeStaged(List<AtomicSharedCache.Staging> staged) throws IOException {
        Throwable failure = null;
        for (int i = staged.size() - 1; i >= 0; --i) {
            try {
                staged.get(i).close();
            } catch (IOException | RuntimeException | Error next) {
                failure = CleanupFailures.merge(failure, next);
            }
        }
        if (failure instanceof IOException io)
            throw io;
        CleanupFailures.throwCleanupFailure(failure);
    }
}
