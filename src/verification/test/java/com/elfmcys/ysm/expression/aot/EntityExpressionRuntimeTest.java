package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.client.animation.FrameEffects;
import com.elfmcys.ysm.client.animation.debug.CustomDebugSource;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.expression.host.*;
import com.elfmcys.ysm.expression.inventory.MolangEventCatalog;
import com.elfmcys.ysm.geckolib3.core.PlayState;
import com.elfmcys.ysm.expression.inventory.ModelProgramInventory;
import com.elfmcys.ysm.expression.inventory.ProgramRole;
import com.elfmcys.ysm.geckolib3.core.event.InstructionKeyFrameExecutor;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.CatmullRomKeyFrame;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.LinearKeyFrame;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.Vector3v;
import com.elfmcys.ysm.geckolib3.core.keyframe.event.EventKeyFrame;
import com.elfmcys.ysm.geckolib3.core.keyframe.point.EndingTransitionPoint;
import com.elfmcys.ysm.geckolib3.core.keyframe.point.KeyFramePoint;
import com.elfmcys.ysm.geckolib3.core.processor.AnimationProcessor;
import com.elfmcys.ysm.geckolib3.core.processor.MinecraftRuntimeInputs;
import dev.semaweave.CompiledModuleInstance;
import dev.semaweave.CompiledModuleResource;
import dev.semaweave.ExecutionFrame;
import dev.semaweave.ProgramArguments;
import dev.semaweave.ProgramId;
import dev.semaweave.ProgramShape;
import dev.semaweave.ResourceLease;
import dev.semaweave.RoamingRole;
import dev.semaweave.RuntimeLinkage;
import dev.semaweave.compilation.ProgramCatalog;
import dev.semaweave.compilation.ProgramRef;
import dev.semaweave.compilation.TestResourceGenerations;
import dev.semaweave.compilation.TransientAccessException;
import dev.semaweave.compilation.TransientAccessRequest;
import dev.semaweave.compilation.TransientDynamicAccess;
import dev.semaweave.compilation.TransientExecutionAccess;
import dev.semaweave.compilation.TransientLayout;
import net.minecraft.world.entity.Entity;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class EntityExpressionRuntimeTest {
    @Test
    void invocationFailureLogsFollowCapturedAnimationDebugState() {
        for (boolean debug : new boolean[] {false, true}) {
            var script = new Script();
            var harness = harness(script);
            try (var runtime = new EntityExpressionRuntime(); var module = harness.module;
                var logs = new com.elfmcys.ysm.testutil.LogCapture(com.elfmcys.ysm.YesSteveModel.LOGGER)) {
                TestExpressionModules.replace(runtime, module, harness.events);
                var event = new com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent<>(null, 0, 0, 0,
                    com.elfmcys.ysm.geckolib3.geo.RenderContext.levelImmutable(),
                    new com.elfmcys.ysm.geckolib3.model.provider.data.EntityModelData(),
                    debug ? new CustomDebugSource(RuntimeTrace.client().context()) : null);
                var production = new MinecraftRuntimeInputs<net.minecraft.world.entity.Entity>() {
                    @Override
                    public com.elfmcys.ysm.client.entity.AnimatableEntity<?> animatable() {
                        return null;
                    }

                    @Override
                    public com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent<?> animationEvent() {
                        return event;
                    }

                    @Override
                    public net.minecraft.util.RandomSource randomSource() {
                        return null;
                    }

                    @Override
                    public com.elfmcys.ysm.expression.host.ControllerExecutionState controllerState() {
                        return null;
                    }

                    @Override
                    public com.elfmcys.ysm.expression.host.AnimationExecutionState animationState() {
                        return null;
                    }

                };
                var inputs = new EntityExpressionRuntime.InvocationInputs(production);
                script.failCoded = true;
                var failure = assertThrows(ExecutionFailure.class,
                    () -> runtime.update(inputs, evaluation -> evaluation.codedController(harness.coded)));
                assertEquals(ExecutionFailure.Reason.INSTANCE_EXECUTION, failure.reason());
                var failures = logs.events().stream()
                    .filter(log -> log.getMessage().getFormattedMessage().startsWith("Molang execution failure:"))
                    .toList();
                assertEquals(1, failures.size());
                assertEquals(debug ? org.apache.logging.log4j.Level.WARN : org.apache.logging.log4j.Level.DEBUG,
                    failures.get(0).getLevel());
                assertEquals("provider failure", failures.get(0).getThrown().getMessage());
                script.failCoded = false;
                script.coded = 2;
                assertEquals(PlayState.CONTINUE,
                    runtime.update(inputs, evaluation -> evaluation.codedController(harness.coded)));
            }
        }
    }

    private static volatile Object allocationPose;

    @Test
    void literalPoseSamplingReportsAllocationSeparatelyFromScalarExecution() {
        var harness = harness(new Script());
        var begin = literalVector(1, 2, 3);
        var end = literalVector(3, 4, 5);
        var linear = new LinearKeyFrame(0, 1, begin, end, end);
        var cubic = new CatmullRomKeyFrame(0, 1, literalVector(-1, 0, 1), begin, end, literalVector(5, 6, 7), end);
        var dest = new Vector3f();
        try (var runtime = new EntityExpressionRuntime(); var module = harness.module) {
            TestExpressionModules.replace(runtime, module, harness.events);
            runtime.observe(inputs(), evaluation -> {
                var threads = (com.sun.management.ThreadMXBean)java.lang.management.ManagementFactory.getThreadMXBean();
                long threadId = Thread.currentThread().getId();
                int iterations = 50000;
                for (var keyframe : List.of(linear, cubic)) {
                    for (boolean createPoint : new boolean[] {false, true}) {
                        var reusablePoint = new KeyFramePoint(0.5f, keyframe);
                        for (int pass = 0; pass < 3; pass++) {
                            long before = threads.getThreadAllocatedBytes(threadId);
                            for (int sample = 0; sample < iterations; sample++) {
                                var point = createPoint ? new KeyFramePoint(0.5f, keyframe) : reusablePoint;
                                var value = point.getLerpPoint(evaluation, dest);
                                if (value.x != 2 || value.y != 3 || value.z != 4)
                                    throw new AssertionError("pose oracle");
                                allocationPose = point;
                            }
                            long bytes = threads.getThreadAllocatedBytes(threadId) - before;
                            if (pass == 2)
                                System.out.println("POSE_ALLOCATION " + keyframe.getClass().getSimpleName()
                                    + " createPoint=" + createPoint + " iterations=" + iterations + " allocatedBytes="
                                    + bytes + " bytesPerSample=" + (bytes / (double)iterations));
                        }
                    }
                }
                return null;
            });
        }
    }

    @Test
    void keyframeScratchPreservesProgramOrderAndAuthoritativeHistory() {
        var harness = harness(new Script());
        var sample = harness.sample;
        var dynamic = new Vector3v(sample, sample, sample);
        var post = literalVector(-0f, 19, 20);
        var keyframe = new CatmullRomKeyFrame(0, 1, dynamic, dynamic, dynamic, dynamic, post);
        var point = new KeyFramePoint(0.25f, keyframe);
        var dest = new Vector3f();
        try (var runtime = new EntityExpressionRuntime(); var module = harness.module) {
            TestExpressionModules.replace(runtime, module, harness.events);
            runtime.update(inputs(), evaluation -> {
                assertSame(dest, point.getLerpPoint(evaluation, dest));
                assertEquals(new Vector3f(4.75f, 5.75f, 6.75f), point.lastLerpResult);
                assertSame(dest, keyframe.getLerpPoint(evaluation, 1, dest));
                assertEquals(Float.floatToRawIntBits(-0f), Float.floatToRawIntBits(dest.x));
                assertEquals(new Vector3f(-0f, 19, 20), dest);
                return null;
            });
            var history = point.lastLerpResult;
            var ending = new EndingTransitionPoint(0, 1, history);
            runtime.observe(inputs(), evaluation -> {
                assertSame(dest, point.getLerpPoint(evaluation, dest));
                assertEquals(new Vector3f(16.75f, 17.75f, 18.75f), dest);
                assertSame(dest, ending.getLerpPoint(evaluation, dest));
                assertEquals(new Vector3f(4.75f, 5.75f, 6.75f), dest);
                dest.set(100);
                assertNull(ending.lastLerpResult);
                return null;
            });
            assertSame(history, point.lastLerpResult);
            assertEquals(new Vector3f(4.75f, 5.75f, 6.75f), history);
        }
    }

    private static Vector3v literalVector(float x, float y, float z) {
        return new Vector3v(new FloatExpression.Literal(x), new FloatExpression.Literal(y),
            new FloatExpression.Literal(z));
    }

    private static final Inputs INPUTS = new Inputs();

    @Test
    void consecutiveEntriesAndRoundsReuseTheEntityContext() {
        var script = new Script();
        var harness = harness(script);
        try (var runtime = new EntityExpressionRuntime(); var module = harness.module) {
            TestExpressionModules.replace(runtime, module, harness.events);
            runtime.update(inputs(), evaluation -> {
                for (int index = 0; index < 128; index++)
                    evaluation.evaluate(harness.sample);
                return null;
            });
            assertEquals(128, script.contexts.size());
            var first = script.contexts.get(0);
            assertTrue(script.contexts.stream().allMatch(value -> value == first));
            assertNull(first.entityView());
            float result = runtime.observe(inputs(), evaluation -> evaluation.evaluate(harness.sample));
            assertEquals(129f, result);
            assertSame(first, script.contexts.get(128));
        }
    }

    @Test
    void observationRoundsHaveNoFixedAllocation() {
        var harness = harness(new Script());
        try (var runtime = new EntityExpressionRuntime(); var module = harness.module) {
            TestExpressionModules.replace(runtime, module, harness.events);
            var invocation = inputs();
            EntityExpressionRuntime.Body<Void> observe = evaluation -> null;
            var threads = (com.sun.management.ThreadMXBean)java.lang.management.ManagementFactory.getThreadMXBean();
            long thread = Thread.currentThread().getId();
            long best = Long.MAX_VALUE;
            int rounds = 100_000;
            for (int pass = 0; pass < 5; pass++) {
                long before = threads.getThreadAllocatedBytes(thread);
                for (int round = 0; round < rounds; round++)
                    runtime.observe(invocation, observe);
                best = Math.min(best, threads.getThreadAllocatedBytes(thread) - before);
            }
            System.out.println("OBSERVE_ROUND rounds=" + rounds + " allocatedBytes=" + best);
            assertEquals(0, best);
        }
    }

    @Test
    void invalidProjectionIsRejectedBeforeBorrowingTheRound() {
        var harness = harness(new Script());
        var inputs = inputs();
        try (var runtime = new EntityExpressionRuntime(); var module = harness.module) {
            TestExpressionModules.replace(runtime, module, harness.events);
            assertThrows(NullPointerException.class, () -> runtime.normalUpdate(inputs, evaluation -> {
                throw new AssertionError("invalid projection reached the body");
            }, null));
            float first = runtime.observe(inputs, evaluation -> evaluation.evaluate(harness.sample));
            assertEquals(1f, first);
            assertThrows(NullPointerException.class, () -> runtime.animationPass(inputs, true, evaluation -> {
                throw new AssertionError("invalid projection reached the body");
            }, null));
            float second = runtime.update(inputs, evaluation -> evaluation.evaluate(harness.sample));
            assertEquals(2f, second);
            float observation =
                runtime.animationPass(inputs, false, evaluation -> evaluation.evaluate(harness.sample), null);
            assertEquals(3f, observation);
        }
    }

    @Test
    void failedHookKeepsImmediateActionsAndPreventsProjection() {
        var script = new Script();
        script.stageCodedEffect = true;
        var harness = harness(script);

        var hookFailure = new IllegalStateException("end hook failure");
        try (var runtime = new EntityExpressionRuntime(); var module = harness.module) {
            TestExpressionModules.replace(runtime, module, harness.events);
            assertSame(hookFailure,
                assertThrows(IllegalStateException.class, () -> runtime.animationPass(inputs(), true, evaluation -> {
                    evaluation.evaluate(harness.coded);
                    evaluation.evaluate(harness.sample);

                    throw hookFailure;
                }, delta -> {
                    throw new AssertionError("failed pass projection");
                })));
            assertEquals(1, script.actions);

            runtime.animationPass(inputs(), true, evaluation -> {
                evaluation.evaluate(harness.coded);
                evaluation.evaluate(harness.sample);

                return null;
            }, delta -> {
            });
            assertEquals(2, script.actions);

        }
    }

    @Test
    void failedRoundPreservesPrimaryFailureAndReleasesTheOwner() {
        var harness = harness(new Script());
        var primary = new IllegalStateException("body failure");

        try (var runtime = new EntityExpressionRuntime(); var module = harness.module) {
            TestExpressionModules.replace(runtime, module, harness.events);
            assertSame(primary, assertThrows(IllegalStateException.class, () -> runtime.update(inputs(), evaluation -> {
                throw primary;
            })));

            float next = runtime.update(inputs(), evaluation -> evaluation.evaluate(harness.sample));
            assertEquals(1f, next);

        }
    }

    @Test
    void localSyncDrainsInFifoAfterReleasingTheSourceRoundAndKeepsItsProjection() {
        var script = new Script();
        var harness = harness(script, List.of("test"));
        try (var runtime = new EntityExpressionRuntime(); var module = harness.module) {
            TestExpressionModules.replace(runtime, module, harness.events, RoamingRole.PRODUCER);
            var roaming = runtime.roamingState().orElseThrow();
            var projected = new ArrayList<Float>();
            var processor = new AnimationProcessor<Entity>(null) {
                @Override
                public void dispatchSync(EventArguments arguments, TraceContext trace) {
                    runtime.action(inputs(), evaluation -> {
                        assertTrue(evaluation.failure().isEmpty());
                        evaluation.dispatchSync(arguments, trace);
                        if (arguments.getFloat(0) == 3F)
                            runtime.enqueueLocalSync(EventArguments.sync(9, 10), this, trace, null);
                        return null;
                    });
                }
            };
            runtime.normalUpdate(inputs(), evaluation -> {
                roaming.write((short)0, 7);
                var trace = RuntimeTrace.client().context();
                runtime.enqueueLocalSync(EventArguments.sync(3, 4), processor, trace, null);
                runtime.enqueueLocalSync(EventArguments.sync(5, 6), processor, trace, null);
                assertTrue(script.events.isEmpty());
                return null;
            }, delta -> projected.add(delta.values()[0]));
            assertEquals(List.of("init", "sync:3.0,4.0", "sync:5.0,6.0", "sync:9.0,10.0"), script.events);
            assertFalse(runtime.hasRoamingDelta());
            assertEquals(7f, roaming.read((short)0));
            assertTrue(projected.isEmpty());
            runtime.adoptProjections(false);
            runtime.adoptProjections(true);
            assertEquals(List.of(7f), projected);
        }
    }

    @Test
    void derivedSyncsShareAdmissionAndReportOnlyAfterLocalDelivery() {
        var script = new Script();
        var harness = harness(script);
        try (var runtime = new EntityExpressionRuntime(); var module = harness.module) {
            TestExpressionModules.replace(runtime, module, harness.events);
            int limit = PlayerEventBuffer.MAX_LOCAL_SYNCS;
            var delivered = new ArrayList<Float>();
            var reported = new ArrayList<Float>();
            var producer = new FrameEffects.Producer(() -> true, args -> {
                assertTrue(delivered.size() > reported.size());
                reported.add(args.getFloat(0));
            }, () -> {
            });
            var processor = new AnimationProcessor<Entity>(null) {
                @Override
                public void dispatchSync(EventArguments args, TraceContext trace) {
                    runtime.action(inputs(), evaluation -> {
                        evaluation.dispatchSync(args, trace);
                        float value = args.getFloat(0);
                        delivered.add(value);
                        // Keep the queue at length one. Bound the test even if admission regresses.
                        if (value <= limit)
                            runtime.enqueueLocalSync(EventArguments.sync(value + 1, 0), this, trace, producer);
                        return null;
                    });
                }
            };
            for (int round = 1; round <= 2; round++) {
                runtime.action(inputs(), evaluation -> {
                    runtime.enqueueLocalSync(EventArguments.sync(1, 0), processor, RuntimeTrace.client().context(),
                        producer);
                    return null;
                });
                assertEquals(round * limit, delivered.size());
                assertEquals(delivered, reported);
                assertEquals(1 + round * limit, script.events.size());
            }
        }
    }

    @Test
    void firstObservationCannotConsumeInitializationAndReplacementResetsIt() {
        var script = new Script();
        var harness = harness(script);
        try (var runtime = new EntityExpressionRuntime(); var module = harness.module) {
            for (int installation = 0; installation < 2; installation++) {
                TestExpressionModules.replace(runtime, module, harness.events);
                runtime.observe(inputs(), evaluation -> {
                    evaluation.dispatchPlayerUpdate(false);
                    return null;
                });
                assertTrue(script.events.isEmpty());
                runtime.update(inputs(), evaluation -> {
                    evaluation.dispatchPlayerUpdate(true);
                    evaluation.dispatchPlayerInit();
                    return null;
                });
                runtime.observe(inputs(), evaluation -> {
                    evaluation.dispatchPlayerUpdate(false);
                    return null;
                });
                assertEquals(List.of("init", "update:true", "update:false"), script.events);
                script.events.clear();
            }
        }
    }

    @Test
    void dispatchesClosedEventsInOrderAndSharesOnlyPerEntityInstanceState() {
        var script = new Script();
        var harness = harness(script);
        var first = new EntityExpressionRuntime();
        var second = new EntityExpressionRuntime();
        TestExpressionModules.replace(first, harness.module, harness.events);
        TestExpressionModules.replace(second, harness.module, harness.events);

        var firstValues = first.update(inputs(), evaluation -> {
            evaluation.dispatchPlayerInit();
            evaluation.dispatchPlayerUpdate(true);
            evaluation.dispatchSync(EventArguments.sync(1, 2));
            return List.of(evaluation.evaluate(harness.sample), evaluation.evaluate(harness.sample));
        });
        var secondValue = second.update(inputs(), evaluation -> evaluation.evaluate(harness.sample));

        assertEquals(List.of(2.0f, 3.0f), firstValues);
        assertEquals(1.0f, secondValue);
        assertEquals(List.of("init", "update:true", "sync:1.0,2.0"), script.events);

        first.close();
        second.close();
        harness.module.close();
        assertEquals(0, harness.resource.holds.get());
    }

    @Test
    void truncatesCodedControllerResultsAndKeepsEarlierActions() {
        var script = new Script();
        var harness = harness(script);
        var runtime = new EntityExpressionRuntime();
        TestExpressionModules.replace(runtime, harness.module, harness.events);

        var expected = Map.of(2F, PlayState.CONTINUE, 2.9F, PlayState.CONTINUE, 3F, PlayState.STOP, 3.9F,
            PlayState.STOP, 4F, PlayState.PAUSE, 4.9F, PlayState.PAUSE, Math.nextDown(3F), PlayState.CONTINUE,
            Math.nextDown(4F), PlayState.STOP, Math.nextDown(5F), PlayState.PAUSE);
        for (var result : expected.entrySet()) {
            script.coded = result.getKey();
            var coded = runtime.update(inputs(), evaluation -> evaluation.codedController(harness.coded));
            assertEquals(result.getValue(), coded, "result " + result.getKey());
        }
        var unrecognized = new float[] {Math.nextDown(2F), Math.nextUp(5F), 5.9F, 6F, 0F, -2.9F, Float.NaN,
            Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY};
        for (var value : unrecognized) {
            script.coded = value;
            assertNull(runtime.update(inputs(), evaluation -> evaluation.codedController(harness.coded)),
                "result " + value);
        }
        assertNull(runtime.update(inputs(), evaluation -> evaluation.codedController(null)));

        script.stageCodedEffect = true;
        script.coded = 5;
        assertNull(runtime.update(inputs(), evaluation -> evaluation.codedController(harness.coded)));
        assertEquals(1, script.actions);
        script.failCoded = true;
        assertThrows(ExecutionFailure.class,
            () -> runtime.update(inputs(), evaluation -> evaluation.codedController(harness.coded)));
        script.failCoded = false;
        script.stageCodedEffect = false;
        script.coded = 2;
        assertEquals(PlayState.CONTINUE,
            runtime.update(inputs(), evaluation -> evaluation.codedController(harness.coded)));

        assertEquals(2, script.actions);
        assertEquals(expected.size() + unrecognized.length + 3, script.codedCalls);
        runtime.close();
        harness.module.close();
    }

    @Test
    void codedControllerHasNoRuntimeCancellationInput() {
        var script = new Script();
        var harness = harness(script);
        var runtime = new EntityExpressionRuntime();
        TestExpressionModules.replace(runtime, harness.module, harness.events);

        script.coded = 2;

        assertEquals(PlayState.CONTINUE,
            runtime.update(inputs(), evaluation -> evaluation.codedController(harness.coded)));

        assertEquals(PlayState.CONTINUE,
            runtime.update(inputs(), evaluation -> evaluation.codedController(harness.coded)));

        assertEquals(2, script.codedCalls);

        runtime.close();
        harness.module.close();
    }

    @Test
    void depthFailureDoesNotHideALaterOrdinaryFailureOrDeliverQueuedSync() {
        var script = new Script();
        script.stageCodedEffect = true;
        var harness = harness(script);
        try (var runtime = new EntityExpressionRuntime(); var module = harness.module) {
            TestExpressionModules.replace(runtime, module, harness.events);
            var original = new IllegalStateException("provider failure");
            var nested = new IllegalArgumentException("cyclic cause", original);
            original.initCause(nested);
            var processor = new AnimationProcessor<Entity>(null) {
                @Override
                public void dispatchSync(EventArguments arguments, TraceContext trace) {
                    org.junit.jupiter.api.Assertions.fail("a failed source round must discard its queued sync");
                }
            };
            var failure = assertThrows(ExecutionFailure.class, () -> runtime.update(inputs(), evaluation -> {
                script.functionDepth = module.executionLimits().maxUserFunctionDepth() + 1;
                evaluation.execute(harness.instruction);
                assertTrue(evaluation.failure().isEmpty());
                script.functionDepth = 0;
                runtime.enqueueLocalSync(EventArguments.sync(3, 4), processor, RuntimeTrace.client().context(), null);
                script.codedFailure = original;
                evaluation.codedController(harness.coded);
                org.junit.jupiter.api.Assertions.fail("ordinary failure must stop the round");
                return null;
            }));
            assertEquals(ExecutionFailure.Reason.INSTANCE_EXECUTION, failure.reason());
            assertSame(original, failure.getCause());
            assertEquals("main/function/coded/main_ctrl_main:0", failure.provenance().programLocation());
            assertEquals(1, script.actions);
            assertTrue(script.events.isEmpty());
            script.codedFailure = null;
            script.coded = 2;
            assertEquals(PlayState.CONTINUE,
                runtime.update(inputs(), evaluation -> evaluation.codedController(harness.coded)));
        }
    }

    @Test
    void codedDepthFailureAbortsTheRoundThenRecoversOnTheNextInvocation() {
        var script = new Script();
        var harness = harness(script);
        var runtime = new EntityExpressionRuntime();
        TestExpressionModules.replace(runtime, harness.module, harness.events);

        script.coded = 2;
        script.functionDepth = harness.module.executionLimits().maxUserFunctionDepth() + 1;

        var failure = assertThrows(ExecutionFailure.class,
            () -> runtime.update(inputs(), evaluation -> evaluation.codedController(harness.coded)));
        assertEquals(ExecutionFailure.Reason.INSTANCE_EXECUTION, failure.reason());
        assertTrue(failure.getCause() instanceof MolangContext.UserFunctionDepthExceeded);
        assertEquals("main/function/coded/main_ctrl_main:0", failure.provenance().programLocation());

        script.functionDepth = 0;
        assertEquals(PlayState.CONTINUE,
            runtime.update(inputs(), evaluation -> evaluation.codedController(harness.coded)));

        assertEquals(2, script.codedCalls);

        runtime.close();
        harness.module.close();
    }

    @Test
    void depthFailuresReturnEachShapeFallbackAndKeepTheNextEntry() {
        var script = new Script();
        var harness = harness(script);
        try (var runtime = new EntityExpressionRuntime(); var module = harness.module) {
            TestExpressionModules.replace(runtime, module, harness.events);
            var predicate = new BooleanProgram(location(ProgramRole.CONTROLLER_TRANSITION, "controller/predicate", ""),
                ref(9, ProgramShape.BOOLEAN), harness.sample.generation());
            float result = runtime.update(inputs(), evaluation -> {
                script.functionDepth = module.executionLimits().maxUserFunctionDepth() + 1;
                assertEquals(0f, evaluation.evaluate(harness.coded));
                assertFalse(evaluation.evaluate(predicate));
                evaluation.execute(harness.instruction);
                assertTrue(evaluation.failure().isEmpty());
                script.functionDepth = 0;
                evaluation.execute(harness.instruction);
                return evaluation.evaluate(harness.sample);
            });
            assertEquals(1f, result);
            assertEquals(1, script.instructions);
            assertEquals(1, script.actions);
        }
    }

    @Test
    void replacementRequiresMainThreadHandoff() throws Exception {
        var oldScript = new Script();
        var oldHarness = harness(oldScript);
        var newHarness = harness(new Script());
        var runtime = new EntityExpressionRuntime();
        TestExpressionModules.replace(runtime, oldHarness.module, oldHarness.events);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        oldScript.entered = entered;
        oldScript.release = release;

        var executor = Executors.newFixedThreadPool(2);
        try {
            var invocation =
                executor.submit(() -> runtime.update(inputs(), evaluation -> evaluation.evaluate(oldHarness.sample)));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var replacement =
                executor.submit(() -> TestExpressionModules.replace(runtime, newHarness.module, newHarness.events));
            var rejected =
                assertThrows(java.util.concurrent.ExecutionException.class, () -> replacement.get(5, TimeUnit.SECONDS));
            assertTrue(rejected.getCause() instanceof IllegalStateException);
            release.countDown();
            assertEquals(1.0f, invocation.get(5, TimeUnit.SECONDS));
            TestExpressionModules.replace(runtime, newHarness.module, newHarness.events);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }

        runtime.close();
        oldHarness.module.close();
        newHarness.module.close();
    }

    @Test
    void mutedInstructionFramesAdvanceWithoutDispatchingActions() {
        var script = new Script();
        var harness = harness(script);
        var program = new VoidProgram[] {harness.instruction};
        var frames =
            new InstructionKeyFrameExecutor(List.of(new EventKeyFrame<>(0, program), new EventKeyFrame<>(20, program)));

        try (var runtime = new EntityExpressionRuntime(); var module = harness.module) {
            TestExpressionModules.replace(runtime, module, harness.events);
            runtime.update(inputs(), evaluation -> {
                frames.executeTo(evaluation, 0, false);
                assertEquals(1, script.instructions);
                frames.executeTo(evaluation, 0, true);
                assertEquals(1, script.instructions);

                frames.executeRemaining(evaluation, false);
                assertTrue(frames.reachEnd());
                assertEquals(2, script.instructions);
                assertEquals(0, script.actions);

                frames.reset();
                frames.executeTo(evaluation, 0, true);
                return null;
            });
            runtime.animationPass(inputs(), false, evaluation -> {
                frames.reset();
                frames.executeTo(evaluation, 0, true);
                return null;
            }, null);
            assertEquals(4, script.instructions);
            assertEquals(1, script.actions);
        }
    }

    @Test
    void memoryFailureAbortsTheWholeRoundWithoutDisablingTheProgram() {
        var memory = new OutOfMemoryError("injected");
        for (Throwable failure : new Throwable[] {memory}) {
            var script = new Script();
            var harness = harness(script);

            try (var runtime = new EntityExpressionRuntime(); var module = harness.module) {
                TestExpressionModules.replace(runtime, module, harness.events);
                script.codedFailure = failure;
                script.stageCodedEffect = true;
                assertSame(memory, assertThrows(OutOfMemoryError.class, () -> runtime.update(inputs(), evaluation -> {
                    evaluation.setAnimationContext(new com.elfmcys.ysm.expression.host.AnimationExecutionState());
                    evaluation.codedController(harness.coded);
                    org.junit.jupiter.api.Assertions.fail("The failed round must not continue with a default value");
                    return null;
                })));
                var context = script.contexts.get(0);
                assertNull(context.entityView());
                assertNull(context.roamingState());
                assertEquals(1, script.actions);

                script.codedFailure = null;
                script.coded = 2;
                assertEquals(PlayState.CONTINUE,
                    runtime.update(inputs(), evaluation -> evaluation.codedController(harness.coded)));
                assertSame(context, script.contexts.get(1));

            }
        }
    }

    private static Harness harness(Script script) {
        return harness(script, List.of());
    }

    private static Harness harness(Script script, List<String> roamingFields) {
        var host = ExpressionHost.create(HostAvailability.none());
        var resource = new ScriptedResource(script, roamingFields);
        var init = location(ProgramRole.EVENT_PLAYER_INIT, "function/init", "player_init:0");
        var update = location(ProgramRole.EVENT_PLAYER_UPDATE, "function/update", "player_update:0");
        var sync = location(ProgramRole.EVENT_SYNC, "function/sync", "sync:0");
        var coded = location(ProgramRole.EVENT_CODED_CONTROLLER, "function/coded", "main_ctrl_main:0");
        var sample = location(ProgramRole.ANIMATION_SAMPLE, "animation/sample", "");
        var stage = location(ProgramRole.ANIMATION_INSTRUCTION, "animation/instruction", "0");
        var initRef = ref(0, ProgramShape.VOID);
        var updateRef = ref(1, ProgramShape.VOID);
        var syncRef = ref(2, ProgramShape.VOID);
        var codedRef = ref(5, ProgramShape.F32);
        var sampleRef = ref(6, ProgramShape.F32);
        var stageRef = ref(7, ProgramShape.VOID);
        var programs = Map.of(init, initRef, update, updateRef, sync, syncRef, coded, codedRef, sample, sampleRef,
            stage, stageRef);
        programs.forEach((location, ref) -> resource.bindings.put(location.key(), ref));
        var module = new RenderTargetExpressionModule(TestExpressionModules.IDENTITY, resource, host,
            TestExpressionModules.emptyReport(), ExpressionArtifactStore.Source.COLD, MolangEventCatalog.production(),
            HostLinkage.production(host), TestExpressionModules.IDENTITY.expressionBinding(),
            com.elfmcys.ysm.format.schema.baked.asset.BakedAnimationSet.empty(), "test/model");
        var generation = resource.generation();
        var events =
            Map.<String, List<EventProgram>>of("player_init", List.of(new VoidProgram(init, initRef, generation)),
                "player_update", List.of(new VoidProgram(update, updateRef, generation)), "sync",
                List.of(new VoidProgram(sync, syncRef, generation)));
        return new Harness(module, resource, events, new FloatExpression.Program(coded, codedRef, generation),
            new FloatExpression.Program(sample, sampleRef, generation), new VoidProgram(stage, stageRef, generation));
    }

    private static ModelProgramInventory.SemanticLocation location(ProgramRole role, String location,
        String discriminator) {
        return new ModelProgramInventory.SemanticLocation("test", location, role, discriminator);
    }

    private static ProgramRef ref(int id, ProgramShape shape) {
        return TestExpressionModules.reference(id, shape);
    }

    private static EntityExpressionRuntime.InvocationInputs inputs() {
        return new EntityExpressionRuntime.InvocationInputs(INPUTS);
    }

    private record Harness(RenderTargetExpressionModule module, ScriptedResource resource,
        Map<String, List<EventProgram>> events, FloatExpression.Program coded, FloatExpression.Program sample,
        VoidProgram instruction) {
    }

    private static final class Script {
        private final List<String> events = new ArrayList<>();
        private final List<MolangContext> contexts = new ArrayList<>();
        private volatile float coded;
        private volatile boolean failCoded;
        private volatile Throwable codedFailure;
        private volatile boolean stageCodedEffect;
        private int functionDepth;
        private int actions;
        private int codedCalls;
        private volatile CountDownLatch entered;
        private volatile CountDownLatch release;
        private int instructions;
    }

    private static dev.semaweave.SubjectBinding testBinding() {
        return new dev.semaweave.SubjectBinding() {};
    }

    private static final class ScriptedResource implements CompiledModuleResource<MolangContext> {
        private final Script script;
        private final List<String> roamingFields;
        private final dev.semaweave.compilation.ResourceGenerationToken generation = TestResourceGenerations.create();
        private final AtomicInteger holds = new AtomicInteger(1);

        private ScriptedResource(Script script, List<String> roamingFields) {
            this.script = script;
            this.roamingFields = roamingFields;
        }

        @Override
        public dev.semaweave.compilation.CompiledArtifactIdentity identity() {
            return TestExpressionModules.IDENTITY.expected().identity();
        }

        @Override
        public dev.semaweave.SubjectBinding bindSubject(Object subject) {
            return testBinding();
        }

        @Override
        public ProgramRef bindProgram(ProgramId source, ProgramShape shape) {
            return TestExpressionModules.reference(source.value(), shape);
        }

        private final Map<dev.semaweave.ProgramKey, ProgramRef> bindings = new java.util.HashMap<>();

        @Override
        public ProgramRef bindProgram(dev.semaweave.ProgramKey key, ProgramShape shape) {
            var ref = bindings.get(key);
            if (ref == null || ref.shape() != shape)
                throw new IllegalArgumentException("Unknown test program");
            return ref;
        }

        @Override
        public ProgramCatalog programs() {
            return null;
        }

        @Override
        public dev.semaweave.compilation.ResourceGenerationToken generation() {
            return generation;
        }

        @Override
        public TransientLayout<MolangContext> createTransientLayout(TransientAccessRequest request)
            throws TransientAccessException {
            throw new UnsupportedOperationException();
        }

        @Override
        public ResourceLease<MolangContext> retain() {
            holds.incrementAndGet();
            return new Lease(holds, generation);
        }

        @Override
        public List<String> roamingFieldNames() {
            return roamingFields;
        }

        @Override
        public dev.semaweave.CompiledRoamingState newRoamingState(dev.semaweave.RoamingRole role) {
            return com.elfmcys.ysm.expression.TestRoamingStates.create(generation, role, roamingFields);
        }

        @Override
        public CompiledModuleInstance<MolangContext> newInstance(RuntimeLinkage<MolangContext> linkage) {
            return new ScriptedInstance(script, retain());
        }

        @Override
        public CompiledModuleInstance<MolangContext> newInstance(RuntimeLinkage<MolangContext> linkage,
            dev.semaweave.CompiledRoamingState roamingState) {
            return new ScriptedInstance(script, retain());
        }

        @Override
        public void close() {
            holds.decrementAndGet();
        }
    }

    private static final class Lease implements ResourceLease<MolangContext> {
        private final AtomicInteger holds;
        private boolean closed;
        private final dev.semaweave.compilation.ResourceGenerationToken generation;

        private Lease(AtomicInteger holds, dev.semaweave.compilation.ResourceGenerationToken generation) {
            this.holds = holds;
            this.generation = generation;
        }

        @Override
        public ResourceLease<MolangContext> retain() {
            holds.incrementAndGet();
            return new Lease(holds, generation);
        }

        @Override
        public dev.semaweave.SubjectBinding bindSubject(Object subject) {
            return testBinding();
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                holds.decrementAndGet();
            }
        }
    }

    private static final class ScriptedInstance implements CompiledModuleInstance<MolangContext> {
        @Override
        public ProgramRef bindProgram(ProgramId source, ProgramShape shape) {
            return TestExpressionModules.reference(source.value(), shape);
        }

        private final Script script;
        private final ResourceLease<MolangContext> lease;
        private int ordinaryState;

        private ScriptedInstance(Script script, ResourceLease<MolangContext> lease) {
            this.script = script;
            this.lease = lease;
        }

        @Override
        public dev.semaweave.compilation.CompiledArtifactIdentity identity() {
            return TestExpressionModules.IDENTITY.expected().identity();
        }

        @Override
        public TransientExecutionAccess<MolangContext> openTransientAccess(TransientLayout<MolangContext> layout,
            TransientDynamicAccess dynamicAccess) {
            throw new UnsupportedOperationException();
        }

        @Override
        public dev.semaweave.SubjectBinding bindSubject(Object subject) {
            return lease.bindSubject(subject);
        }

        @Override
        public Object executeValue(ProgramRef id, MolangContext context, dev.semaweave.SubjectBinding binding,
            ExecutionFrame frame, ProgramArguments arguments) {
            throw new AssertionError("This model has no value entry");
        }

        @Override
        public float executeFloat(ProgramRef id, MolangContext context, dev.semaweave.SubjectBinding binding,
            ExecutionFrame frame, ProgramArguments arguments) throws Throwable {
            assertSame(context, frame);
            script.contexts.add(context);
            frame.beginTopLevel(id.sourceId() == 5);
            try {
                if (id.sourceId() == 5) {
                    script.codedCalls++;
                    enterFunctions(frame);
                    if (script.stageCodedEffect)
                        script.actions++;
                    if (script.failCoded)
                        throw new IllegalStateException("provider failure");
                    if (script.codedFailure != null)
                        throw script.codedFailure;
                    return script.coded;
                }
                if (script.entered != null) {
                    script.entered.countDown();
                    script.release.await(5, TimeUnit.SECONDS);
                }
                return ++ordinaryState;
            } finally {
                frame.endTopLevel();
            }
        }

        @Override
        public boolean executeBoolean(ProgramRef id, MolangContext context, dev.semaweave.SubjectBinding binding,
            ExecutionFrame frame, ProgramArguments arguments) {
            frame.beginTopLevel(false);
            try {
                enterFunctions(frame);
                return false;
            } finally {
                frame.endTopLevel();
            }
        }

        @Override
        public void executeVoid(ProgramRef id, MolangContext context, dev.semaweave.SubjectBinding binding,
            ExecutionFrame frame, ProgramArguments arguments) {
            frame.beginTopLevel(true);
            try {
                enterFunctions(frame);
                switch (id.sourceId()) {
                    case 0 -> script.events.add("init");
                    case 1 -> {
                        ordinaryState++;
                        script.events.add("update:" + arguments.booleanValue(0));
                    }
                    case 2 -> {
                        var values = (EventArguments)arguments.referenceValue(0);
                        script.events.add("sync:" + values.getFloat(0) + "," + values.getFloat(1));
                    }
                    case 7 -> {
                        script.instructions++;
                        if (context.actionAllowed())
                            script.actions++;
                    }
                    default -> throw new AssertionError(id);
                }
            } finally {
                frame.endTopLevel();
            }
        }

        private void enterFunctions(ExecutionFrame frame) {
            for (int index = 0; index < script.functionDepth; index++)
                frame.enterUserFunction();
        }

        @Override
        public void close() {
            lease.close();
        }
    }

    private static final class Inputs implements InvocationInputs<net.minecraft.world.entity.Entity> {

    }
}
