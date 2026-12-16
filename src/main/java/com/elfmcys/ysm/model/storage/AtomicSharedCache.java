package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace.Event;
import com.elfmcys.ysm.natives.storage.NativeCacheRemote;
import com.elfmcys.ysm.format.AssetLoadException;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.ArrayDeque;
import java.util.Objects;
import com.elfmcys.ysm.natives.storage.StorageResult;
import java.util.UUID;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Location;
import com.elfmcys.ysm.natives.storage.NativeCacheCatalog;
import com.elfmcys.ysm.util.DirectoryAccess.CreatedFile;

/**
 * Staging writer for one physical cache region. Complete files publish atomically; SQLite owns index transactions.
 * Concurrent generation may duplicate work and never holds an index transaction while writing payload.
 */
public final class AtomicSharedCache implements AutoCloseable {

    private final ArrayDeque<Long> catalogIds = new ArrayDeque<>();
    private final ArrayDeque<Long> remoteIds = new ArrayDeque<>();
    private final ArrayDeque<Long> bakeIds = new ArrayDeque<>();
    private final AtomicMove atomicMove;
    private final StagingFlush stagingFlush;
    private final DerivedStorageWork derivedWork;
    private DatabaseWork databaseWork;
    private boolean ownsDatabaseWork;
    private final boolean ownsDerivedWork;
    private StorageIndex<NativeCacheCatalog> catalogIndex;
    private StorageIndex<NativeCacheRemote> remoteIndex;
    private BakeIndexStore bakeIndex;
    private final CacheRootCoordinator coordinator;
    private CacheDatabase<NativeCacheCatalog> catalog;

    public AtomicSharedCache(Path cacheRoot) {
        this(cacheRoot, AtomicReplacement::run);
    }

    public AtomicSharedCache(CacheDirectoryGuard guard) {
        this(guard, AtomicReplacement::run);
    }

    public AtomicSharedCache(CacheDirectoryGuard guard, AtomicMove atomicMove) {
        this(new CacheRootCoordinator(guard), atomicMove, new DerivedStorageWork(), CacheFile::force, true);
    }

    public CacheDirectoryGuard guard() throws IOException {
        return coordinator.guard();
    }

    public FileChannel openRead(Path target) throws IOException {
        var trace = StorageTrace.capture();
        CacheRootCoordinator.Use use = null;
        FileChannel channel = null;
        try {
            use = coordinator.borrow();
            channel = use.acquire(() -> {
                var owner = guard();
                return owner.openRead(coordinator.physicalPath(owner, target));
            });
            StorageTrace.report(trace, Event.FILE_OPEN, "cache", target);
            return new StorageFileChannel(channel, use, trace, target);
        } catch (NoSuchFileException | ClosedChannelException | InterruptedIOException failure) {
            StorageTrace.report(trace, Event.FILE_OPEN_FAILED, "cache", target);
            if (use != null)
                use.close();
            throw failure;
        } catch (IOException | SecurityException failure) {
            StorageTrace.report(trace, Event.FILE_OPEN_FAILED, "cache", target);
            if (use != null)
                use.close();
            throw AssetLoadException.access("Failed to open guarded cache data: " + target, failure);
        } catch (RuntimeException | Error failure) {
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
            if (use != null)
                use.close();
            throw failure;
        }
    }

    public AtomicSharedCache(Path cacheRoot, AtomicMove atomicMove) {
        this(new CacheRootCoordinator(cacheRoot), atomicMove, new DerivedStorageWork(), CacheFile::force, true);
    }

    public AtomicSharedCache(Path cacheRoot, DerivedStorageWork derivedWork) {
        this(new CacheRootCoordinator(cacheRoot), AtomicReplacement::run, derivedWork, CacheFile::force, false);
    }

    public AtomicSharedCache(CacheDirectoryGuard guard, DerivedStorageWork derivedWork) {
        this(new CacheRootCoordinator(guard), AtomicReplacement::run, derivedWork, CacheFile::force, false);
    }

    AtomicSharedCache(Path cacheRoot, AtomicMove atomicMove, StagingFlush stagingFlush) {
        this(new CacheRootCoordinator(cacheRoot), atomicMove, new DerivedStorageWork(), stagingFlush, true);
    }

    private AtomicSharedCache(CacheRootCoordinator coordinator, AtomicMove atomicMove, DerivedStorageWork derivedWork,
        StagingFlush stagingFlush, boolean ownsDerivedWork) {
        this.coordinator = coordinator;
        this.atomicMove = Objects.requireNonNull(atomicMove, "atomicMove");
        this.stagingFlush = Objects.requireNonNull(stagingFlush, "stagingFlush");
        this.derivedWork = Objects.requireNonNull(derivedWork, "derivedWork");
        this.ownsDerivedWork = ownsDerivedWork;
    }

    public DerivedStorageWork derivedWork() {
        return derivedWork;
    }

    synchronized void databaseWork(DatabaseWork work) {
        if (databaseWork != null)
            throw new IllegalStateException("Cache database owner is already fixed");
        databaseWork = Objects.requireNonNull(work);
    }

    synchronized DatabaseWork databaseWork() {
        if (databaseWork == null) {
            databaseWork = new DatabaseWork();
            ownsDatabaseWork = true;
        }
        return databaseWork;
    }

    public synchronized StorageIndex<NativeCacheCatalog> catalogIndex() {
        if (catalogIndex == null)
            catalogIndex = new StorageIndex<>(this, Pool.CATALOG_PREVIEW, NativeCacheCatalog::open);
        return catalogIndex;
    }

    public synchronized StorageIndex<NativeCacheRemote> remoteIndex() {
        if (remoteIndex == null)
            remoteIndex = new StorageIndex<>(this, Pool.REMOTE_PREVIEW, NativeCacheRemote::open);
        return remoteIndex;
    }

    public synchronized BakeIndexStore bakeIndex() {
        if (bakeIndex == null)
            bakeIndex = new BakeIndexStore(this);
        return bakeIndex;
    }

    public Path root() {
        try {
            return guard().root();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    public Path layoutRoot() {
        return root().resolve("f");
    }

    public Path path(Pool pool, long id) {
        return pool.path(root()).resolve(CacheStorageTypes.formatFileId(id));
    }

    public CacheRootCoordinator coordinator() {
        return coordinator;
    }

    public synchronized CacheDatabase<NativeCacheCatalog> catalog() {
        if (catalog == null)
            catalog = new CacheDatabase<>(this, NativeCacheCatalog::open);
        return catalog;
    }

    private long allocate(Pool pool) throws IOException {
        var ids = switch (pool) {
            case CONVERTED, CATALOG_PREVIEW -> catalogIds;
            case METADATA, CHUNK, REMOTE_PREVIEW -> remoteIds;
            case BAKE -> bakeIds;
        };
        // Only allocation contends for this lock. A DB job can need the cache monitor while we wait.
        synchronized (ids) {
            if (ids.isEmpty()) {
                int count = StorageResult.MAXIMUM_ROWS;
                ids.addAll(switch (pool) {
                    case CONVERTED, CATALOG_PREVIEW ->
                        StorageIndex.require(catalog().execute((db, token) -> db.allocate(count, token))).rows();
                    case METADATA, CHUNK, REMOTE_PREVIEW ->
                        StorageIndex.require(remoteIndex().execute((db, token) -> db.allocate(count, token))).rows();
                    case BAKE -> bakeIndex().allocate(count);
                });
            }
            return ids.removeFirst();
        }
    }

    /** Reserves both names against allocator loss. Only the created staging entry belongs to this operation. */
    public Staging reserve(Pool pool) throws IOException {
        var use = coordinator.borrow();
        try {
            return use.acquire(() -> {
                while (true) {
                    if (Thread.currentThread().isInterrupted())
                        throw new java.io.InterruptedIOException("Cache allocation interrupted");
                    var location = new Location(allocate(pool), UUID.randomUUID());
                    var target = path(pool, location.fileId());
                    var trace = StorageTrace.capture();
                    var name = target.getFileName().toString();
                    final CreatedFile created;
                    try {
                        created = guard().reserve(target);
                    } catch (IOException | RuntimeException failure) {
                        StorageTrace.report(trace, Event.FILE_OPEN_FAILED, "staging", name);
                        throw failure;
                    }
                    if (created == null)
                        continue;
                    var file = new CacheFile(created, trace);
                    try {
                        StorageTrace.report(trace, Event.FILE_OPEN, "staging", name);
                        coordinator.retainUnderAccess(pool, location);
                        return new Staging(pool, location, file, use);
                    } catch (RuntimeException | Error failure) {
                        try {
                            file.release();
                            file.delete();
                        } catch (IOException cleanup) {
                            failure.addSuppressed(cleanup);
                        }
                        throw failure;
                    }
                }
            });
        } catch (IOException | RuntimeException | Error failure) {
            use.close();
            throw failure;
        }
    }

    /**
     * Publishes one bounded batch of already validated payloads from this owner and one pool. The caller owns and
     * closes each staging, including on failure. The gate may commit the index only after the replacement succeeds. A
     * failed move can leave earlier files published but unindexed.
     */
    public void publishBatch(List<Staging> staged, AtomicMove move, CommitGate gate) throws IOException {
        if (staged.isEmpty() || staged.size() > StorageResult.MAXIMUM_ROWS)
            throw new IllegalArgumentException("Invalid staging batch size");
        var batch = List.copyOf(staged);
        var first = batch.get(0);
        if (new HashSet<>(batch).size() != batch.size())
            throw new IllegalArgumentException("Duplicate cache staging");
        for (var item : batch) {
            if (item.owner() != this || item.pool != first.pool)
                throw new IllegalArgumentException("Staging batch spans owners or pools");
            item.requireWritable();
        }
        for (var item : batch)
            stagingFlush.force(item.file);
        // A single root read lock covers all renames through the index transaction.
        first.use.acquire(() -> {
            gate.commit(() -> {
                for (var item : batch) {
                    move.move(item::publishFile);
                    if (!item.published)
                        throw new IOException("Cache batch move did not publish a file");
                }
            });
            return null;
        });
    }

    /** Caller owns this capability through compilation, validation and publication, including failed production. */
    public final class Staging implements AutoCloseable {
        private final Pool pool;
        private final Location location;
        private final CacheFile file;
        private final CacheRootCoordinator.Use use;
        private boolean published;
        private boolean closed;

        private Staging(Pool pool, Location location, CacheFile file, CacheRootCoordinator.Use use) {
            this.pool = pool;
            this.location = location;
            this.file = file;
            this.use = use;
        }

        public Location location() {
            return location;
        }

        public Path path() {
            return file.path();
        }

        private AtomicSharedCache owner() {
            return AtomicSharedCache.this;
        }

        private void requireWritable() {
            if (closed || published)
                throw new IllegalStateException("Cache staging is no longer writable");
        }

        public CacheFile file() {
            requireWritable();
            return file;
        }

        private void publishFile() throws IOException {
            atomicMove.move(() -> {
                file.publish();
                published = true;
            });
        }

        public Path publish(CacheValidator validator, CommitGate gate) throws IOException {
            requireWritable();
            file.position(0);
            if (!validator.validate(file))
                throw AssetLoadException.content("Cache writer produced an invalid object: " + path());
            stagingFlush.force(file);
            use.acquire(() -> {
                gate.commit(this::publishFile);
                return null;
            });
            return AtomicSharedCache.this.path(pool, location.fileId());
        }

        @Override
        public void close() throws IOException {
            if (closed)
                return;
            closed = true;
            try {
                file.release();
                if (!published) {
                    use.discard(() -> {
                        file.delete();
                        return null;
                    });
                }
            } finally {
                use.close();
            }
        }
    }

    @FunctionalInterface
    public interface CacheValidator {
        boolean validate(CacheFile file) throws IOException;
    }

    @FunctionalInterface
    public interface CacheWriter {
        void write(CacheFile file) throws IOException;
    }

    @FunctionalInterface
    public interface CommitGate {
        void commit(AtomicReplacement replacement) throws IOException;
    }

    @FunctionalInterface
    public interface AtomicReplacement {
        void run() throws IOException;
    }

    @FunctionalInterface
    public interface AtomicMove {
        void move(AtomicReplacement replacement) throws IOException;
    }

    @FunctionalInterface
    interface StagingFlush {
        void force(CacheFile file) throws IOException;
    }

    @Override
    public void close() {
        coordinator.seal();
        final DatabaseWork owned;
        synchronized (this) {
            owned = ownsDatabaseWork ? databaseWork : null;
        }
        try {
            if (ownsDerivedWork)
                derivedWork.close();
        } finally {
            try {
                if (owned != null)
                    owned.close();
            } finally {
                coordinator.close();
            }
        }
    }

}
