package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.gui.GuiFrameTasks;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.TestExpressionModules;
import com.elfmcys.ysm.expression.host.InvocationInputs;
import dev.semaweave.RoamingRole;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class EntityExecutionLifecycleTest {
    static final class GuiJob implements GuiFrameTasks.Job {
        private final EntityExecutionLifecycle<?> owner;
        private final java.util.function.Consumer<GuiJob> body;

        GuiJob(EntityExecutionLifecycle<?> owner, java.util.function.Consumer<GuiJob> body) {
            this.owner = owner;
            this.body = body;
            owner.reserveGuiTask(this);
        }

        public void run() {
            owner.runGuiTask(this, () -> body.accept(this));
        }

        public void complete(Throwable failure) {
            owner.completeGuiTask(this, failure);
        }

        public void reject() {
            owner.releaseGuiTask(this);
        }

        public void publish() {}

        public void finish() {}
    }

    @Test
    void guiReservationSealsReadsUntilFrameHandoffAndCannotAuthorizeAnotherOwner() {
        try (var runtime = new EntityExpressionRuntime(); var other = new EntityExpressionRuntime()) {
            var lifecycle = new EntityExecutionLifecycle<>(runtime, () -> {
            }, failure -> fail(failure));
            var another = new EntityExecutionLifecycle<>(other, () -> {
            }, failure -> fail(failure));
            var input = new EntityExpressionRuntime.InvocationInputs(
                new InvocationInputs<net.minecraft.world.entity.Entity>() {});
            var task = new GuiJob(lifecycle, permit -> {
                lifecycle.assertStateAccess();
                lifecycle.assertSubjectAccess();
                assertEquals(0, runtime.generation());
                assertThrows(IllegalStateException.class, lifecycle::endUse);
                assertThrows(IllegalStateException.class, lifecycle::retire);
                assertThrows(IllegalStateException.class, runtime::invalidate);
                assertThrows(IllegalStateException.class, runtime::clear);
                assertThrows(IllegalStateException.class, runtime::prepareExecution);
                assertThrows(IllegalStateException.class, () -> another.inCall(() -> null));
                assertThrows(IllegalStateException.class, another::assertSubjectAccess);
                assertThrows(IllegalStateException.class, other::generation);
                assertThrows(IllegalStateException.class, () -> other.observe(input, ignored -> null));
            });
            assertThrows(IllegalStateException.class, lifecycle::assertStateAccess);
            assertThrows(IllegalStateException.class, lifecycle::assertSubjectAccess);
            assertThrows(IllegalStateException.class, runtime::generation);
            assertThrows(IllegalStateException.class, lifecycle::endUse);
            assertThrows(IllegalStateException.class, () -> lifecycle.inDraw(() -> null));
            assertThrows(IllegalStateException.class, () -> runtime.observe(input, ignored -> null));
            var inline = new ClientSharedFactWindowTest.Job(() -> {
            }, () -> {
                assertTrue(lifecycle.hasTask());
                assertThrows(IllegalStateException.class, lifecycle::assertSubjectAccess);
                assertThrows(IllegalStateException.class, runtime::generation);
            });
            assertNull(GuiFrameTasks.execute(List.of(inline, task), runnable -> new Thread(runnable).start()));
            assertFalse(lifecycle.hasTask());
            lifecycle.assertSubjectAccess();
            assertEquals(0, runtime.generation());
            assertThrows(IllegalStateException.class, () -> task.complete(null));
        }
    }

    @Test
    void guiInternalEntryPreservesCandidateCallAndDrawReentryRulesEvenOnTheMainThread() {
        try (var runtime = new EntityExpressionRuntime()) {
            var lifecycle = new EntityExecutionLifecycle<>(runtime, () -> {
            }, failure -> fail(failure));
            var task = new GuiJob(lifecycle, permit -> lifecycle.inTaskExecution(permit, () -> {
                runtime.prepareExecution();
                lifecycle.inCandidate(() -> {
                    assertThrows(IllegalStateException.class, () -> lifecycle.inCall(() -> null));
                    assertThrows(IllegalStateException.class, lifecycle::endUse);
                    assertTrue(lifecycle.tryInstallation(() -> "reentered").isEmpty());
                    return null;
                });
                lifecycle.inCall(() -> {
                    assertThrows(IllegalStateException.class, () -> lifecycle.inCandidate(() -> null));
                    assertThrows(IllegalStateException.class, () -> lifecycle.inDraw(() -> null));
                    assertThrows(IllegalStateException.class, runtime::clear);
                    return null;
                });
                assertThrows(IllegalStateException.class, lifecycle::awaitTask);
                assertThrows(IllegalStateException.class, () -> lifecycle.reserveGuiTask(new Object()));
                assertThrows(IllegalStateException.class, () -> permit.complete(null));
                return null;
            }));
            task.run();
            assertThrows(IllegalStateException.class, runtime::generation);
            task.complete(null);
        }
    }

    @Test
    void rejectedAndRetiredReservationsDoNotGrantExecution() throws Exception {
        try (var runtime = new EntityExpressionRuntime()) {
            var lifecycle = new EntityExecutionLifecycle<>(runtime, () -> {
            }, failure -> fail(failure));
            var task = new GuiJob(lifecycle, ignored -> fail("Rejected task executed"));
            task.reject();
            assertFalse(lifecycle.hasTask());
            assertEquals(0, runtime.generation());
            assertThrows(IllegalStateException.class, task::run);
            assertThrows(IllegalStateException.class, () -> task.complete(null));
            var next = new GuiJob(lifecycle, permit -> {
                assertThrows(IllegalStateException.class, () -> lifecycle.inTaskExecution(task, () -> null));
                assertThrows(IllegalStateException.class, () -> lifecycle.inWorldExecution(() -> null));
                assertThrows(IllegalStateException.class, runtime::prepareExecution);
            });
            next.run();
            next.complete(null);
            var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            var worker = new Thread(() -> {
                try {
                    runtime.prepareExecution();
                } catch (Throwable expected) {
                    failure.set(expected);
                }
            });
            worker.start();
            worker.join(5000);
            assertInstanceOf(IllegalStateException.class, failure.get());
            lifecycle.retire();
            assertThrows(IllegalStateException.class, () -> lifecycle.reserveGuiTask(new Object()));
        }
    }

    @Test
    void guiFailedSharedActivationDefersCleanupAndPreservesTheTaskFailure() {
        var events = new ArrayList<String>();
        var primary = new IllegalArgumentException("task");
        var cleanup = new IllegalStateException("cleanup");
        try (var runtime = new EntityExpressionRuntime()) {
            var lifecycle = new EntityExecutionLifecycle<>(runtime, () -> {
                events.add("close");
                throw cleanup;
            }, failure -> {
            }, scheduler(Runnable::run));
            var task = new GuiJob(lifecycle, permit -> lifecycle.inTaskExecution(permit, () -> {
                try {
                    lifecycle.endInstallationUse();
                    assertTrue(lifecycle.isEndingUse());
                    assertTrue(events.isEmpty());
                    throw primary;
                } finally {
                    events.add("execution-exit");
                }
            }));
            assertSame(primary, GuiFrameTasks.execute(List.of(task), Runnable::run));
            assertEquals(List.of("execution-exit", "close"), events);
            assertArrayEquals(new Throwable[] {cleanup}, primary.getSuppressed());
            assertFalse(lifecycle.hasTask());
            assertEquals(0, runtime.generation());
        }
    }

    @Test
    void guiBatchPublishesFinallyWritesBeforeTranslatingWorkerFailureOnTheOwner() {
        var main = Thread.currentThread();
        var result = new Nested();
        var primary = new IllegalArgumentException("worker");
        var translated = new ArrayList<Throwable>();
        try (var runtime = new EntityExpressionRuntime()) {
            var lifecycle = new EntityExecutionLifecycle<>(runtime, () -> {
            }, failure -> {
                assertSame(main, Thread.currentThread());
                assertEquals(31, result.value);
                runtime.generation();
                translated.add(failure);
            });
            var task = new GuiJob(lifecycle, permit -> {
                try {
                    throw primary;
                } finally {
                    result.value = 31;
                }
            });
            var inline = new ClientSharedFactWindowTest.Job(() -> {
            }, () -> {
            });
            assertSame(primary, GuiFrameTasks.execute(List.of(inline, task), work -> new Thread(work).start()));
            assertEquals(List.of(primary), translated);
            assertEquals(0, primary.getSuppressed().length);
            assertFalse(lifecycle.hasTask());
        }
    }

    @Test
    void guiCompletionPromotesFatalFailureHandlingAndCleanupWithoutLosingTheOriginalTask() {
        for (boolean failCleanup : List.of(false, true)) {
            for (var fatal : List.of(new InternalError("fatal"), new OutOfMemoryError("oom"), new ThreadDeath())) {
                var primary = new IllegalArgumentException("task");
                var closed = new java.util.concurrent.atomic.AtomicInteger();
                try (var runtime = new EntityExpressionRuntime()) {
                    var lifecycle = new EntityExecutionLifecycle<>(runtime, () -> {
                        closed.incrementAndGet();
                        if (failCleanup)
                            throw fatal;
                    }, failure -> {
                        assertSame(primary, failure);
                        if (!failCleanup)
                            throw fatal;
                    });
                    var task = new GuiJob(lifecycle, permit -> lifecycle.inTaskExecution(permit, () -> {
                        if (failCleanup)
                            lifecycle.endInstallationUse();
                        throw primary;
                    }));
                    assertSame(fatal, GuiFrameTasks.execute(List.of(task), Runnable::run));
                    assertArrayEquals(new Throwable[] {primary}, fatal.getSuppressed());
                    assertEquals(failCleanup ? 1 : 0, closed.get());
                    assertFalse(lifecycle.hasTask());
                    assertFalse(lifecycle.isEndingUse());
                    assertEquals(0, runtime.generation());
                }
            }
        }
    }

    @Test
    void guiDeferredEndingUsePromotesFatalCleanupAfterProjectionFailureButKeepsTheExistingOomBoundary()
        throws Exception {
        for (var cleanup : List.of(new InternalError("fatal"), new ThreadDeath(), new OutOfMemoryError("oom"))) {
            try (var module = TestExpressionModules.create(Set.of("value"));
                var runtime = new EntityExpressionRuntime()) {
                TestExpressionModules.replace(runtime, module, Map.of(), RoamingRole.PRODUCER);
                runtime.initializeRoaming(com.elfmcys.ysm.expression.TestRoamingPayloads.empty());
                var installation = runtime.snapshot().orElseThrow().installation();
                var projection = new IllegalStateException("projection");
                var closed = new java.util.concurrent.atomic.AtomicInteger();
                var lifecycle = new EntityExecutionLifecycle<>(runtime, () -> {
                    closed.incrementAndGet();
                    throw cleanup;
                }, failure -> fail(failure));
                var inputs = new EntityExpressionRuntime.InvocationInputs(
                    new InvocationInputs<net.minecraft.world.entity.Entity>() {});
                var task = new GuiJob(lifecycle, permit -> lifecycle.inTaskExecution(permit, () -> {
                    runtime.normalUpdate(inputs, evaluation -> {
                        runtime.roamingState().orElseThrow()
                            .write((short)runtime.roamingState().orElseThrow().fieldNames().indexOf("value"), 7);
                        return null;
                    }, delta -> {
                        throw projection;
                    });
                    lifecycle.endInstallationUse();
                    return null;
                }));
                var inline = new ClientSharedFactWindowTest.Job(() -> {
                }, () -> {
                    assertTrue(lifecycle.hasTask());
                    assertTrue(lifecycle.isEndingUse());
                    assertEquals(0, closed.get());
                    assertThrows(IllegalStateException.class, runtime::generation);
                });
                var failure = GuiFrameTasks.execute(List.of(inline, task), work -> new Thread(work).start());
                if (cleanup instanceof OutOfMemoryError) {
                    assertSame(projection, failure);
                    assertArrayEquals(new Throwable[] {cleanup}, projection.getSuppressed());
                } else {
                    assertSame(cleanup, failure);
                    assertArrayEquals(new Throwable[] {projection}, cleanup.getSuppressed());
                }
                assertEquals(1, closed.get());
                assertFalse(lifecycle.hasTask());
                assertFalse(lifecycle.isEndingUse());
                assertFalse(installation.commit(() -> fail("Failed cleanup left the installation open")));
            }
        }
    }

    @Test
    void completedButUnjoinedTaskRemainsBusy() throws Exception {
        try (var runtime = new EntityExpressionRuntime()) {
            var queue = new ArrayList<Runnable>();
            var lifecycle = new EntityExecutionLifecycle<>(runtime, () -> {
            }, failure -> fail(failure), scheduler(queue::add));
            lifecycle.submit(() -> {
                lifecycle.assertSubjectAccess();
                lifecycle.assertStateAccess();
                return 42;
            });
            lifecycle.assertSubjectAccess();
            assertThrows(IllegalStateException.class, lifecycle::assertStateAccess);
            var worker = new Thread(queue.get(0));
            worker.start();
            worker.join(5000);
            assertFalse(worker.isAlive());
            lifecycle.assertSubjectAccess();
            assertThrows(IllegalStateException.class, lifecycle::assertStateAccess);
            assertTrue(lifecycle.tryInstallation(() -> {
                throw new AssertionError("Unjoined task was read");
            }).isEmpty());
            assertThrows(IllegalStateException.class, runtime::clear);
            assertThrows(IllegalStateException.class, runtime::prepareExecution);
            lifecycle.awaitTask();
            assertEquals("installed", lifecycle.tryInstallation(() -> "installed").orElseThrow());
        }
    }

    @Test
    void correspondingGetPublishesOrdinaryFieldsIncludingFinallyOnSuccessAndFailure() {
        for (boolean fail : List.of(false, true)) {
            class Values {
                int result;
                final Nested nested = new Nested();
            }
            class Holder {
                final Values values = new Values();
            }
            var holder = new Holder();
            var failures = new ArrayList<Throwable>();
            try (var runtime = new EntityExpressionRuntime()) {
                var lifecycle = new EntityExecutionLifecycle<>(runtime, () -> {
                }, failures::add, scheduler(task -> new Thread(task).start()));
                lifecycle.submit(() -> {
                    try {
                        holder.values.result = 17;
                        if (fail)
                            throw new IllegalArgumentException("fixture failure");
                        return null;
                    } finally {
                        holder.values.nested.value = 29;
                    }
                });
                // No worker-to-main signal is consumed before this get.
                lifecycle.awaitTask();
                assertEquals(17, holder.values.result);
                assertEquals(29, holder.values.nested.value);
                assertEquals(fail ? 1 : 0, failures.size());
            }
        }
    }

    static EntityExecutionLifecycle.Scheduler scheduler(java.util.concurrent.Executor executor) {
        return new EntityExecutionLifecycle.Scheduler() {
            @Override
            public void execute(Runnable task) {
                executor.execute(task);
            }

            @Override
            public boolean tryTakeQueued(Runnable task) {
                return false;
            }
        };
    }

    static final class QueuedScheduler implements EntityExecutionLifecycle.Scheduler {
        final BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        int claims;

        @Override
        public void execute(Runnable task) {
            tasks.add(task);
        }

        @Override
        public boolean tryTakeQueued(Runnable task) {
            claims++;
            return tasks.remove(task);
        }
    }

    private static final class Nested {
        int value;
    }

    @Test
    void endingUseAdoptsPendingLocalDeltaBeforeSealingTheInstallation() {
        for (boolean permanently : List.of(false, true)) {
            for (boolean asynchronous : List.of(false, true)) {
                try (var module = TestExpressionModules.create(Set.of("value"));
                    var runtime = new EntityExpressionRuntime()) {
                    TestExpressionModules.replace(runtime, module, Map.of(), RoamingRole.PRODUCER);
                    runtime.initializeRoaming(com.elfmcys.ysm.expression.TestRoamingPayloads.empty());
                    var installation = runtime.snapshot().orElseThrow().installation();
                    var retained = new java.util.HashMap<String, Float>();
                    var events = new ArrayList<String>();
                    var lifecycle = new EntityExecutionLifecycle<>(runtime, () -> {
                        events.add("close");
                        runtime.clear();
                    }, failure -> fail(failure), scheduler(task -> new Thread(task).start()));
                    var inputs = new EntityExpressionRuntime.InvocationInputs(
                        new InvocationInputs<net.minecraft.world.entity.Entity>() {});
                    java.util.function.Supplier<Object> update = () -> runtime.normalUpdate(inputs, evaluation -> {
                        runtime.roamingState().orElseThrow()
                            .write((short)runtime.roamingState().orElseThrow().fieldNames().indexOf("value"), 7);
                        return null;
                    }, delta -> {
                        assertTrue(
                            installation.commit(() -> retained.putAll(com.elfmcys.ysm.expression.TestRoamingPayloads
                                .named(delta, installation.roamingFields()))));
                        events.add("adopt");
                    });
                    if (asynchronous)
                        lifecycle.submit(update);
                    else
                        update.get();
                    assertTrue(retained.isEmpty());

                    if (permanently)
                        lifecycle.retire();
                    else
                        lifecycle.endUse();

                    assertEquals(Map.of("value", 7F), retained);
                    assertEquals(List.of("adopt", "close"), events);
                    assertFalse(installation.commit(() -> fail("Retired installation committed")));
                    assertEquals(permanently, lifecycle.isRetired());
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void adoptionAndTaskFailurePreservePriorityAndStillSealAndCleanUp(boolean fatalProjection) {
        try (var module = TestExpressionModules.create(Set.of("value")); var runtime = new EntityExpressionRuntime()) {
            TestExpressionModules.replace(runtime, module, Map.of(), RoamingRole.PRODUCER);
            runtime.initializeRoaming(com.elfmcys.ysm.expression.TestRoamingPayloads.empty());
            var installation = runtime.snapshot().orElseThrow().installation();
            var original = new IllegalArgumentException("task");
            var adoptionFailure =
                fatalProjection ? new InternalError("adoption") : new IllegalStateException("adoption");
            var closeFailure = new IllegalStateException("close");
            var events = new ArrayList<String>();
            var lifecycle = new EntityExecutionLifecycle<>(runtime, () -> {
                events.add("close");
                throw closeFailure;
            }, failure -> {
                throw (RuntimeException)failure;
            }, scheduler(task -> new Thread(task).start()));
            var inputs = new EntityExpressionRuntime.InvocationInputs(
                new InvocationInputs<net.minecraft.world.entity.Entity>() {});
            lifecycle.submit(() -> {
                runtime.normalUpdate(inputs, evaluation -> {
                    runtime.roamingState().orElseThrow()
                        .write((short)runtime.roamingState().orElseThrow().fieldNames().indexOf("value"), 7);
                    return null;
                }, delta -> {
                    events.add("adopt");
                    if (adoptionFailure instanceof Error fatal)
                        throw fatal;
                    throw (RuntimeException)adoptionFailure;
                });
                try {
                    throw original;
                } finally {
                    events.add("worker finished");
                }
            });

            var propagated = assertThrows(Throwable.class, lifecycle::retire);
            if (fatalProjection) {
                assertSame(adoptionFailure, propagated);
                assertArrayEquals(new Throwable[] {original, closeFailure}, adoptionFailure.getSuppressed());
            } else {
                assertSame(original, propagated);
                assertArrayEquals(new Throwable[] {adoptionFailure, closeFailure}, original.getSuppressed());
            }
            assertEquals(List.of("worker finished", "adopt", "close"), events);
            assertFalse(lifecycle.hasTask());
            assertFalse(lifecycle.isEndingUse());
            assertFalse(installation.commit(() -> fail("Failed retirement left the installation open")));
            assertTrue(lifecycle.isRetired());
        }
    }

    @Test
    void retirementWaitsThroughInterruptAndCleanupFollowsExecutionFinally() throws Exception {
        var events = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var runtime = new EntityExpressionRuntime()) {
            var lifecycle = new EntityExecutionLifecycle<>(runtime, () -> events.add("close"), failure -> fail(failure),
                scheduler(task -> new Thread(task).start()));
            lifecycle.submit(() -> {
                try {
                    entered.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                    events.add("last-consumption");
                    return null;
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                } finally {
                    events.add("execution-exit");
                }
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var main = Thread.currentThread();
            var gate = new Thread(() -> {
                while (main.getState() != Thread.State.WAITING)
                    Thread.onSpinWait();
                release.countDown();
            });
            gate.start();
            main.interrupt();
            lifecycle.retire();
            events.add("retire-return");
            assertTrue(Thread.interrupted());
            gate.join(5000);
            assertEquals(List.of("last-consumption", "execution-exit", "close", "retire-return"), events);
            assertTrue(lifecycle.tryInstallation(() -> "revived").isEmpty());
        } finally {
            release.countDown();
            Thread.interrupted();
        }
    }

    @Test
    void workerLifecycleAndSynchronousEvaluationReentryChangeNothing() {
        var closes = new ArrayList<String>();
        try (var runtime = new EntityExpressionRuntime()) {
            var lifecycle = new EntityExecutionLifecycle<>(runtime, () -> closes.add("close"), failure -> fail(failure),
                scheduler(task -> new Thread(task).start()));
            lifecycle.submit(() -> {
                assertThrows(IllegalStateException.class, lifecycle::endUse);
                assertThrows(IllegalStateException.class, lifecycle::retire);
                return null;
            });
            lifecycle.awaitTask();
            lifecycle.inCall(() -> {
                assertThrows(IllegalStateException.class, lifecycle::endUse);
                return null;
            });
            assertTrue(closes.isEmpty());
            assertFalse(lifecycle.isRetired());
        }
    }

    @Test
    void drawRevokesImmediatelyAndClosesAfterBorrowEvenWhenCallbackFails() {
        var events = new ArrayList<String>();
        var original = new IllegalArgumentException("draw");
        var closeFailure = new IllegalStateException("close");
        try (var runtime = new EntityExpressionRuntime()) {
            var lifecycle = new EntityExecutionLifecycle<>(runtime, () -> {
                events.add("close");
                throw closeFailure;
            }, failure -> fail(failure));
            assertSame(original, assertThrows(IllegalArgumentException.class, () -> lifecycle.inDraw(() -> {
                lifecycle.retire();
                assertTrue(lifecycle.isRetired());
                assertTrue(events.isEmpty());
                throw original;
            })));
            assertEquals(List.of("close"), events);
            assertArrayEquals(new Throwable[] {closeFailure}, original.getSuppressed());
        }
    }

    @Test
    void candidateCannotReenterInstallation() {
        try (var runtime = new EntityExpressionRuntime()) {
            var lifecycle = new EntityExecutionLifecycle<>(runtime, () -> {
            }, failure -> fail(failure));
            assertTrue(lifecycle.inCandidate(() -> lifecycle.tryInstallation(() -> "invalid").isEmpty()));
        }
    }
}
