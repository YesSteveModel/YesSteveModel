package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.natives.storage.NativeCacheCatalog;
import com.elfmcys.ysm.natives.storage.NativePlayerData;
import com.elfmcys.ysm.natives.storage.StorageDeliveryException;
import com.elfmcys.ysm.natives.storage.StorageResult;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import java.io.InterruptedIOException;
import java.nio.channels.ClosedChannelException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class DatabaseWorkTest {
    @TempDir
    Path temp;

    @Test
    void boundedAdmissionCancellationAndCloseKeepResourcesUntilActualReturn() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var owner = new AtomicReference<NativePlayerData>();
        var borrowedToken = new AtomicReference<NativeCancellation>();
        try (var work = new DatabaseWork()) {
            var resource = work.createResource(token -> NativePlayerData.open(temp, token));
            var active = work.submit(resource, (db, cancelled) -> {
                owner.set(db);
                borrowedToken.set(cancelled);
                var committed = db.putPreference(
                    NativePlayerData.PreferenceKey.roaming(UUID.randomUUID(), PublishedModelId.INTRINSIC_DEFAULT),
                    ArrayBuffer.borrow(new byte[] {7}), 1, cancelled);
                assertTrue(committed.committed());
                entered.countDown();
                awaitUninterruptibly(release);
                assertTrue(cancelled.isRequested());
                return committed;
            });
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            var neverOpen = work.createResource(token -> {
                throw new AssertionError("Cancelled queued work must not open storage");
            });
            var queued = new ArrayList<DatabaseWork.Job<Void>>();
            for (int index = 0; index < 63; index++)
                queued.add(work.submit(neverOpen, (unused, cancelled) -> {
                    throw new AssertionError("Queued work must be cancelled");
                }));
            var overCapacity =
                work.submit(resource, (db, cancelled) -> StorageResult.<Void>refused(StorageResult.Failure.INTERNAL))
                    .result().toCompletableFuture().get(1, TimeUnit.SECONDS);
            assertEquals(StorageResult.Failure.CAPACITY, overCapacity.failure());
            assertEquals(StorageResult.Outcome.REJECTED, overCapacity.outcome());
            var tokenField = queued.get(0).getClass().getDeclaredField("token");
            tokenField.setAccessible(true);
            var queuedToken = (NativeCancellation)tokenField.get(queued.get(0));
            queued.get(0).cancel();
            assertEquals(StorageResult.Outcome.CANCELLED,
                queued.get(0).result().toCompletableFuture().get(1, TimeUnit.SECONDS).outcome());
            assertThrows(IllegalStateException.class, queuedToken::isRequested);
            queued.get(0).cancel();
            var closed = new CountDownLatch(1);
            var closer = new Thread(() -> {
                work.close();
                closed.countDown();
            });
            closer.start();
            assertEquals(StorageResult.Failure.CLOSED,
                queued.get(1).result().toCompletableFuture().get(2, TimeUnit.SECONDS).failure());
            assertFalse(active.result().toCompletableFuture().isDone());
            assertEquals(1, closed.getCount());
            assertNotEquals(0, owner.get().get());
            long cancelDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!borrowedToken.get().isRequested() && System.nanoTime() < cancelDeadline)
                Thread.sleep(1);
            assertTrue(borrowedToken.get().isRequested());
            release.countDown();
            assertTrue(closed.await(2, TimeUnit.SECONDS));
            assertTrue(active.result().toCompletableFuture().get().committed());
            assertThrows(IllegalStateException.class, owner.get()::get);
            assertThrows(IllegalStateException.class, borrowedToken.get()::isRequested);
            var afterClose =
                work.submit(resource, (db, cancelled) -> StorageResult.<Void>refused(StorageResult.Failure.INTERNAL))
                    .result().toCompletableFuture().get();
            assertEquals(StorageResult.Failure.CLOSED, afterClose.failure());
            assertEquals(StorageResult.Outcome.REJECTED, afterClose.outcome());
        } finally {
            release.countDown();
        }
    }

    @Test
    void idleWorkerReusesTheSameBusinessObjectAndUnusedResourceNeverOpens() throws Exception {
        var opens = new AtomicInteger();
        var firstOwner = new AtomicReference<NativePlayerData>();
        try (var work = new DatabaseWork()) {
            var resource = work.createResource(token -> {
                opens.incrementAndGet();
                return NativePlayerData.open(temp, token);
            });
            work.createResource(token -> {
                throw new AssertionError("An unused business resource must not open storage");
            });
            var key = NativePlayerData.PreferenceKey.roaming(UUID.randomUUID(), PublishedModelId.INTRINSIC_DEFAULT);
            var first = work.submit(resource, (db, cancelled) -> {
                firstOwner.set(db);
                return db.putPreference(key, ArrayBuffer.borrow(new byte[0]), 0, cancelled);
            });
            assertTrue(first.result().toCompletableFuture().get(2, TimeUnit.SECONDS).committed());
            work.awaitIdle();
            var later = work.submit(resource, (db, cancelled) -> {
                assertSame(firstOwner.get(), db);
                return db.readPreference(key, cancelled);
            });
            assertEquals(StorageResult.Outcome.FOUND,
                later.result().toCompletableFuture().get(2, TimeUnit.SECONDS).outcome());
            assertEquals(1, opens.get());
            var inaccessible =
                work.createResource(token -> NativePlayerData.open(temp.resolve("missing/parent"), token));
            var failed = work.submit(inaccessible, (db, cancelled) -> db.readPreference(key, cancelled));
            assertEquals(StorageResult.Failure.ACCESS_IO,
                failed.result().toCompletableFuture().get(2, TimeUnit.SECONDS).failure());
        }
        assertThrows(IllegalStateException.class, firstOwner.get()::get);
    }

    @Test
    void deliveryFailureRemainsExceptionalWithItsKnownCommitAndDoesNotPoisonTheNextToken() throws Exception {
        var injected = new OutOfMemoryError("Injected result construction failure");
        var token = new AtomicReference<NativeCancellation>();
        try (var work = new DatabaseWork()) {
            var resource = work.createResource(cancelled -> NativePlayerData.open(temp, cancelled));
            var key = NativePlayerData.PreferenceKey.roaming(UUID.randomUUID(), PublishedModelId.INTRINSIC_DEFAULT);
            var job = work.submit(resource, (db, cancelled) -> {
                token.set(cancelled);
                var committed = db.putPreference(key, ArrayBuffer.borrow(new byte[] {9}), 1, cancelled);
                throw StorageDeliveryException.after(committed, injected);
            });
            var failed = assertThrows(ExecutionException.class,
                () -> job.result().toCompletableFuture().get(2, TimeUnit.SECONDS));
            var delivery = assertInstanceOf(StorageDeliveryException.class, failed.getCause());
            assertEquals(StorageDeliveryException.CommitState.COMMITTED, delivery.commitState());
            assertSame(injected, delivery.getCause());
            assertThrows(IllegalStateException.class, token.get()::isRequested);
            var read = work.submit(resource, (db, cancelled) -> {
                assertFalse(cancelled.isRequested());
                return db.readPreference(key, cancelled);
            }).result().toCompletableFuture().get(2, TimeUnit.SECONDS);
            assertEquals(9, read.rows().get(0).value().nio().get());
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void cacheJobReturnsItsBorrowBeforeNotifyingObservers(boolean index, boolean fail) throws Exception {
        var entered = new CountDownLatch(1);
        var execute = new CountDownLatch(1);
        var notified = new CountDownLatch(1);
        var releaseNotification = new CountDownLatch(1);
        var error = new IllegalStateException("Execution failed after opening the database");
        try (var cache = new AtomicSharedCache(temp)) {
            var result = submit(cache, index, (db, token) -> {
                var state = db.readMaintenance(token);
                entered.countDown();
                awaitUninterruptibly(execute);
                if (fail)
                    throw error;
                return state;
            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var observer = result.whenComplete((value, failed) -> {
                    notified.countDown();
                    awaitUninterruptibly(releaseNotification);
                });
                execute.countDown();
                assertTrue(notified.await(5, TimeUnit.SECONDS));
                CompletableFuture.runAsync(cache.coordinator()::close).get(5, TimeUnit.SECONDS);
                assertFalse(observer.toCompletableFuture().isDone());
                releaseNotification.countDown();
                if (fail)
                    assertSame(error, assertThrows(ExecutionException.class,
                        () -> observer.toCompletableFuture().get(5, TimeUnit.SECONDS)).getCause());
                else
                    assertTrue(observer.toCompletableFuture().get(5, TimeUnit.SECONDS).succeeded());
            } finally {
                execute.countDown();
                releaseNotification.countDown();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectedOrDiscardedCacheWorkDoesNotPinTheRoot(boolean index) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var work = new DatabaseWork(); var cache = new AtomicSharedCache(temp)) {
            cache.databaseWork(work);
            work.submitTask(token -> {
                entered.countDown();
                awaitUninterruptibly(release);
                return StorageResult.refused(StorageResult.Failure.CANCELLED);
            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertThrows(NullPointerException.class, () -> work.submitTask(null, cache.coordinator().borrow()));
                var cancelled = work.submitTask(token -> fail("Cancelled work ran"), cache.coordinator().borrow());
                cancelled.cancel();
                assertEquals(StorageResult.Failure.CANCELLED, cancelled.poll().failure());
                DatabaseWork.Operation<NativeCacheCatalog, Void> unexpected = (db, token) -> fail("Work ran");
                var queued = submit(cache, index, unexpected).toCompletableFuture();
                for (int i = 2; i < DatabaseWork.MAXIMUM_JOBS; i++)
                    work.submitTask(token -> fail("Queued work ran"));
                assertEquals(StorageResult.Failure.CAPACITY,
                    submit(cache, index, unexpected).toCompletableFuture().get(5, TimeUnit.SECONDS).failure());

                var close = CompletableFuture.runAsync(work::close);
                assertEquals(StorageResult.Failure.CLOSED, queued.get(5, TimeUnit.SECONDS).failure());
                assertEquals(StorageResult.Failure.CLOSED,
                    submit(cache, index, unexpected).toCompletableFuture().get(5, TimeUnit.SECONDS).failure());
                CompletableFuture.runAsync(cache.coordinator()::close).get(5, TimeUnit.SECONDS);
                assertFalse(close.isDone());
                if (index)
                    assertInstanceOf(ClosedChannelException.class, assertThrows(ExecutionException.class,
                        () -> submit(cache, true, unexpected).toCompletableFuture().get()).getCause());
                else
                    assertThrows(ClosedChannelException.class, () -> submit(cache, false, unexpected));
                release.countDown();
                close.get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptingSynchronousCacheCallWaitsForActualDatabaseReturn(boolean index) throws Exception {
        var entered = new CountDownLatch(1);
        var execute = new CountDownLatch(1);
        var cancellation = new AtomicReference<NativeCancellation>();
        var finished = new CompletableFuture<Boolean>();
        try (var cache = new AtomicSharedCache(temp)) {
            var caller = new Thread(() -> {
                try {
                    DatabaseWork.Operation<NativeCacheCatalog, Void> operation = (db, token) -> {
                        assertTrue(db.readMaintenance(token).succeeded());
                        cancellation.set(token);
                        entered.countDown();
                        awaitUninterruptibly(execute);
                        return StorageResult.refused(StorageResult.Failure.CANCELLED);
                    };
                    if (index)
                        cache.catalogIndex().execute(operation);
                    else
                        cache.catalog().execute(operation);
                    finished.completeExceptionally(new AssertionError("Expected interruption"));
                } catch (InterruptedIOException expected) {
                    finished.complete(Thread.currentThread().isInterrupted());
                } catch (Throwable failure) {
                    finished.completeExceptionally(failure);
                }
            });
            caller.start();
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                caller.interrupt();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!cancellation.get().isRequested() && System.nanoTime() < deadline)
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                assertTrue(cancellation.get().isRequested());
                var closed = CompletableFuture.runAsync(cache.coordinator()::close);
                assertThrows(java.util.concurrent.TimeoutException.class, () -> closed.get(50, TimeUnit.MILLISECONDS));
                assertFalse(finished.isDone());
                execute.countDown();
                assertTrue(finished.get(5, TimeUnit.SECONDS));
                closed.get(5, TimeUnit.SECONDS);
            } finally {
                execute.countDown();
                caller.join(5000);
            }
        }
    }

    private static <T> CompletionStage<StorageResult<T>> submit(AtomicSharedCache cache, boolean index,
        DatabaseWork.Operation<NativeCacheCatalog, T> operation) throws Exception {
        return index ? cache.catalogIndex().submit(operation) : cache.catalog().submit(operation);
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            try {
                if (!latch.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS))
                    throw new AssertionError("Controlled operation did not receive its release signal");
                break;
            } catch (InterruptedException ignored) {
                interrupted = true;
            }
        }
        if (interrupted)
            Thread.currentThread().interrupt();
    }
}
