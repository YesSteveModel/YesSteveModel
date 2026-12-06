package com.elfmcys.ysm.model.resource.client.remote;

import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.SharedBuffer;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceCounter;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.format.container.AssetContainerView.ChunkInfo;
import com.elfmcys.ysm.format.schema.file.ChunkDataSource;
import com.elfmcys.ysm.format.schema.model.RenderTargetChunkPlan;
import com.elfmcys.ysm.proto.mixel.manifest.asset.PBRTextureSetProto;
import com.elfmcys.ysm.format.schema.model.views.SoundMedia;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.ModelRepresentation;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkWrites.Verified;
import com.elfmcys.ysm.model.storage.ContentStorageBinding;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import com.elfmcys.ysm.format.AssetLoadException;
import java.util.function.Supplier;
import java.util.ArrayList;

/**
 * Verified remote metadata with cache-first, on-demand chunk access.
 */
public final class RemoteModelContent implements ModelContent {
    private static final TraceCounter RECOVERED_REQUIRED_CHUNK =
        TraceCounter.error(TraceCategory.RESOURCE, 58, "target-cache-err");

    private final ModelRepresentation representation;
    private final ChunkDataSource chunks;
    private final ChunkDataSource cachedChunks;
    private final RemoteModelStore store;
    private final ContentStorageBinding storageBinding;

    RemoteModelContent(ModelRepresentation representation, ChunkDataSource chunks, ChunkDataSource cachedChunks,
        RemoteModelStore store) {
        this.representation = Objects.requireNonNull(representation, "representation");
        this.chunks = Objects.requireNonNull(chunks, "chunks");
        this.cachedChunks = Objects.requireNonNull(cachedChunks, "cachedChunks");
        this.store = Objects.requireNonNull(store, "store");
        storageBinding = store.storageBinding();
    }

    @Override
    public ContentStorageBinding storageBinding() {
        return storageBinding;
    }

    @Override
    public ModelRepresentation representation() {
        return representation;
    }

    @Override
    public ChunkDataSource chunks() {
        return chunks;
    }

    public Runnable requestSoundChunk(SoundMedia sound, int index, RemoteChunkFetcher fetcher, Executor workers,
        BiConsumer<SharedBuffer, Throwable> completion) {
        return store.requestChunk(this, sound.chunkInfos().get(index), fetcher, workers, completion);
    }

    public void recordDelivery() {
        store.recordDelivery(representation.containerId());
    }

    public Optional<ModelContent> cachedImage(AssetContainerView.ChunkInfo chunk) throws IOException {
        var value = store.handoff(chunk);
        if (value != null)
            return Optional.of(new CachedModelContent(representation,
                new VerifiedChunks(cachedChunks, Map.of(chunk.type(), value)), storageBinding));
        return store.indexed(chunk) ? Optional.of(this) : Optional.empty();
    }

    public ChunkDataSource acceptImage(AssetContainerView.ChunkInfo chunk, UniBuffer bytes) throws IOException {
        var verified = store.acceptChunk(chunk, bytes.share());
        return new VerifiedChunks(cachedChunks, Map.of(chunk.type(), verified));
    }

    public ChunkProbe probeTarget(String targetId, PBRTextureSetProto components, BooleanSupplier cancelled,
        boolean recoverCorrupt) throws IOException {
        return probeTarget(targetId, components, cancelled, failure -> recoverCorrupt);
    }

    ChunkProbe probeTarget(String targetId, PBRTextureSetProto components, BooleanSupplier cancelled,
        Predicate<AssetLoadException> recoverCorrupt) throws IOException {
        var trace = ResourceTrace.current();
        String probingChunk = null;
        try {
            var view = representation.view();
            var required = RenderTargetChunkPlan.chunksForTexture(view, view.requireRenderTarget(targetId), components);
            AssetLoadException damaged = null;
            var hits = new LinkedHashMap<String, Verified>();
            var missing = new ArrayList<ChunkInfo>();
            for (var chunk : required) {
                checkCancelled(cancelled);
                probingChunk = chunk.type();
                Verified value;
                try {
                    value = store.probeChunk(chunk);
                } catch (AssetLoadException failure) {
                    if (!RemoteModelStore.recoverableCorruption(failure) || !recoverCorrupt.test(failure))
                        throw failure;
                    trace.countError(RECOVERED_REQUIRED_CHUNK, 1, failure,
                        () -> targetChunkIdentity(targetId, chunk.type()));
                    damaged = failure;
                    value = null;
                }
                if (value == null)
                    missing.add(chunk);
                else
                    hits.put(chunk.type(), value);
            }
            probingChunk = null;
            checkCancelled(cancelled);
            return new ChunkProbe(this, hits, missing, damaged);
        } catch (IOException | RuntimeException | Error failure) {
            if (!(failure instanceof CancellationException))
                ResourceTrace.error(trace, "remote_target_cache_load", targetChunkIdentity(targetId, probingChunk),
                    failure);
            throw failure;
        }
    }

    private String targetChunkIdentity(String targetId, String chunkType) {
        return representation.containerId() + "/" + targetId + (chunkType == null ? "" : "/" + chunkType);
    }

    static void checkCancelled(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean())
            throw new CancellationException("Remote preparation was cancelled");
    }

    /** The owner's representation must remain retained through probing and transfer. */
    public static final class ChunkProbe {
        private final RemoteModelContent source;
        private final Map<String, Verified> hits;
        private final List<ChunkInfo> missing;
        private final AssetLoadException damaged;

        ChunkProbe(RemoteModelContent source, Map<String, Verified> hits, List<ChunkInfo> missing,
            AssetLoadException damaged) {
            this.source = source;
            this.hits = Map.copyOf(hits);
            this.missing = List.copyOf(missing);
            this.damaged = damaged;
        }

        public List<ChunkInfo> missing() {
            return missing;
        }

        AssetLoadException offlineFailure() {
            return damaged;
        }

        public RemoteModelContent prepared() {
            if (!missing.isEmpty())
                throw new IllegalStateException("Required chunks are still missing");
            return withVerified(hits);
        }

        /** Starts only the outstanding transfer. Cancellation withdraws this request from its transport. */
        public PendingFetch fetch(RemoteChunkFetcher fetcher, Executor workers, BooleanSupplier cancelled,
            BiConsumer<RemoteModelContent, Throwable> completion) {
            return source.store.fetchMissing(this, fetcher, workers, cancelled, completion);
        }

        RemoteModelContent finish(Map<String, SharedBuffer> received, BooleanSupplier cancelled) throws IOException {
            var complete = new LinkedHashMap<>(hits);
            for (var chunk : missing) {
                checkCancelled(cancelled);
                var stored = received.get(chunk.type());
                if (stored == null)
                    throw AssetLoadException.content("Missing transferred chunk: " + chunk.type());
                var value = source.store.acceptChunk(chunk, stored);
                complete.put(chunk.type(), value);
            }
            checkCancelled(cancelled);
            return withVerified(complete);
        }

        private RemoteModelContent withVerified(Map<String, Verified> complete) {
            return new RemoteModelContent(source.representation, new VerifiedChunks(null, Map.copyOf(complete)),
                source.cachedChunks, source.store);
        }

        com.elfmcys.ysm.model.domain.ModelFileIdentity identity() {
            return source.representation.identity();
        }
    }

    @FunctionalInterface
    public interface PendingFetch {
        /** True if the transport was cancelled while still waiting for remote bytes. */
        boolean cancel();
    }

    @Override
    public PreparationInputs retainPreparationInputs() throws IOException {
        var metadata = representation.acquire();
        try {
            return PreparationInputs.adopt(new RemoteModelContent(metadata, chunks, cachedChunks, store));
        } catch (Throwable failure) {
            metadata.close();
            throw failure;
        }
    }

    /** Grants an admitted transfer after the worker has established its exact missing set. */
    public interface NetworkAuthority {
        /** Decide whether this recoverable corruption can be treated as missing. */
        boolean canRecoverCorruption(AssetLoadException failure);

        void startNetwork(Supplier<Runnable> start, Runnable missing);

        /** Seals the offline corruption when an admitted transfer will no longer run. */
        default void recordOfflineCorruption(AssetLoadException failure) {}
    }

    /** Retains metadata through the last worker callback. A null success denotes confirmed offline absence. */
    public Runnable prepareTarget(BooleanSupplier cancelled, String targetId, PBRTextureSetProto components,
        Supplier<RemoteChunkFetcher> fetcher, NetworkAuthority authority, Executor workers,
        BiConsumer<RemoteModelContent, Throwable> completion) {
        return store.prepareTarget(this, targetId, components, cancelled, fetcher, authority, workers, completion);
    }

    private record VerifiedChunks(ChunkDataSource fallback, Map<String, Verified> verified) implements ChunkDataSource {
        @Override
        public SharedBuffer readPayload(ChunkInfo chunk, BufferType type) throws IOException {
            var value = verified.get(chunk.type());
            if (value == null && fallback == null)
                throw AssetLoadException.content("Chunk outside the verified target: " + chunk.type());
            return value == null ? fallback.readPayload(chunk, type) : asType(value.decoded(), type);
        }

        @Override
        public SharedBuffer readStoredVerified(ChunkInfo chunk, BufferType type) throws IOException {
            var value = verified.get(chunk.type());
            if (value == null && fallback == null)
                throw AssetLoadException.content("Chunk outside the verified target: " + chunk.type());
            return value == null ? fallback.readStoredVerified(chunk, type) : asType(value.encoded(), type);
        }
    }

    static SharedBuffer asType(SharedBuffer value, BufferType type) {
        return type == BufferType.NATIVE ? value.shareNative() : value.shareArray();
    }

    private record CachedModelContent(ModelRepresentation representation, ChunkDataSource chunks,
        ContentStorageBinding storageBinding) implements ModelContent {
    }
}
