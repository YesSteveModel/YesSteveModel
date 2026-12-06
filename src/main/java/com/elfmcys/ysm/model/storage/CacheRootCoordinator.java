package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Location;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool;
import com.elfmcys.ysm.natives.storage.NativeCoordination;
import com.elfmcys.ysm.natives.storage.StorageResult;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.ClosedChannelException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Shares one native registration and a fair file-access lock per actual CACHE root in this JVM.
 *
 * <p>
 * Execution: ordinary file operations share the read lock, including same-thread reentry. Cleanup cannot nest or
 * upgrade a read lock, including through another handle. Database callbacks must not acquire the root lock while a
 * caller may hold it waiting for their result.
 *
 * <p>
 * Ownership: close seals this handle, cancels startup, and waits for its borrows. The last handle releases native
 * registration. A delayed file open needs fresh admission. Open channels retain their borrow independently of the lock
 * until the channel closes.
 *
 * <p>
 * Seam: implements root registration and local protection in [shared
 * storage](docs/architecture/model-management/storage/overview.md#共享存储与清理).
 */
public final class CacheRootCoordinator implements AutoCloseable {
    private static final Map<Path, Root> ROOTS = new HashMap<>();
    private final Path configuredRoot;
    private final CacheDirectoryGuard configuredGuard;
    private final Object cancellationGate = new Object();
    private NativeCancellation cancellation;
    private volatile boolean closing;
    private volatile Root root;
    private boolean attached;
    private int borrows;
    private boolean closed;

    public CacheRootCoordinator(Path root) {
        configuredRoot = root.toAbsolutePath();
        configuredGuard = null;
    }

    CacheRootCoordinator(CacheDirectoryGuard guard) {
        configuredRoot = guard.root();
        configuredGuard = guard;
    }

    private Root bindRoot() throws IOException {
        var current = root;
        if (current != null)
            return current;
        synchronized (this) {
            if (root == null) {
                var guard = configuredGuard == null ? CacheDirectoryGuard.open(configuredRoot) : configuredGuard;
                synchronized (ROOTS) {
                    root = ROOTS.computeIfAbsent(guard.root(), ignored -> new Root(guard));
                }
            }
            return root;
        }
    }

    CacheDirectoryGuard guard() throws IOException {
        return bindRoot().guard;
    }

    Path physicalPath(CacheDirectoryGuard guard, Path target) {
        var absolute = target.toAbsolutePath();
        if (absolute.startsWith(guard.root()))
            return absolute;
        var alias = absolute.startsWith(configuredRoot) ? configuredRoot : configuredRoot.normalize();
        if (!absolute.startsWith(alias))
            return absolute;
        // Keep the suffix unnormalized so the directory operation can reject dot segments before any I/O.
        return absolute.equals(alias) ? guard.root()
            : guard.root().resolve(absolute.subpath(alias.getNameCount(), absolute.getNameCount()));
    }

    /** Normal admission contention waits until released or cancelled, without a capability-failure timeout. */
    public void register() throws IOException {
        synchronized (this) {
            requireOpen();
            borrows++;
        }
        try {
            final NativeCancellation token;
            synchronized (cancellationGate) {
                if (closing)
                    throw new ClosedChannelException();
                if (cancellation == null)
                    cancellation = NativeCancellation.create();
                token = cancellation;
            }
            final Root state;
            synchronized (this) {
                state = bindRoot();
                if (!attached) {
                    synchronized (ROOTS) {
                        state.handles++;
                    }
                    attached = true;
                }
            }
            state.register(token);
            if (closing || token.isRequested() || Thread.currentThread().isInterrupted())
                throw new InterruptedIOException("Cache startup cancelled");
        } finally {
            release();
        }
    }

    public synchronized boolean registered() {
        return !closing && attached && root.active();
    }

    private void requireActive() throws IOException {
        requireOpen();
        if (root == null || !root.active())
            throw new IOException("Cache root registration is unavailable");
    }

    private void requireOpen() throws ClosedChannelException {
        if (closing)
            throw new ClosedChannelException();
    }

    public Use borrow() throws IOException {
        // Database jobs can borrow registration while a cleanup holds the file lock.
        synchronized (this) {
            requireOpen();
            if (attached && root.registration != null)
                return borrowActive();
        }
        register();
        synchronized (this) {
            return borrowActive();
        }
    }

    private Use borrowActive() throws IOException {
        requireActive();
        var use = new Use();
        borrows++;
        return use;
    }

    /** Completes an ordinary operation under the root's shared file-access lock. */
    public <T> T acquire(FileOperation<T> operation) throws IOException {
        try (var use = borrow()) {
            return use.acquire(operation);
        }
    }

    public void retain(Pool pool, Location location) throws IOException {
        acquire(() -> {
            retainUnderAccess(pool, location);
            return null;
        });
    }

    /** Requires ordinary access already admitted through this handle. */
    void retainUnderAccess(Pool pool, Location location) {
        root.retained.add(new ObjectKey(pool, location));
    }

    /** Only valid inside acquire or cleanup. Maintenance excludes concurrent retention. */
    public boolean retained(Pool pool, Location location) {
        if (root == null || (root.files.getReadHoldCount() == 0 && !root.files.isWriteLockedByCurrentThread()))
            throw new IllegalStateException("Cache root file lock is not held");
        return root.retained.contains(new ObjectKey(pool, location));
    }

    public void requireCleanup() {
        if (root == null || !root.files.isWriteLockedByCurrentThread() || !root.cleaning)
            throw new IllegalStateException("Continuous cache cleanup window is not held");
    }

    /**
     * Tries the unique-process window once. Admission contention or peer consumers skip the callback with protection
     * intact. The callback owns the complete converted/bake/maintenance sequence; this method restores SHARED before
     * releasing admission.
     */
    public <T> T cleanup(FileOperation<T> operation, T peerPresent) throws IOException {
        try (var ignored = borrow()) {
            if (root.files.getReadHoldCount() != 0 || root.files.isWriteLockedByCurrentThread())
                throw new IllegalStateException("Cache cleanup cannot upgrade or nest a root file lock");
            var write = root.files.writeLock();
            lock(write);
            try {
                requireActive();
                final StorageResult<Void> result;
                try {
                    result = root.registration.beginCleanup(cancellation);
                } catch (RuntimeException | Error failure) {
                    root.failed = true;
                    throw failure;
                }
                if (result.outcome() == StorageResult.Outcome.REJECTED)
                    return peerPresent;
                if (result.outcome() != StorageResult.Outcome.FOUND) {
                    if (result.failure() == StorageResult.Failure.CANCELLED)
                        throw new InterruptedIOException("Cache cleanup admission cancelled");
                    root.failed = true;
                    StorageIndex.require(result);
                    throw new IOException("Cache cleanup admission was not acquired");
                }
                Throwable failure = null;
                root.cleaning = true;
                try {
                    return operation.run();
                } catch (IOException | RuntimeException | Error next) {
                    failure = next;
                    throw next;
                } finally {
                    try {
                        var restored = root.registration.endCleanup();
                        if (!restored.succeeded() || !restored.committed()) {
                            throw new IOException("Cache consumer protection restoration failed: " + restored);
                        }
                    } catch (IOException | RuntimeException | Error next) {
                        root.failed = true;
                        if (failure != null)
                            failure.addSuppressed(next);
                        else
                            throw next;
                    } finally {
                        root.cleaning = false;
                    }
                }
            } finally {
                write.unlock();
            }
        }
    }

    private static void lock(Lock lock) throws InterruptedIOException {
        try {
            lock.lockInterruptibly();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Cache file access interrupted");
        }
    }

    @FunctionalInterface
    public interface FileOperation<T> {
        T run() throws IOException;
    }

    public enum PruneResult {
        COMPLETED, SKIPPED_ACTIVE_CONSUMER, SKIPPED_INCOMPLETE_SCOPE, FAILED
    }

    public final class Use implements AutoCloseable {
        private boolean released;

        private Use() {}

        /** Runs a file operation using the caller's still-owned registration borrow. */
        <T> T acquire(FileOperation<T> operation) throws IOException {
            var read = root.files.readLock();
            lock(read);
            try {
                requireActive();
                return operation.run();
            } finally {
                read.unlock();
            }
        }

        /** Leaves unpublished staging for later recovery when close has lost permission to delete by name. */
        void discard(FileOperation<Void> deletion) throws IOException {
            if (closing || root.failed)
                return;
            var read = root.files.readLock();
            try {
                lock(read);
            } catch (InterruptedIOException interrupted) {
                return;
            }
            try {
                if (!closing && !root.failed)
                    deletion.run();
            } finally {
                read.unlock();
            }
        }

        @Override
        public void close() {
            synchronized (CacheRootCoordinator.this) {
                if (!released) {
                    released = true;
                    release();
                }
            }
        }
    }

    private synchronized void release() {
        borrows--;
        notifyAll();
    }

    /** Requests cancellation without waiting for a thread blocked in native startup or a root gate. */
    public void seal() {
        synchronized (cancellationGate) {
            closing = true;
            if (cancellation != null)
                cancellation.request();
        }
    }

    @Override
    public void close() {
        seal();
        boolean interrupted = false;
        synchronized (this) {
            while (borrows != 0) {
                try {
                    wait();
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
            if (!closed) {
                closed = true;
                if (attached) {
                    synchronized (ROOTS) {
                        if (--root.handles == 0) {
                            if (root.registration != null)
                                root.registration.close();
                            root.registration = null;
                        }
                    }
                }
                synchronized (cancellationGate) {
                    if (cancellation != null) {
                        cancellation.close();
                        cancellation = null;
                    }
                }
            }
        }
        if (interrupted)
            Thread.currentThread().interrupt();
    }

    private record ObjectKey(Pool pool, Location location) {
    }

    private static final class Root {
        private final CacheDirectoryGuard guard;
        private final ReentrantReadWriteLock files = new ReentrantReadWriteLock(true);
        private final Set<ObjectKey> retained = ConcurrentHashMap.newKeySet();
        private volatile NativeCoordination registration;
        private int handles;
        private boolean opening;
        private boolean cleaning;
        private volatile boolean failed;

        private Root(CacheDirectoryGuard guard) {
            this.guard = guard;
        }

        private boolean active() {
            return registration != null && !failed;
        }

        private void register(NativeCancellation token) throws IOException {
            synchronized (this) {
                while (opening) {
                    if (token.isRequested() || Thread.currentThread().isInterrupted())
                        throw new InterruptedIOException("Cache startup cancelled");
                    try {
                        wait(10);
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedIOException("Cache startup interrupted");
                    }
                }
                if (failed)
                    throw new IOException("Cache root is sealed after a coordination failure");
                if (registration != null)
                    return;
                opening = true;
            }
            NativeCoordination opened = null;
            try {
                var layout = guard.ensureLayout();
                while (true) {
                    if (token.isRequested() || Thread.currentThread().isInterrupted())
                        throw new InterruptedIOException("Cache startup cancelled");
                    try {
                        opened = NativeCoordination.open(layout, token);
                        break;
                    } catch (StorageResult.OpenException busy) {
                        if (busy.result().failure() != StorageResult.Failure.RESOURCE_BUSY)
                            throw busy;
                    }
                }
                guard.verify();
                synchronized (this) {
                    registration = opened;
                    opened = null;
                }
            } catch (StorageResult.OpenException failure) {
                if (failure.result().failure() == StorageResult.Failure.CANCELLED)
                    throw new InterruptedIOException("Cache startup cancelled");
                throw new IOException("Cache root registration failed: " + failure.result(), failure);
            } finally {
                if (opened != null)
                    opened.close();
                synchronized (this) {
                    opening = false;
                    notifyAll();
                }
            }
        }
    }
}
