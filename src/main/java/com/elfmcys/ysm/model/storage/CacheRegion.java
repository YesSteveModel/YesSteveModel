package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.model.domain.Hash256;
import java.nio.file.Path;
import java.util.Objects;

/** Stores belonging to one cache region whose I/O pins a physical root. */
public final class CacheRegion implements AutoCloseable {
    private final AtomicSharedCache cache;
    private final PreviewStore previews;
    private final PreviewStore remotePreviews;
    private final DirectContainerIndex directories;
    private final CachePruner pruner;
    private final boolean ownsWork;
    private final DatabaseWork databases;

    @FunctionalInterface
    public interface UsageSink {
        void record(Hash256 containerId, long utcSeconds);
    }

    private UsageSink usage = (container, utcSeconds) -> {
    };

    public CacheRegion(Path root) {
        this(root, null);
    }

    public CacheRegion(Path root, CacheDirectoryGuard guard) {
        this(root, guard, new DerivedStorageWork(), new DatabaseWork(), true);
    }

    public CacheRootCoordinator consumers() {
        return cache.coordinator();
    }

    public CachePruner pruner() {
        return pruner;
    }

    CacheRegion(Path root, CacheDirectoryGuard guard, DerivedStorageWork work) {
        this(root, guard, work, new DatabaseWork(), true);
    }

    CacheRegion(Path root, CacheDirectoryGuard guard, DerivedStorageWork work, DatabaseWork databases) {
        this(root, guard, work, databases, false);
    }

    private CacheRegion(Path root, CacheDirectoryGuard guard, DerivedStorageWork work, DatabaseWork databases,
        boolean ownsWork) {
        this.ownsWork = ownsWork;
        this.databases = databases;
        cache = guard == null ? new AtomicSharedCache(root, work) : new AtomicSharedCache(guard, work);
        cache.databaseWork(databases);
        pruner = new CachePruner(cache);
        previews = new PreviewStore(root, cache);
        remotePreviews = new PreviewStore(root, cache, cache.remoteIndex());
        directories = new DirectContainerIndex(cache);
    }

    public void usageObserver(UsageSink sink) {
        usage = Objects.requireNonNull(sink);
    }

    public void delivered(Hash256 container, long utcSeconds) {
        usage.record(container, utcSeconds);
    }

    public Path root() {
        return cache.root();
    }

    public AtomicSharedCache cache() {
        return cache;
    }

    public DirectContainerIndex directories() {
        return directories;
    }

    public PreviewStore previews() {
        return previews;
    }

    PreviewStore previews(ContentStorageBinding.Kind kind) {
        return kind == ContentStorageBinding.Kind.REMOTE ? remotePreviews : previews;
    }

    public java.util.List<PreviewStore> previewStores() {
        return java.util.List.of(previews, remotePreviews);
    }

    @Override
    public void close() {
        if (ownsWork) {
            cache.derivedWork().close();
            databases.close();
        }
        cache.close();
    }
}
