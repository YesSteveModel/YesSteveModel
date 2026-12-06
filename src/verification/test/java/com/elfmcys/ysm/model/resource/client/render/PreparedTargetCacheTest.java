package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

final class PreparedTargetCacheTest {
    private final ClientResourceScheduler scheduler = new ClientResourceScheduler(2);

    @AfterEach
    void stopWorkers() throws InterruptedException {
        scheduler.shutdown();
        scheduler.awaitTermination();
    }

    @Test
    void sharedPreparationKeepsTheLoadingEndAndReportsReuseToTheOtherEnd() throws Exception {
        var constructions = new AtomicInteger();
        var owner = new Object();
        try (var blocked = block(WorkPriority.BACKGROUND);
            var cache = new PreparedTargetCache<String, Value>(scheduler); var logs = new TraceTestScope()) {
            var client = logs.client();
            var server = logs.startServer();
            client.set(TraceCategory.RESOURCE, true);
            server.set(TraceCategory.RESOURCE, true);
            CompletableFuture<PreparedTargetCache<String, Value>.Pin> pending;
            try (var ignored = StorageTrace.use(client.context())) {
                pending = acquire(cache, "shared", owner, background(), () -> cancelled -> {
                    constructions.incrementAndGet();
                    ResourceTrace.info(ResourceTrace.current(), "shared_load", "shared", "success");
                    return new Value();
                });
            }
            CompletableFuture<PreparedTargetCache<String, Value>.Pin> joined;
            try (var ignored = StorageTrace.use(server.context())) {
                joined = acquire(cache, "shared", owner, background(), () -> {
                    throw new AssertionError("The second consumer started its own producer");
                });
                assertFalse(joined.isDone());
            }
            blocked.close();
            try (var original = pending.get(10, TimeUnit.SECONDS); var waiting = joined.get(10, TimeUnit.SECONDS);
                var ignored = StorageTrace.use(server.context());
                var reused = acquire(cache, "shared", new Object(), background(), () -> {
                    throw new AssertionError("The second end rebuilt an already prepared target");
                }).join()) {
                assertSame(original.value(), waiting.value());
                assertSame(original.value(), reused.value());
                assertEquals(1, constructions.get());
                logs.flush();
                var lines = logs.events().stream().map(event -> event.getMessage().getFormattedMessage()).toList();
                assertEquals(1, lines.stream().filter(line -> line.contains(" shared_load ")).count());
                assertTrue(lines.stream().anyMatch(line -> line.contains("origin=client shared_load")));
                assertTrue(
                    lines.stream().anyMatch(line -> line.contains("origin=client prepared_load resource=shared")));
                assertTrue(lines.stream().anyMatch(line -> line.contains("origin=server ")
                    && line.contains("prepared-join=1") && line.contains("sample-prepared-join[6]=shared")));
                assertTrue(lines.stream().anyMatch(line -> line.contains("origin=server ")
                    && line.contains("prepared-reuse=1") && line.contains("sample-prepared-reuse[6]=shared")));
            }
        }
    }

    @Test
    void cancellationDoesNotCancelAnotherConsumerAndLastPinRetiresOnce() throws Exception {
        var constructions = new AtomicInteger();
        var inputsClosed = new AtomicInteger();
        var value = new Value();
        try (var blocked = block(WorkPriority.BACKGROUND);
            var owner = new PreparedTargetCache<String, Value>(scheduler)) {
            PreparedTargetCache.ProducerFactory<Value> producer = () -> {
                constructions.incrementAndGet();
                return new PreparedTargetCache.Producer<>() {
                    @Override
                    public Value produce(java.util.function.BooleanSupplier cancelled) {
                        assertFalse(cancelled.getAsBoolean());
                        return value;
                    }

                    @Override
                    public void close() {
                        inputsClosed.incrementAndGet();
                    }
                };
            };
            var first = acquire(owner, "same", background(), producer);
            var second = acquire(owner, "same", background(), producer);

            assertEquals(1, constructions.get());
            first.cancel(false);
            blocked.close();
            var retained = second.get(10, TimeUnit.SECONDS);
            assertTrue(first.isCancelled());
            assertSame(value, retained.value());
            assertEquals(1, inputsClosed.get());
            var later = acquire(owner, "same", background(), () -> {
                fail("ready target rebuilt");
                return null;
            }).join();
            retained.close();
            assertEquals(0, value.closes.get());
            later.close();
            later.close();

            assertEquals(1, value.closes.get());
            assertEquals(0, owner.size());
        }
    }

    @Test
    void readyPinsKeepSharedPreparationAliveAfterAdmissionOwnerCloses() throws Exception {
        var value = new Value();
        var owner = new PreparedTargetCache<String, Value>(scheduler);
        var first = acquire(owner, "same", background(), () -> cancelled -> value).get(10, TimeUnit.SECONDS);
        var second = acquire(owner, "same", background(), () -> {
            fail("a live target must retain its shared preparation");
            return null;
        }).get(10, TimeUnit.SECONDS);
        owner.close();
        assertEquals(0, owner.size());
        assertSame(value, first.value());
        assertSame(value, second.value());
        assertEquals(0, value.closes.get());
        first.close();
        assertSame(value, second.value());
        assertEquals(0, value.closes.get());
        second.close();
        second.close();
        assertEquals(1, value.closes.get());
    }

    @Test
    void localConsumerPromotesTheSharedProducerWithoutTakingCancellationOwnership() throws Exception {
        var productions = new AtomicInteger();
        var thread = new AtomicReference<Thread>();
        var local = background();
        try (var blocked = block(WorkPriority.BACKGROUND);
            var owner = new PreparedTargetCache<String, Value>(scheduler)) {
            var first = acquire(owner, "same", background(), () -> cancelled -> {
                productions.incrementAndGet();
                thread.set(Thread.currentThread());
                return new Value();
            });
            var second = acquire(owner, "same", local, () -> {
                fail("joined preparation rebuilt");
                return null;
            });
            assertTrue(first.cancel(false));
            local.promoteLocalPlayer();
            var pin = second.get(10, TimeUnit.SECONDS);
            assertEquals(1, productions.get());
            assertEquals(Thread.NORM_PRIORITY, thread.get().getPriority());
            assertEquals(1, blocked.release.getCount());
            pin.close();
            assertEquals(0, owner.size());
        }
    }

    @Test
    void promotionBeforePinRegistrationIsAppliedToTheNewProducer() throws Exception {
        var dispatch = background();
        dispatch.promoteLocalPlayer();
        try (var blocked = block(WorkPriority.BACKGROUND);
            var owner = new PreparedTargetCache<String, Value>(scheduler)) {
            var thread = new AtomicReference<Thread>();
            var pin = acquire(owner, "same", dispatch, () -> cancelled -> {
                thread.set(Thread.currentThread());
                return new Value();
            }).get(10, TimeUnit.SECONDS);
            assertEquals(Thread.NORM_PRIORITY, thread.get().getPriority());
            assertEquals(1, blocked.release.getCount());
            pin.close();
        }
    }

    @Test
    void lastCancellationSettlesAndLateResultCannotReplaceNewEntry() throws Exception {
        var oldValue = new Value();
        var newValue = new Value();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var owner = new PreparedTargetCache<String, Value>(scheduler)) {
            var old = acquire(owner, "same", background(), () -> cancelled -> {
                entered.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
                return oldValue;
            });
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                old.cancel(false);
                var current = acquire(owner, "same", background(), () -> cancelled -> newValue);
                assertFalse(current.isDone());
                release.countDown();
                var pin = current.get(10, TimeUnit.SECONDS);
                assertEquals(1, oldValue.closes.get());
                assertSame(newValue, pin.value());
                pin.close();
                assertEquals(1, newValue.closes.get());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void shutdownSettlesEveryAcceptedInterestAndDisposesLateProducer() throws Exception {
        var value = new Value();
        var owner = new PreparedTargetCache<String, Value>(scheduler);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try {
            var first = acquire(owner, "same", background(), () -> cancelled -> {
                entered.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
                return value;
            });
            var second = acquire(owner, "same", background(), () -> cancelled -> value);
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            owner.close();
            assertThrows(CancellationException.class, first::join);
            assertThrows(CancellationException.class, second::join);
            release.countDown();
            drainBackground();
            assertEquals(1, value.closes.get());
            assertThrows(CancellationException.class,
                () -> acquire(owner, "new", background(), () -> cancelled -> new Value()).join());
            assertEquals(0, owner.size());
        } finally {
            release.countDown();
            owner.close();
        }
    }

    @Test
    void shutdownWithdrawsUnstartedProducerAndClosesItsInputOnce() throws Exception {
        var inputsClosed = new AtomicInteger();
        var productions = new AtomicInteger();
        try (var blocked = block(WorkPriority.BACKGROUND);
            var owner = new PreparedTargetCache<String, Value>(scheduler)) {
            var first = acquire(owner, "same", background(), () -> new PreparedTargetCache.Producer<>() {
                @Override
                public Value produce(java.util.function.BooleanSupplier cancelled) {
                    productions.incrementAndGet();
                    return new Value();
                }

                @Override
                public void close() {
                    inputsClosed.incrementAndGet();
                }
            });
            var second = acquire(owner, "same", background(), () -> {
                fail("second producer");
                return null;
            });
            first.cancel(false);
            assertEquals(0, inputsClosed.get());
            owner.close();
            assertThrows(CancellationException.class, second::join);
            assertEquals(1, inputsClosed.get());
            assertEquals(0, owner.size());
            blocked.close();
            drainBackground();
            assertEquals(0, productions.get());
            assertEquals(1, inputsClosed.get());
        }
    }

    @Test
    void shutdownClosesEveryPendingProducerWhenTwoCleanupsThrowTheSameFailure() throws Exception {
        var failure = new IllegalStateException("shared cleanup failure");
        var inputsClosed = new AtomicInteger();
        var productions = new AtomicInteger();
        try (var blocked = block(WorkPriority.BACKGROUND);
            var owner = new PreparedTargetCache<String, Value>(scheduler)) {
            var requests = new java.util.ArrayList<CompletableFuture<?>>();
            for (int index = 0; index < 3; index++) {
                boolean failing = index < 2;
                requests
                    .add(acquire(owner, "pending-" + index, background(), () -> new PreparedTargetCache.Producer<>() {
                        @Override
                        public Value produce(java.util.function.BooleanSupplier cancelled) {
                            productions.incrementAndGet();
                            return new Value();
                        }

                        @Override
                        public void close() {
                            inputsClosed.incrementAndGet();
                            if (failing)
                                throw failure;
                        }
                    }));
            }
            var cleanup = assertThrows(IllegalStateException.class, owner::close);
            assertSame(failure, cleanup.getCause());
            requests.forEach(request -> assertThrows(CancellationException.class, request::join));
            assertEquals(3, inputsClosed.get());
            assertEquals(0, owner.size());
            blocked.close();
            drainBackground();
            assertEquals(0, productions.get());
            assertEquals(3, inputsClosed.get());
        }
    }

    @Test
    void distinctKeysProgressWithoutWaitingForAChild() throws Exception {
        try (var owner = new PreparedTargetCache<String, Value>(scheduler)) {
            var first = acquire(owner, "first", background(), () -> cancelled -> new Value());
            var second = acquire(owner, "second", background(), () -> cancelled -> new Value());
            first.get(10, TimeUnit.SECONDS).close();
            second.get(10, TimeUnit.SECONDS).close();
            assertEquals(0, owner.size());
        }
    }

    @Test
    void anotherOwnerStartsItsOwnPendingPreparationAndCanBorrowACompletedPin() throws Exception {
        var outer = new String("session");
        var replacement = new String("session");
        var builds = new AtomicInteger();
        try (var blocked = block(WorkPriority.BACKGROUND);
            var cache = new PreparedTargetCache<String, Value>(scheduler)) {
            var prior = acquire(cache, "target", outer, background(), () -> cancelled -> {
                builds.incrementAndGet();
                return new Value();
            });
            try (var next = acquire(cache, "target", replacement, scheduler.dispatch(WorkPriority.LOCAL_PLAYER),
                () -> cancelled -> {
                    builds.incrementAndGet();
                    return new Value();
                }).get(10, TimeUnit.SECONDS)) {
                assertFalse(prior.isDone());
                try (var borrowed = acquire(cache, "target", new Object(), background(), () -> {
                    throw new AssertionError("rebuilt completed preparation");
                }).join()) {
                    assertSame(next.value(), borrowed.value());
                }
                blocked.close();
                try (var first = prior.get(10, TimeUnit.SECONDS)) {
                    assertNotSame(first.value(), next.value());
                    assertEquals(2, builds.get());
                }
            }
        }
    }

    @Test
    void fixedInputsOnlyShareTheirExactPendingProduction() throws Exception {
        var firstInput = new String("snapshot");
        var secondInput = new String("snapshot");
        var retained = new AtomicInteger();
        PreparedTargetCache.ProducerFactory<Value> factory = () -> {
            retained.incrementAndGet();
            return cancelled -> new Value();
        };
        try (var blocked = block(WorkPriority.BACKGROUND);
            var cache = new PreparedTargetCache<String, Value>(scheduler)) {
            var ordinary = acquire(cache, "target", this, null, background(), factory);
            var first = acquire(cache, "target", this, firstInput, background(), factory);
            var shared = acquire(cache, "target", this, firstInput, background(), factory);
            var other = acquire(cache, "target", this, secondInput, background(), factory);
            assertEquals(3, retained.get());
            blocked.close();
            try (var normal = ordinary.get(10, TimeUnit.SECONDS); var fixed = first.join(); var joined = shared.join();
                var different = other.join()) {
                assertNotSame(normal.value(), fixed.value());
                assertSame(fixed.value(), joined.value());
                assertNotSame(fixed.value(), different.value());
                try (var later = acquire(cache, "target", this, firstInput, background(), factory).join()) {
                    assertNotSame(fixed.value(), later.value());
                    assertEquals(4, retained.get());
                }
            }
        }
    }

    private CompletableFuture<PreparedTargetCache<String, Value>.Pin> acquire(PreparedTargetCache<String, Value> cache,
        String key, ClientResourceScheduler.Dispatch dispatch, PreparedTargetCache.ProducerFactory<Value> producer) {
        return acquire(cache, key, this, dispatch, producer);
    }

    private CompletableFuture<PreparedTargetCache<String, Value>.Pin> acquire(PreparedTargetCache<String, Value> cache,
        String key, Object owner, ClientResourceScheduler.Dispatch dispatch,
        PreparedTargetCache.ProducerFactory<Value> producer) {
        return acquire(cache, key, owner, null, dispatch, producer);
    }

    private CompletableFuture<PreparedTargetCache<String, Value>.Pin> acquire(PreparedTargetCache<String, Value> cache,
        String key, Object owner, Object detached, ClientResourceScheduler.Dispatch dispatch,
        PreparedTargetCache.ProducerFactory<Value> producer) {
        var result = new CompletableFuture<PreparedTargetCache<String, Value>.Pin>();
        var cancel = cache.acquire(key, owner, detached, dispatch, producer, (pin, failure) -> {
            if (failure != null)
                result.completeExceptionally(failure);
            else if (!result.complete(pin))
                pin.close();
        });
        result.whenComplete((pin, error) -> {
            if (result.isCancelled())
                cancel.run();
        });
        return result;
    }

    private ClientResourceScheduler.Dispatch background() {
        return scheduler.dispatch(WorkPriority.BACKGROUND);
    }

    private void drainBackground() throws Exception {
        CompletableFuture.runAsync(() -> {
        }, scheduler.backgroundExecutor()).get(10, TimeUnit.SECONDS);
    }

    private BlockedWorker block(WorkPriority priority) throws InterruptedException {
        var blocked = new BlockedWorker();
        scheduler.dispatch(priority).execute(() -> {
            blocked.entered.countDown();
            try {
                assertTrue(blocked.release.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        });
        assertTrue(blocked.entered.await(10, TimeUnit.SECONDS));
        return blocked;
    }

    private static final class BlockedWorker implements AutoCloseable {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        @Override
        public void close() {
            release.countDown();
        }
    }

    private static final class Value implements AutoCloseable {
        private final AtomicInteger closes = new AtomicInteger();

        @Override
        public void close() {
            closes.incrementAndGet();
        }
    }
}
