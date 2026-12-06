package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.AssetPaths;
import com.elfmcys.ysm.natives.storage.StorageResult;
import java.time.Clock;
import java.util.ArrayList;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import com.elfmcys.ysm.model.domain.CatalogRootIdentity;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** Process ownership of fixed cache regions and bounded conversion scopes. */
public final class ModelStorageInfra implements AutoCloseable {
    private final AssetPaths paths;
    private final CacheRegion local;
    private final CacheRegion remote;
    private final Scope localScope;
    private final Scope globalScope;
    private final DerivedStorageWork derivedWork = new DerivedStorageWork();
    private final DatabaseWork databaseWork = new DatabaseWork();
    private final RemoteUsageBuffer remoteUsage;
    private final PlayerPreferences preferences;
    private final StorageWriteBuffer writes;
    private final Map<CacheRegion, CacheMaintenance> maintenance = new LinkedHashMap<>();
    private volatile boolean closed;

    private ModelStorageInfra(AssetPaths paths, Clock clock) {
        this.paths = Objects.requireNonNull(paths);
        local = new CacheRegion(paths.gameCacheRoot(), null, derivedWork, databaseWork);
        admit(local);
        localScope = new Scope(
            ConvertedScope.of(paths.gameModelsRoot(), com.elfmcys.ysm.compatibility.AbiVersion.MODEL_SCHEMA), local);
        var global = paths.global().orElse(null);
        if (global != null) {
            remote = global.cacheGuard().root().equals(local.root()) ? local
                : new CacheRegion(global.cacheRoot(), global.cacheGuard(), derivedWork, databaseWork);
            try {
                admit(remote);
            } catch (RuntimeException | Error failure) {
                local.close();
                throw failure;
            }
            globalScope = new Scope(
                ConvertedScope.of(global.dataRoot(), com.elfmcys.ysm.compatibility.AbiVersion.MODEL_SCHEMA), remote);
        } else {
            remote = local;
            globalScope = null;
        }
        try {
            for (var region : regions()) {
                var owner = new CacheMaintenance(region, region == local, clock);
                maintenance.put(region, owner);
                try {
                    owner.initialize();
                } catch (java.io.InterruptedIOException | java.nio.channels.ClosedChannelException failure) {
                    throw new java.io.UncheckedIOException(failure);
                } catch (IOException failure) {
                    com.elfmcys.ysm.YesSteveModel.LOGGER.warn("Cache startup maintenance unavailable: {}",
                        region.root(), failure);
                }
            }
        } catch (RuntimeException | Error failure) {
            regions().forEach(region -> region.consumers().seal());
            for (Runnable rollback : List.<Runnable>of(derivedWork::close, databaseWork::close,
                () -> regions().forEach(CacheRegion::close))) {
                try {
                    rollback.run();
                } catch (RuntimeException | Error next) {
                    if (next != failure)
                        failure.addSuppressed(next);
                }
            }
            throw failure;
        }
        preferences = new PlayerPreferences(paths.preferencesRoot(), databaseWork,
            global == null ? null : global.preferencesGuard());
        writes = preferences.writes();
        remoteUsage = new RemoteUsageBuffer(remote.cache().remoteIndex());
        remote.usageObserver(remoteUsage::record);
    }

    private static void admit(CacheRegion region) {
        try {
            region.consumers().register();
        } catch (IOException failure) {
            region.close();
            throw new java.io.UncheckedIOException(failure);
        }
    }

    public static ModelStorageInfra open(AssetPaths paths) {
        return open(paths, Clock.systemUTC());
    }

    static ModelStorageInfra open(AssetPaths paths, Clock clock) {
        return new ModelStorageInfra(paths, clock);
    }

    public AssetPaths paths() {
        return paths;
    }

    public DatabaseWork databaseWork() {
        return databaseWork;
    }

    public PlayerPreferences preferences() {
        return preferences;
    }

    public StorageWriteBuffer writes() {
        return writes;
    }

    public void tick(long elapsedNanos) {
        if (!closed) {
            reportWrites(writes.tick(elapsedNanos));
            remoteUsage.tick(elapsedNanos);
        }
    }

    private static void reportWrites(List<StorageWriteBuffer.WriteResult> results) {
        for (var result : results)
            if (!result.succeeded())
                com.elfmcys.ysm.YesSteveModel.LOGGER.warn("Storage write failed: {} {}", result.key(),
                    result.deliveryFailure() != null ? result.deliveryFailure() : result.storage());
    }

    public CacheRegion local() {
        return local;
    }

    public CacheRegion remote() {
        return remote;
    }

    public List<CacheRegion> regions() {
        return remote == local ? List.of(local) : List.of(local, remote);
    }

    public List<Scope> scopes() {
        return globalScope == null ? List.of(localScope) : List.of(localScope, globalScope);
    }

    public Scope scope(CatalogRootIdentity root) {
        var configured = root.configuredAbsoluteRoot();
        return switch (root.publicRoot()) {
            case BUILTIN -> localScope;
            case LOCAL -> {
                if (!configured.equals(paths.modelsRoot()))
                    throw new IllegalArgumentException("Unknown local source root: " + configured);
                yield localScope;
            }
            case GLOBAL -> {
                if (globalScope == null || !configured.equals(paths.global().orElseThrow().modelsRoot()))
                    throw new IllegalArgumentException("Unknown global source root: " + configured);
                yield globalScope;
            }
        };
    }

    public ContentStorageBinding binding(CatalogRootIdentity root) {
        return root.rootKind() == CatalogRootKind.BUILTIN ? ContentStorageBinding.builtin(local)
            : ContentStorageBinding.local(scope(root).region());
    }

    public void registerCaches() throws IOException {
        for (var region : regions())
            region.consumers().register();
    }

    /**
     * Consumes the first startup scan's per-root qualification. Ordinary reloads must not call this method. Complete
     * roots have passed final observation and index publication; incomplete roots never authorize deletion. Runs on the
     * catalog coordinator, without holding a host lock or two cache-root windows.
     */
    public Map<CacheRegion, CacheMaintenance.Result> finishStartupScan(Collection<CatalogRootIdentity> expected,
        Collection<CatalogRootIdentity> completeRoots) throws IOException {
        var complete = Set.copyOf(completeRoots);
        var results = new LinkedHashMap<CacheRegion, CacheMaintenance.Result>();
        for (var region : regions()) {
            var required = expected.stream().filter(root -> scope(root).region() == region).toList();
            var scopes = complete.containsAll(required)
                ? required.stream().map(root -> scope(root).indexes().key()).collect(Collectors.toUnmodifiableSet())
                : Set.<String>of();
            var result = maintenance.get(region).attempt(scopes);
            results.put(region, result);
            if (result.status() == CacheMaintenance.Status.FAILED
                || result.status() == CacheMaintenance.Status.PRUNE_FAILED)
                com.elfmcys.ysm.YesSteveModel.LOGGER.warn("Cache maintenance failed: {} {}", region.root(), result);
        }
        return Map.copyOf(results);
    }

    /**
     * Submits one independent reset per enabled physical root. No file gate or scan is entered. Global all requests
     * survive ordinary resets. The host owns the returned observation lease and the database owns the accepted jobs.
     */
    public PruneResetLease pruneNext(boolean all) {
        var pending = new ArrayList<PendingPruneReset>();
        for (var region : regions()) {
            var global = globalScope != null && region == remote;
            try {
                var job = region.cache().catalog().submitJob((db, token) -> db.resetMaintenance(all && global, token));
                pending.add(new PendingPruneReset(region.root(), region == local, global, job, null));
            } catch (IOException | RuntimeException failure) {
                pending.add(new PendingPruneReset(region.root(), region == local, global, null, failure));
            }
        }
        return new PruneResetLease(pending);
    }

    private record PendingPruneReset(Path root, boolean local, boolean global, DatabaseWork.Job<Void> job,
        Throwable submitFailure) {
        PruneReset outcome() {
            if (job == null)
                return new PruneReset(root, local, global, null, submitFailure);
            try {
                return new PruneReset(root, local, global, job.poll(), null);
            } catch (CompletionException failure) {
                return new PruneReset(root, local, global, null, failure.getCause());
            } catch (CancellationException failure) {
                return new PruneReset(root, local, global, null, failure);
            }
        }
    }

    /**
     * Execution: poll and close belong to the requesting host. Poll never waits for the jobs.
     *
     * <p>
     * Ownership: close drops observation of the results without cancelling accepted writes.
     *
     * <p>
     * Seam: provides [maintenance results](docs/architecture/model-management/storage/overview.md#共享存储与清理).
     */
    public static final class PruneResetLease implements AutoCloseable {
        private List<PendingPruneReset> pending;

        private PruneResetLease(List<PendingPruneReset> pending) {
            this.pending = pending;
        }

        /** Returns null while any root is pending. A closed lease no longer has a result. */
        public List<PruneReset> poll() {
            if (pending == null)
                throw new IllegalStateException("Cache prune reset lease is closed");
            for (var reset : pending) {
                if (reset.job() != null && !reset.job().isDone())
                    return null;
            }
            return pending.stream().map(PendingPruneReset::outcome).toList();
        }

        @Override
        public void close() {
            pending = null;
        }
    }

    public record PruneReset(Path root, boolean local, boolean global, StorageResult<Void> storage, Throwable failure) {
        public boolean succeeded() {
            return failure == null && storage != null && storage.succeeded() && storage.committed();
        }
    }

    public Map<Scope, Set<String>> scopes(Collection<CatalogRootIdentity> roots) {
        var result = new LinkedHashMap<Scope, Set<String>>();
        for (var root : roots)
            result.computeIfAbsent(scope(root), ignored -> new java.util.LinkedHashSet<>())
                .add(root.rootKind().namespace());
        return result;
    }

    @Override
    public void close() {
        closed = true;
        regions().forEach(region -> region.consumers().seal());
        Throwable failure = null;
        for (Runnable close : List.<Runnable>of(derivedWork::close, () -> reportWrites(writes.closeAndDrain()),
            remoteUsage::close, databaseWork::close)) {
            try {
                close.run();
            } catch (RuntimeException | Error next) {
                if (failure == null)
                    failure = next;
                else if (failure != next)
                    failure.addSuppressed(next);
            }
        }
        for (var region : regions()) {
            try {
                region.close();
            } catch (RuntimeException | Error next) {
                if (failure == null)
                    failure = next;
                else if (failure != next)
                    failure.addSuppressed(next);
            }
        }
        if (failure instanceof RuntimeException runtime)
            throw runtime;
        if (failure instanceof Error error)
            throw error;
    }

    public record Scope(ConvertedScope identity, CacheRegion region, ConvertedObjectStore objects,
        ConvertedSourceIndexStore indexes, CacheRootCoordinator consumers) {
        private Scope(ConvertedScope identity, CacheRegion region) {
            this(identity, region, new ConvertedObjectStore(region.cache()),
                new ConvertedSourceIndexStore(identity, region.cache()), region.consumers());
        }
    }
}
