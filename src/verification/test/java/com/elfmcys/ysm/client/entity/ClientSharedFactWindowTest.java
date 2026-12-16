package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.animation.AnimationParallelTicker;
import com.elfmcys.ysm.client.animation.FrameEffects;
import com.elfmcys.ysm.client.gui.GuiFrameTasks;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.host.EventArguments;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ClientSharedFactWindowTest {
    @Test
    void directProducerWaitsForIdleAndStillHonorsTheOuterBarrier() {
        try (var runtime = new EntityExpressionRuntime()) {
            var owner = new EntityExecutionLifecycle<>(runtime, () -> {
            }, failure -> fail(failure));
            var delivered = new ArrayList<Float>();
            var producer =
                new FrameEffects.Producer(owner::canAdoptProjection, args -> delivered.add(args.getFloat(0)), () -> {
                });
            owner.inCall(() -> {
                producer.sync(EventArguments.sync(1));
                assertTrue(delivered.isEmpty());
                return null;
            });
            assertFalse(FrameEffects.reading());
            assertEquals(List.of(1F), delivered);
            try (var frame = FrameEffects.open()) {
                owner.inCall(() -> {
                    producer.sync(EventArguments.sync(2));
                    return null;
                });
                assertEquals(List.of(1F), delivered);
            }
            assertEquals(List.of(1F, 2F), delivered);
        }
    }

    @Test
    void failedRenderStillClosesItsWorldInvocation() {
        var failure = new IllegalArgumentException("render failed");
        assertSame(failure,
            assertThrows(IllegalArgumentException.class, () -> AnimationParallelTicker.renderWorld(0, () -> {
                throw failure;
            })));
        assertFalse(AnimationParallelTicker.isInvocationActive());
    }

    @Test
    void ordinaryInvocationRetainsEffectsPastIndividualWorkerJoin() throws Exception {
        var reports = new Reports();
        var workers = Executors.newSingleThreadExecutor();
        try {
            AnimationParallelTicker.scheduleAll(0);
            try {
                workers.submit(FrameEffects.borrow(() -> reports.produce(1))).get(5, TimeUnit.SECONDS);
                assertTrue(reports.delivered.isEmpty());
                reports.producer.animationStopped();
                assertTrue(reports.delivered.isEmpty());
            } finally {
                AnimationParallelTicker.waitAll();
            }
            assertEquals(List.of("sync 1.0", "stopped", "stopped"), reports.delivered);
            assertEquals(3, reports.checks);

            AnimationParallelTicker.scheduleAll(0);
            try {
                workers.submit(FrameEffects.borrow(() -> reports.produce(2))).get(5, TimeUnit.SECONDS);
                reports.installation = new Object();
            } finally {
                AnimationParallelTicker.waitAll();
            }
            assertEquals(5, reports.checks);
            assertEquals(List.of("sync 1.0", "stopped", "stopped"), reports.delivered);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void guiInvocationPublishesAfterWorkerJoinAndDropsBothEventsFromReplacedProducer() {
        var workers = Executors.newSingleThreadExecutor();
        try {
            for (var replace : List.of(false, true)) {
                var reports = new Reports();
                var produced = new CountDownLatch(1);
                var inline = new Job(() -> {
                    try {
                        assertTrue(produced.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException interrupted) {
                        throw new AssertionError(interrupted);
                    }
                    assertTrue(reports.delivered.isEmpty());
                    assertEquals(0, reports.checks);
                }, () -> {
                    assertTrue(reports.delivered.isEmpty());
                    if (replace)
                        reports.installation = new Object();
                });
                var worker = new Job(() -> {
                    reports.produce(3);
                    produced.countDown();
                }, () -> assertTrue(reports.delivered.isEmpty()));

                assertNull(GuiFrameTasks.execute(List.of(inline, worker), workers));

                assertEquals(2, reports.checks);
                assertEquals(replace ? List.of() : List.of("sync 3.0", "stopped"), reports.delivered);
            }
        } finally {
            workers.shutdownNow();
        }
    }

    private static final class Reports {
        private final List<String> delivered = new ArrayList<>();
        private final Thread owner = Thread.currentThread();
        private final Object original = new Object();
        private Object installation = original;
        private int checks;
        private final FrameEffects.Producer producer = new FrameEffects.Producer(() -> {
            assertSame(owner, Thread.currentThread());
            checks++;
            return installation == original;
        }, arguments -> delivered.add("sync " + arguments.getFloat(0)), () -> delivered.add("stopped"));

        private void produce(float value) {
            var arguments = new float[] {value};
            producer.sync(EventArguments.sync(arguments));
            arguments[0] = -1;
            producer.animationStopped();
        }
    }

    record Job(Runnable body, Runnable completed) implements GuiFrameTasks.Job {
        public void run() {
            body.run();
        }

        public void complete(Throwable failure) {
            assertNull(failure);
            completed.run();
        }

        public void reject() {
            fail("Unexpected frame rejection");
        }

        public void publish() {}

        public void finish() {}
    }
}
