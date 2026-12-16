package com.elfmcys.ysm.model.resource.client.remote;

import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.diagnostics.TraceCounter;

import com.elfmcys.ysm.model.session.client.RemoteMetadataStore;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.BufferStorage;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.SharedBuffer;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.container.AssetContainerConstant;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.proto.mixel.manifest.asset.PBRTextureSetProto;
import com.elfmcys.ysm.format.schema.file.ChunkDataSource;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelRepresentation;
import com.elfmcys.ysm.model.resource.client.audio.AudioResourceTrace;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkWrites.Verified;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelContent.ChunkProbe;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.CacheDirectoryGuard;
import com.elfmcys.ysm.model.storage.CacheRegion;
import com.elfmcys.ysm.model.storage.ContentStorageBinding;
import com.elfmcys.ysm.model.storage.ModelStorageInfra;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.ExactFile;
import com.elfmcys.ysm.natives.storage.StorageResult;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool;
import com.elfmcys.ysm.natives.storage.NativeArtifactIndex.ExactKind;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import java.util.function.Supplier;
import com.elfmcys.ysm.model.storage.CacheReadFailure;

/**
 * Stores validated exact metadata and chunks in one guarded remote cache region.
 *
 * <p>
 * <b>Invariant:</b> Metadata admission establishes the prefix's structure, identity and references; unread payloads
 * still require their own verified read. Validated cache bytes carry no grants or session eligibility. Network fetchers
 * remain request inputs and do not become persistent content authority.
 *
 * <p>
 * <b>Execution:</b> Metadata probes and commits use synchronous local I/O. Directory guards check the observed
 * operation, not arbitrary later path mutation. The storage owner must preserve its directory identity for the
 * operation; a source admitted earlier can still fail during a later read.
 *
 * <p>
 * <b>Seam:</b> [exact remote storage](docs/architecture/model-management/storage/overview.md#精确缓存与持久工作).
 */
public final class RemoteModelStore implements AutoCloseable, RemoteMetadataStore {
    private static final TraceCounter SOUND_CACHE_FAILURE =
        TraceCounter.error(TraceCategory.RESOURCE, 59, "sound-cache-load");

    private final RemoteChunkWrites writes;
    private final AtomicSharedCache.AtomicMove atomicMove;

    private final Path root;
    private final CacheRegion region;
    private final boolean ownsRegion;
    private final AtomicSharedCache cache;
    private final CacheReadObserver afterCacheRead;
    private final com.elfmcys.ysm.model.storage.StorageIndex<com.elfmcys.ysm.natives.storage.NativeCacheRemote> index;
    private java.util.function.LongSupplier deliveryClock = () -> java.time.Instant.now().getEpochSecond();
    private final Map<ChunkFlightKey, ChunkFlight> chunkFlights = new HashMap<>();
    private final java.util.Set<CompletableFuture<Void>> targetTransfers = new java.util.HashSet<>();
    private boolean closed;

    public RemoteModelStore(Path root) throws IOException {
        this(root, AtomicSharedCache.AtomicReplacement::run, ignored -> {
        });
    }

    RemoteModelStore(Path root, AtomicSharedCache.AtomicMove atomicMove, CacheReadObserver afterCacheRead)
        throws IOException {
        this(root, atomicMove, afterCacheRead, null);
    }

    private RemoteModelStore(Path root, AtomicSharedCache.AtomicMove atomicMove, CacheReadObserver afterCacheRead,
        CacheRegion region) throws IOException {
        var configuredRoot = root.toAbsolutePath().normalize();
        var guard = region == null ? CacheDirectoryGuard.open(configuredRoot) : region.cache().guard();
        this.root = guard.root();
        this.ownsRegion = region == null;
        this.region = ownsRegion ? new CacheRegion(this.root, guard) : region;
        this.cache = this.region.cache();
        this.atomicMove = atomicMove;
        this.writes = new RemoteChunkWrites(cache, atomicMove);
        this.afterCacheRead = Objects.requireNonNull(afterCacheRead, "afterCacheRead");
        this.index = this.region.cache().remoteIndex();
        if (!Files.isWritable(this.root)) {
            throw AssetLoadException.access("Remote model store is not writable: " + this.root);
        }
    }

    public static RemoteModelStore create(ModelStorageInfra storage) throws IOException {
        return new RemoteModelStore(storage.remote().root(), AtomicSharedCache.AtomicReplacement::run, ignored -> {
        }, storage.remote());
    }

    ContentStorageBinding storageBinding() {
        return ContentStorageBinding.remote(region);
    }

    public Path root() {
        return root;
    }

    public void publishChunk(AssetContainerView.ChunkInfo chunk, byte[] storedBytes) throws IOException {
        publishChunk(chunk, ArrayBuffer.borrow(storedBytes));
    }

    public void publishChunk(AssetContainerView.ChunkInfo chunk, UniBuffer storedBytes) throws IOException {
        acceptChunk(chunk, storedBytes.share());
    }

    Verified acceptChunk(AssetContainerView.ChunkInfo chunk, SharedBuffer stored) throws IOException {
        requireOpen();
        var key = chunkKey(chunk);
        var verified = Verified.decode(stored, chunk);
        writes.offer(key, verified);
        return verified;
    }

    void acceptChunks(List<AssetContainerView.ChunkInfo> missing, Map<String, SharedBuffer> received,
        Map<String, Verified> complete, BooleanSupplier cancelled) throws IOException {
        requireOpen();
        var persist = new LinkedHashMap<String, Verified>();
        for (var chunk : missing) {
            RemoteModelContent.checkCancelled(cancelled);
            var stored = received.get(chunk.type());
            if (stored == null)
                throw AssetLoadException.content("Missing transferred chunk: " + chunk.type());
            // Different chunk types may name the same representation. Verify every transfer before deduplicating.
            var key = chunkKey(chunk);
            var verified = Verified.decode(stored, chunk);
            complete.put(chunk.type(), verified);
            persist.put(key, verified);
        }
        RemoteModelContent.checkCancelled(cancelled);
        requireOpen();
        writes.offerAll(persist);
    }

    /**
     * Reads one exact metadata cache entry without calling a network fetcher.
     *
     * @param identity the non-null exact model/container/manifest tuple
     * @return empty for missing or invalid cached metadata; otherwise content bound to this storage region
     * @throws IOException if the read was interrupted, closed, or its channel could not close
     */
    public Optional<RemoteModelContent> probeMetadata(ModelFileIdentity identity) throws IOException {
        return probeMetadata(identity, "unpublished model");
    }

    @Override
    public Optional<RemoteModelContent> probeMetadata(ModelFileIdentity identity, String modelPath) throws IOException {
        requireOpen();
        Objects.requireNonNull(identity, "identity");
        try {
            var path = metadataPath(identity);
            try (var metadataPrefix = read(path, BufferType.NATIVE)) {
                var content = validateMetadata(identity, metadataPrefix, modelPath);
                return Optional.of(content);
            }
        } catch (IOException invalid) {
            CacheReadFailure.miss(identity, invalid);
            return Optional.empty();
        }
    }

    /**
     * Validates the exact metadata prefix before atomically publishing its cache file. Success does not establish
     * complete model-body availability or content activation.
     *
     * @param identity the non-null expected model/container/manifest tuple
     * @param metadataPrefix the non-null complete prefix borrowed through validation and persistence
     * @return the validated content bound to this cache region
     * @throws IOException if content admission or persistent replacement fails
     */
    public RemoteModelContent commitMetadataPrefix(ModelFileIdentity identity, UniBuffer metadataPrefix)
        throws IOException {
        return commitMetadataPrefix(identity, metadataPrefix, "unpublished model");
    }

    @Override
    public RemoteModelContent commitMetadataPrefix(ModelFileIdentity identity, UniBuffer metadataPrefix,
        String modelPath) throws IOException {
        requireOpen();
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(metadataPrefix, "metadataPrefix");
        if (metadataPrefix.size() <= 0 || metadataPrefix.size() > AssetContainerConstant.MAX_FILE_SIZE) {
            throw AssetLoadException.content("Remote metadata prefix size is invalid");
        }
        var content = validateMetadata(identity, metadataPrefix, modelPath);
        try {
            publishMetadata(identity, metadataPrefix, modelPath);
        } catch (IOException | SecurityException access) {
            content.representation().close();
            throw AssetLoadException.access("Failed to commit remote metadata prefix", access);
        } catch (RuntimeException | Error failure) {
            content.representation().close();
            throw failure;
        }
        return content;
    }

    public RemoteModelContent openContent(ModelFileIdentity identity) throws IOException {
        return probeMetadata(identity).orElseThrow(() -> AssetLoadException.access("Remote metadata is not cached"));
    }

    Runnable prepareTarget(RemoteModelContent content, String targetId, PBRTextureSetProto components,
        BooleanSupplier cancelled, Supplier<RemoteChunkFetcher> fetcher, RemoteModelContent.NetworkAuthority authority,
        Executor workers, BiConsumer<RemoteModelContent, Throwable> completion) {
        final ModelContent.PreparationInputs inputs;
        try {
            inputs = content.retainPreparationInputs();
        } catch (IOException failure) {
            ResourceTrace.error(ResourceTrace.current(), "remote_target_load", content.sourcePath() + "/" + targetId,
                failure);
            completion.accept(null, failure);
            return () -> {
            };
        }
        var withdrawn = new AtomicBoolean();
        var active = new AtomicReference<RemoteModelContent.PendingFetch>();
        BooleanSupplier stopped = () -> withdrawn.get() || cancelled.getAsBoolean();
        var delivered = new AtomicBoolean();
        var trace = StorageTrace.capture();
        class Delivery {
            void finish(RemoteModelContent prepared, Throwable failure) {
                finish(prepared, failure, true);
            }

            void finish(RemoteModelContent prepared, Throwable failure, boolean reportFailure) {
                finish(prepared, failure, reportFailure, null);
            }

            void finishOffline(AssetLoadException failure) {
                finish(null, failure, false, failure);
            }

            private void finish(RemoteModelContent prepared, Throwable failure, boolean reportFailure,
                AssetLoadException offlineCorruption) {
                if (!delivered.compareAndSet(false, true))
                    return;
                try (inputs; var ignored = StorageTrace.bind(trace)) {
                    if (offlineCorruption != null)
                        authority.recordOfflineCorruption(offlineCorruption);
                    if (reportFailure && failure != null && !(failure instanceof CancellationException)
                        && !(failure instanceof RejectedExecutionException)) {
                        ResourceTrace.error(ResourceTrace.current(), "remote_target_load",
                            content.sourcePath() + "/" + targetId, failure);
                    }
                    completion.accept(prepared, failure);
                }
            }
        }
        var delivery = new Delivery();
        Runnable probeWork = () -> {
            try (var ignored = StorageTrace.bind(trace)) {
                var retained = (RemoteModelContent)inputs.content();
                final ChunkProbe probe;
                try {
                    probe = retained.probeTarget(targetId, components, stopped, authority::canRecoverCorruption);
                } catch (IOException | RuntimeException | Error failure) {
                    delivery.finish(null, failure, false);
                    return;
                }
                if (probe.missing().isEmpty()) {
                    delivery.finish(probe.prepared(), null);
                } else {
                    authority.startNetwork(() -> {
                        var port = fetcher.get();
                        if (port == null) {
                            delivery.finish(null, AssetLoadException.access("Remote target transfer is unavailable"),
                                false);
                            return () -> {
                            };
                        }
                        var downgrade = new AtomicBoolean();
                        var transfer = probe.fetch(port, workers, stopped, (value, failure) -> {
                            if (failure instanceof CancellationException && downgrade.get() && !stopped.getAsBoolean())
                                delivery.finishOffline(probe.offlineFailure());
                            else
                                delivery.finish(value, failure);
                        });
                        active.set(transfer);
                        if (withdrawn.get() && active.compareAndSet(transfer, null))
                            transfer.cancel();
                        return () -> {
                            downgrade.set(true);
                            if (active.compareAndSet(transfer, null))
                                transfer.cancel();
                        };
                    }, () -> delivery.finishOffline(probe.offlineFailure()));
                }
            } catch (Throwable failure) {
                delivery.finish(null, failure);
            }
        };
        final ClientResourceScheduler.QueuedTask queued;
        try {
            if (workers instanceof ClientResourceScheduler.Dispatch dispatch)
                queued = dispatch.enqueue(probeWork);
            else {
                queued = null;
                workers.execute(probeWork);
            }
        } catch (Throwable failure) {
            delivery.finish(null, failure);
            return () -> {
            };
        }
        return () -> {
            withdrawn.set(true);
            if (queued != null && queued.withdraw())
                delivery.finish(null, new CancellationException("Remote probe withdrawn"));
            var transfer = active.getAndSet(null);
            if (transfer != null)
                transfer.cancel();
        };
    }

    RemoteModelContent.PendingFetch fetchMissing(ChunkProbe probe, RemoteChunkFetcher fetcher, Executor workers,
        BooleanSupplier cancelled, BiConsumer<RemoteModelContent, Throwable> completion) {
        var trace = StorageTrace.capture();
        var expected = new HashMap<String, AssetContainerView.ChunkInfo>();
        probe.missing().forEach(chunk -> expected.put(chunk.type(), chunk));
        var received = new ConcurrentHashMap<String, SharedBuffer>();
        var transfer = fetcher.fetch(probe.identity(), probe.missing(), (chunk, bytes) -> {
            if (!sameChunk(expected.get(chunk.type()), chunk)
                || received.putIfAbsent(chunk.type(), bytes.share()) != null)
                throw AssetLoadException.content("Unexpected or duplicate remote chunk: " + chunk.type());
        });
        boolean retired;
        synchronized (this) {
            retired = closed;
            if (!retired)
                targetTransfers.add(transfer);
        }
        if (retired)
            transfer.cancel(false);
        transfer.whenComplete((unused, error) -> {
            synchronized (this) {
                targetTransfers.remove(transfer);
            }
            if (error != null) {
                completion.accept(null, unwrap(error));
                return;
            }
            try {
                workers.execute(() -> {
                    RemoteModelContent prepared;
                    try (var ignored = StorageTrace.bind(trace)) {
                        prepared = probe.finish(received, cancelled);
                    } catch (Throwable failure) {
                        completion.accept(null, failure);
                        return;
                    }
                    completion.accept(prepared, null);
                });
            } catch (RejectedExecutionException rejected) {
                completion.accept(null, rejected);
            }
        });
        return () -> transfer.cancel(false);
    }

    private static boolean sameChunk(AssetContainerView.ChunkInfo expected, AssetContainerView.ChunkInfo actual) {
        return expected != null && expected.type().equals(actual.type()) && expected.offset() == actual.offset()
            && expected.size() == actual.size() && expected.decodeSize() == actual.decodeSize()
            && expected.encoding().equals(actual.encoding()) && Arrays.equals(expected.hash(), actual.hash());
    }

    Runnable requestChunk(RemoteModelContent content, AssetContainerView.ChunkInfo chunk, RemoteChunkFetcher fetcher,
        Executor workers, BiConsumer<SharedBuffer, Throwable> completion) {
        var identity = content.representation().identity();
        var interest = new SoundInterest(completion);
        var trace = ResourceTrace.current();
        workers.execute(() -> {
            try (var ignored = StorageTrace.use(trace)) {
                if (interest.cancelled())
                    return;
                final SharedBuffer cached;
                try {
                    cached = probeSoundChunk(trace, identity, chunk, fetcher != null);
                } catch (IOException | RuntimeException | Error failure) {
                    interest.complete(null, failure);
                    return;
                }
                if (cached != null) {
                    if (trace.enabled(TraceCategory.RESOURCE))
                        AudioResourceTrace.CACHED_CHUNK.count(trace, () -> chunkIdentity(identity, chunk.type()));
                    interest.complete(cached, null);
                    return;
                }
                if (fetcher == null) {
                    interest.complete(null, AssetLoadException.access("Remote sound chunk is missing"));
                    return;
                }
                try {
                    ChunkFlight start = null;
                    synchronized (this) {
                        requireOpen();
                        if (interest.cancelled())
                            return;
                        var key = new ChunkFlightKey(identity, chunk, fetcher);
                        var flight = chunkFlights.get(key);
                        if (flight == null) {
                            start = new ChunkFlight(key, chunk, workers, trace);
                            flight = start;
                            chunkFlights.put(key, flight);
                        }
                        flight.interests.add(interest);
                        interest.flight = flight;
                    }
                    if (start != null)
                        start.start();
                } catch (Throwable failure) {
                    AudioResourceTrace.Failure.INPUT.report(trace, chunkIdentity(identity, chunk.type()), failure);
                    interest.complete(null, failure);
                }
            }
        });
        return interest::cancel;
    }

    private SharedBuffer probeSoundChunk(TraceContext trace, ModelFileIdentity identity,
        AssetContainerView.ChunkInfo chunk, boolean recoverCorrupt) throws IOException {
        try {
            var cached = probeChunk(chunk);
            return cached == null ? null : cached.decoded().shareNative();
        } catch (IOException | RuntimeException | Error failure) {
            var recover = recoverCorrupt && failure instanceof AssetLoadException asset && recoverableCorruption(asset);
            if (!(failure instanceof CancellationException))
                trace.countError(SOUND_CACHE_FAILURE, 1, failure, () -> chunkIdentity(identity, chunk.type()));
            if (recover)
                return null;
            throw failure;
        }
    }

    private static String chunkIdentity(ModelFileIdentity identity, String chunkType) {
        return identity.containerId() + "/" + chunkType;
    }

    @Override
    public void close() {
        List<ChunkFlight> active;
        List<CompletableFuture<Void>> targets;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            active = List.copyOf(chunkFlights.values());
            chunkFlights.clear();
            targets = List.copyOf(targetTransfers);
            targetTransfers.clear();
        }
        var failure = AssetLoadException.access("Remote model store is closed");
        targets.forEach(transfer -> transfer.cancel(false));
        active.forEach(flight -> flight.stop(failure));
        if (ownsRegion)
            region.close();
    }

    private synchronized void requireOpen() throws IOException {
        if (closed) {
            throw new java.nio.channels.ClosedChannelException();
        }
    }

    private RemoteModelContent validateMetadata(ModelFileIdentity identity, UniBuffer metadataPrefix, String modelPath)
        throws IOException {
        try {
            var representation = ModelRepresentation.fromMetadataPrefix(identity, metadataPrefix);
            var chunks = chunkSource();
            return new RemoteModelContent(representation, chunks, chunks, this, modelPath);
        } catch (AssetLoadException failure) {
            throw failure;
        } catch (IOException invalid) {
            throw AssetLoadException.content("Invalid remote metadata prefix", invalid);
        }
    }

    ChunkDataSource chunkSource() {
        return new StoreChunkDataSource();
    }

    private static String metadataKey(ModelFileIdentity identity) {
        return identity.modelId() + "/" + identity.containerId();
    }

    Path metadataPath(ModelFileIdentity identity) throws IOException {
        var file =
            index.find(com.elfmcys.ysm.natives.storage.NativeArtifactIndex.ExactKind.METADATA, metadataKey(identity))
                .orElseThrow(() -> new NoSuchFileException("Remote metadata has no index relation"));
        return cache.path(com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool.METADATA, file.fileId());
    }

    private static String chunkKey(AssetContainerView.ChunkInfo chunk) throws IOException {
        var hash = chunk.hash();
        if (hash == null || hash.length != Hash256.SIZE)
            throw AssetLoadException.content("Remote chunk has no content hash");
        // The prefix cannot start a legacy ModelId, and an encoding may itself contain a slash.
        return "chunk-v1:" + new Hash256(hash) + "/" + chunk.size() + "/" + chunk.decodeSize() + "/" + chunk.encoding();
    }

    Verified handoff(AssetContainerView.ChunkInfo chunk) throws IOException {
        requireOpen();
        return writes.find(chunkKey(chunk));
    }

    boolean indexed(AssetContainerView.ChunkInfo chunk) throws IOException {
        return index.find(ExactKind.CHUNK, chunkKey(chunk)).isPresent();
    }

    Verified probeChunk(AssetContainerView.ChunkInfo chunk) throws IOException {
        requireOpen();
        var key = chunkKey(chunk);
        var verified = writes.find(key);
        if (verified != null)
            return verified;
        var indexed = index.find(ExactKind.CHUNK, key);
        if (indexed.isEmpty())
            return null;
        return readChunk(chunk, indexed.get());
    }

    private Verified readChunk(AssetContainerView.ChunkInfo chunk, ExactFile file) throws IOException {
        var path = cache.path(Pool.CHUNK, file.fileId());
        var encoded = SharedBuffer.adopt(read(path, BufferType.NATIVE));
        return Verified.decode(encoded, chunk);
    }

    /** Borrowed by one probe for its requested descriptors. File recovery remains per chunk. */
    @FunctionalInterface
    interface ChunkLookup {
        Verified read(AssetContainerView.ChunkInfo chunk) throws IOException;
    }

    ChunkLookup lookupChunks(Collection<AssetContainerView.ChunkInfo> chunks, BooleanSupplier cancelled)
        throws IOException {
        RemoteModelContent.checkCancelled(cancelled);
        requireOpen();
        var byType = new HashMap<String, CachedChunk>();
        var byKey = new HashMap<String, CachedChunk>();
        var keys = new ArrayList<String>();
        for (var chunk : chunks) {
            var key = chunkKey(chunk);
            var candidate = byKey.get(key);
            if (candidate == null) {
                candidate = new CachedChunk(writes.find(key));
                byKey.put(key, candidate);
                if (candidate.value == null)
                    keys.add(key);
            }
            byType.put(chunk.type(), candidate);
        }
        for (int start = 0; start < keys.size(); start += StorageResult.MAXIMUM_ROWS) {
            RemoteModelContent.checkCancelled(cancelled);
            requireOpen();
            var page = keys.subList(start, Math.min(start + StorageResult.MAXIMUM_ROWS, keys.size()));
            var files = index.findPage(ExactKind.CHUNK, page);
            for (int i = 0; i < page.size(); i++)
                byKey.get(page.get(i)).file = files.get(i).orElse(null);
        }
        return chunk -> {
            requireOpen();
            var candidate = byType.get(chunk.type());
            if (candidate.value == null && candidate.file != null)
                candidate.value = readChunk(chunk, candidate.file);
            return candidate.value;
        };
    }

    private static final class CachedChunk {
        private Verified value;
        private ExactFile file;

        private CachedChunk(Verified handoff) {
            value = handoff;
        }
    }

    static boolean recoverableCorruption(AssetLoadException failure) {
        return failure.reason() == AssetLoadException.Reason.CONTENT && CacheReadFailure.recoverable(failure);
    }

    private void publishMetadata(ModelFileIdentity identity, UniBuffer bytes, String modelPath) throws IOException {
        try (var staging = cache.reserve(Pool.METADATA)) {
            try (var channel = staging.file()) {
                var source = bytes.nio();
                while (source.hasRemaining())
                    channel.write(source);
                channel.force();
            }
            staging.publish(temporary -> {
                try (var persisted = read(temporary, BufferType.NATIVE)) {
                    validateMetadata(identity, persisted, modelPath).representation().close();
                }
                return true;
            }, replacement -> {
                synchronized (RemoteModelStore.this) {
                    requireOpen();
                    atomicMove.move(replacement);
                    com.elfmcys.ysm.model.storage.StorageIndex.require(index.execute(
                        (db, token) -> db.publishMetadata(metadataKey(identity), staging.location(), identity, token)));
                }
            });
        }
    }

    void deliveryClock(java.util.function.LongSupplier clock) {
        deliveryClock = Objects.requireNonNull(clock);
    }

    void recordDelivery(Hash256 container) {
        region.delivered(container, deliveryClock.getAsLong());
    }

    private final class StoreChunkDataSource implements ChunkDataSource {
        private Verified readVerified(AssetContainerView.ChunkInfo chunk) throws IOException {
            var value = probeChunk(chunk);
            if (value == null)
                throw AssetLoadException.access("Remote chunk is not cached: " + chunk.type());
            return value;
        }

        @Override
        public SharedBuffer readPayload(AssetContainerView.ChunkInfo chunk, BufferType type) throws IOException {
            return RemoteModelContent.asType(readVerified(chunk).decoded(), type);
        }

        @Override
        public SharedBuffer readPayload(BooleanSupplier cancelled, AssetContainerView.ChunkInfo chunk, BufferType type)
            throws IOException {
            RemoteModelContent.checkCancelled(cancelled);
            var value = readPayload(chunk, type);
            RemoteModelContent.checkCancelled(cancelled);
            return value;
        }

        @Override
        public Map<String, SharedBuffer> readPayloads(BooleanSupplier cancelled,
            Collection<AssetContainerView.ChunkInfo> chunks, BufferType type) throws IOException {
            var cached = lookupChunks(chunks, cancelled);
            return ChunkDataSource.collectPayloads(cancelled, chunks, chunk -> {
                var value = cached.read(chunk);
                if (value == null)
                    throw AssetLoadException.access("Remote chunk is not cached: " + chunk.type());
                return RemoteModelContent.asType(value.decoded(), type);
            });
        }

        @Override
        public SharedBuffer readStoredVerified(AssetContainerView.ChunkInfo chunk, BufferType type) throws IOException {
            return RemoteModelContent.asType(readVerified(chunk).encoded(), type);
        }
    }

    private BufferStorage read(Path path, BufferType type) throws IOException {
        final FileChannel opened;
        try {
            opened = cache.openRead(path);
        } catch (NoSuchFileException missing) {
            throw missing;
        } catch (IOException | SecurityException error) {
            throw AssetLoadException.access("Failed to open cached remote chunk", error);
        }
        BufferStorage result = null;
        try (var channel = opened) {
            var size = channel.size();
            if (size > AssetContainerConstant.MAX_FILE_SIZE) {
                throw AssetLoadException.content("Cached data is too large: " + size);
            }
            result = UniBuffer.allocate(Math.toIntExact(size), type);
            var target = result.nio();
            while (target.hasRemaining()) {
                if (channel.read(target) < 0) {
                    throw AssetLoadException.content("Cached chunk was truncated while reading");
                }
            }
            if (channel.size() != size)
                throw AssetLoadException.content("Cached chunk length changed while reading");
        } catch (AssetLoadException error) {
            close(result);
            throw error;
        } catch (IOException error) {
            close(result);
            throw AssetLoadException.access("Failed to read cached remote chunk", error);
        } catch (RuntimeException | Error error) {
            close(result);
            throw error;
        }
        try {
            afterCacheRead.observe(path);
            return result;
        } catch (AssetLoadException error) {
            result.close();
            throw error;
        } catch (IOException error) {
            result.close();
            throw AssetLoadException.access("Failed to read cached remote chunk", error);
        } catch (RuntimeException | Error error) {
            result.close();
            throw error;
        }
    }

    private BufferStorage read(com.elfmcys.ysm.model.storage.CacheFile file, BufferType type) throws IOException {
        var size = file.size();
        if (size > AssetContainerConstant.MAX_FILE_SIZE)
            throw AssetLoadException.content("Cached data is too large: " + size);
        var result = UniBuffer.allocate(Math.toIntExact(size), type);
        try {
            file.position(0);
            var target = result.nio();
            while (target.hasRemaining())
                if (file.read(target) < 0)
                    throw AssetLoadException.content("Truncated staged chunk");
            return result;
        } catch (IOException | RuntimeException | Error failure) {
            result.close();
            throw failure;
        }
    }

    private static void close(BufferStorage buffer) {
        if (buffer != null) {
            buffer.close();
        }
    }

    private static Throwable unwrap(Throwable failure) {
        var current = failure;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private final class SoundInterest {
        private final BiConsumer<SharedBuffer, Throwable> completion;
        private ChunkFlight flight;
        private boolean done;

        SoundInterest(BiConsumer<SharedBuffer, Throwable> completion) {
            this.completion = completion;
        }

        boolean cancelled() {
            synchronized (RemoteModelStore.this) {
                return done;
            }
        }

        void complete(SharedBuffer value, Throwable failure) {
            synchronized (RemoteModelStore.this) {
                if (done)
                    return;
                if (closed && failure == null) {
                    failure = new java.nio.channels.ClosedChannelException();
                    value = null;
                }
                done = true;
                flight = null;
            }
            completion.accept(value, failure);
        }

        void cancel() {
            CompletableFuture<Void> transfer = null;
            synchronized (RemoteModelStore.this) {
                if (done)
                    return;
                done = true;
                if (flight != null) {
                    flight.interests.remove(this);
                    if (flight.interests.isEmpty()) {
                        chunkFlights.remove(flight.key, flight);
                        transfer = flight.transfer;
                    }
                    flight = null;
                }
            }
            if (transfer != null)
                transfer.cancel(false);
            completion.accept(null, new CancellationException("Sound chunk request cancelled"));
        }
    }

    private final class ChunkFlight {
        private final ChunkFlightKey key;
        private final AssetContainerView.ChunkInfo chunk;
        private final Executor workers;
        private final TraceContext trace;
        private final List<SoundInterest> interests = new ArrayList<>();
        private CompletableFuture<Void> transfer;
        private SharedBuffer received;

        ChunkFlight(ChunkFlightKey key, AssetContainerView.ChunkInfo chunk, Executor workers, TraceContext trace) {
            this.key = key;
            this.chunk = chunk;
            this.workers = workers;
            this.trace = trace;
        }

        void start() {
            final CompletableFuture<Void> accepted;
            try {
                synchronized (RemoteModelStore.this) {
                    if (interests.isEmpty())
                        return;
                }
                accepted = key.fetcher.fetch(key.representation, List.of(chunk), (actual, bytes) -> {
                    synchronized (RemoteModelStore.this) {
                        if (interests.isEmpty())
                            throw new CancellationException("Sound transfer retired");
                        if (!sameChunk(chunk, actual) || received != null)
                            throw AssetLoadException.content("Unexpected remote sound chunk");
                        received = bytes.share();
                    }
                });
            } catch (Throwable failure) {
                fail(failure);
                return;
            }
            boolean abandoned;
            synchronized (RemoteModelStore.this) {
                transfer = accepted;
                abandoned = interests.isEmpty();
            }
            if (abandoned)
                accepted.cancel(false);
            accepted.whenComplete((ignored, failure) -> {
                if (failure != null) {
                    fail(unwrap(failure));
                    return;
                }
                try {
                    workers.execute(this::decode);
                } catch (RejectedExecutionException rejected) {
                    fail(rejected);
                }
            });
        }

        void decode() {
            SharedBuffer encoded;
            synchronized (RemoteModelStore.this) {
                if (interests.isEmpty())
                    return;
                encoded = received;
            }
            SharedBuffer decoded;
            try (var ignored = StorageTrace.use(trace)) {
                if (encoded == null)
                    throw AssetLoadException.content("Transfer completed without the requested sound chunk");
                decoded = acceptChunk(chunk, encoded).decoded().shareNative();
                AudioResourceTrace.FETCHED_CHUNK.count(trace, key);
            } catch (Throwable failure) {
                fail(failure);
                return;
            }
            finish(decoded, null);
        }

        private void fail(Throwable failure) {
            AudioResourceTrace.Failure.INPUT.report(trace, key, failure);
            finish(null, failure);
        }

        void stop(Throwable reason) {
            CompletableFuture<Void> accepted;
            synchronized (RemoteModelStore.this) {
                accepted = transfer;
            }
            finish(null, reason);
            if (accepted != null)
                accepted.cancel(false);
        }

        void finish(SharedBuffer value, Throwable failure) {
            List<SoundInterest> waiting;
            synchronized (RemoteModelStore.this) {
                chunkFlights.remove(key, this);
                waiting = List.copyOf(interests);
                interests.clear();
                received = null;
            }
            waiting.forEach(interest -> interest.complete(value, failure));
        }
    }

    private static final class ChunkFlightKey {
        private final ModelFileIdentity representation;
        private final String type;
        private final String encoding;
        private final long offset;
        private final int size;
        private final int decodeSize;
        private final Hash256 hash;
        private final RemoteChunkFetcher fetcher;

        private ChunkFlightKey(ModelFileIdentity representation, AssetContainerView.ChunkInfo chunk,
            RemoteChunkFetcher fetcher) {
            this.representation = representation;
            type = chunk.type();
            encoding = chunk.encoding();
            offset = chunk.offset();
            size = chunk.size();
            decodeSize = chunk.decodeSize();
            hash = new Hash256(chunk.hash());
            this.fetcher = fetcher;
        }

        @Override
        public boolean equals(Object value) {
            if (this == value) {
                return true;
            }
            if (!(value instanceof ChunkFlightKey other)) {
                return false;
            }
            return offset == other.offset && size == other.size && decodeSize == other.decodeSize
                && fetcher == other.fetcher && representation.equals(other.representation) && type.equals(other.type)
                && encoding.equals(other.encoding) && hash.equals(other.hash);
        }

        @Override
        public int hashCode() {
            return Objects.hash(representation, type, encoding, offset, size, decodeSize, hash,
                System.identityHashCode(fetcher));
        }

        @Override
        public String toString() {
            return chunkIdentity(representation, type);
        }
    }

    @FunctionalInterface
    interface CacheReadObserver {
        void observe(Path path) throws IOException;
    }

}
