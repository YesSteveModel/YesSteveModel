package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.physics.debug.PhysicsDebugHudTest;
import com.elfmcys.ysm.client.physics.debug.PhysicsObservation.*;
import com.elfmcys.ysm.client.physics.recording.PhysicsRecordingTest;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.host.EventArguments;
import com.elfmcys.ysm.expression.host.InvocationInputs;
import com.elfmcys.ysm.expression.host.TestComponentHolders;
import com.elfmcys.ysm.geckolib3.geo.PhysicsRenderRoot;
import com.elfmcys.ysm.geckolib3.geo.RiderPose;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.render.PhysicsInstallationFixture;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.Action;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.InvalidInputReason;
import com.elfmcys.ysm.testutil.DerivedStorageTestScope;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import dev.semaweave.RoamingRole;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static com.elfmcys.ysm.client.entity.PlayerPoseSource.*;
import static com.elfmcys.ysm.model.resource.client.render.PhysicsAngleIntegrationTest.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
@ExtendWith({NativeLibraryExtension.class, DerivedStorageTestScope.class})
class PlayerPhysicsInstallationTest {
    private static final ResourceLocation LEVEL = new ResourceLocation("ysm", "physics");
    private static final Object EPOCH = new Object();
    private static final double LARGE = 29_999_900;
    private static final double EPS = 1e-6;
    private static final EntityExpressionRuntime.InvocationInputs INPUTS =
        new EntityExpressionRuntime.InvocationInputs(new InvocationInputs<Entity>() {});

    private static final class Player implements Receiver, AutoCloseable {
        final EntityExpressionRuntime runtime = new EntityExpressionRuntime();
        final UUID id = UUID.randomUUID();
        final Thread main = Thread.currentThread();
        final Header header;
        final PlayerPoses poses;
        final PlayerPhysicsSession world;
        final float[] attributes;
        final List<Update> results = new ArrayList<>();
        final List<End> endings = new ArrayList<>();
        final Object selection = new Object();
        PlayerPhysicsSession.Discontinuity event;
        Object epoch = EPOCH;
        boolean interpolating;
        double x = LARGE;
        boolean cancelled;
        boolean skipPlayback;

        Player(ModelRenderTarget target) {
            poses = new PlayerPoses(target.physics());
            world = poses.world.physics;
            world.startDebug(selection);
            header = Header.read(target);
            poses.capture = new PhysicsCapture(id, 1, header);
            attributes =
                new AnimatedGeoModel(target.playerResources().defaultVariant().mainModel()).getBoneAttributes();
            runtime.replace(target.animationStore(), TestComponentHolders.linkageScope(), RoamingRole.PRODUCER);
            write("mass", 0.25f);
            write("drive", 2);
            write("lower", -25);
            runtime.action(INPUTS, evaluation -> {
                evaluation.dispatchPlayerInit();
                return null;
            });
            assertEquals(1, read("phase"));
        }

        float read(String name) {
            var state = runtime.roamingState().orElseThrow();
            return state.read((short)state.fieldNames().indexOf(name));
        }

        void write(String name, float value) {
            var state = runtime.roamingState().orElseThrow();
            state.write((short)state.fieldNames().indexOf(name), value);
        }

        int attempt(PlayerPoseSource source, long frame, double ticks, boolean pending) {
            var root = epoch == null ? null : new PhysicsRenderRoot(x, 1, 1, 0, 0, 0, 0, 0, 0, 1, RiderPose.NONE);
            var input = new PlayerPhysicsSession.Frame(frame, LEVEL, ticks, event, interpolating, root, 0, 0, false,
                source == WORLD ? selection : null, PhysicsLodScheduler.LodMode.FULL, epoch);
            var request = new PlayerPoses.Request(source, frame, 0, input);
            var step = poses.begin(request, pending, frame == 1);
            write("trace", 0);
            if (step.evaluate) {
                runtime.animationPassProjected(INPUTS, step.tick, evaluation -> {
                    evaluation.dispatchPlayerUpdate(step.tick);
                    if (step.tick && !skipPlayback)
                        step.capturePlayback(evaluation);
                    step.sample(evaluation);
                    return null;
                }, (delta, last) -> true);
                if (step.tick)
                    runtime.action(INPUTS, evaluation -> {
                        evaluation.dispatchSync(EventArguments.sync());
                        return null;
                    });
            }
            if (!cancelled)
                step.complete(request, attributes, 1);
            return (int)read("trace");
        }

        void handoff() {
            var capture = poses.capture;
            if (capture != null && !capture.handoff(world.sampleIdentity(LEVEL, event, epoch), this))
                poses.capture = null;
        }

        int round(PlayerPoseSource source, long frame, double ticks, boolean pending) {
            int trace = attempt(source, frame, ticks, pending);
            handoff();
            handoff();
            return trace;
        }

        Sample sample(int index) {
            return assertInstanceOf(Sample.class, results.get(index).result());
        }

        Failure failure(int index, Reason reason) {
            var failure = assertInstanceOf(Failure.class, results.get(index).result());
            assertEquals(reason, failure.reason());
            return failure;
        }

        @Override
        public boolean accept(Update update) {
            assertSame(main, Thread.currentThread());
            assertEquals(id, update.id());
            assertTrue(endings.isEmpty());
            results.add(update);
            return true;
        }

        @Override
        public void ended(UUID id, End reason) {
            assertSame(main, Thread.currentThread());
            assertEquals(this.id, id);
            endings.add(reason);
        }

        @Override
        public void close() {
            poses.close();
            runtime.close();
        }
    }

    @Test
    void disabledObservationsAndLandingLeaveFirstRealTickAvailable(@TempDir Path root) throws Exception {
        PhysicsInstallationFixture.run(root, (target, blue) -> {
            EntityModelBindingTest.checkPendingPhysicsCandidate(target);
            try (var player = new Player(target)) {
                assertTrue(target.isStateCompatible(blue));
                assertEquals(player.header, Header.read(blue));
                assertEquals(List.of(1), player.header.slots());
                assertEquals(1, player.header.bones().get(2).parent());
                assertEquals(-1, player.header.bodies().get(1).referenceBone());
                assertTrue(player.world.canSample());
                assertNull(player.world.debugSnapshot());
                int before = worldAttempts();
                player.epoch = null;
                assertEquals(0, player.round(WORLD, 1, 100, true));
                player.epoch = EPOCH;
                assertEquals(0, player.round(INVENTORY, 2, 101, false));
                player.event = new PlayerPhysicsSession.Discontinuity(null);
                player.interpolating = true;
                assertEquals(0, player.round(WORLD, 2, 101, true));
                player.interpolating = false;
                assertEquals(0, player.round(WORLD, 2, 101, false));
                assertEquals(before, worldAttempts());
                assertTrue(player.results.isEmpty());
                assertEquals(123456, player.round(WORLD, 2, 101, true));
                assertEquals(before + 1, worldAttempts());
                assertEquals(3, player.read("phase"));
                var reset = player.sample(0);
                assertEquals(Action.RESET, reset.action());
                assertEquals(0, reset.dtSeconds());
                assertEquals(List.of(), reset.animations());
                assertNull(reset.displacement());
                assertSame(player.world.debugSnapshot(), reset.snapshot());
                assertEquals(.04, reset.snapshot().body(1).radiusOrX(), EPS);
                assertEquals(2, reset.snapshot().body(1).gravityScale());
                PhysicsDebugHudTest.checkResolved(target.physics().binding().debugDefinition(), reset.snapshot());
                player.write("offset", .2f);
                assertEquals(56, player.round(SHADOW, 3, 101, false));
                player.poses.clearOutputs();
                player.epoch = null;
                assertEquals(0, player.round(WORLD, 3, 102, true));
                player.epoch = new Object();
                assertEquals(56, player.round(WORLD, 4, 103, true));
                assertEquals(Action.RESET, player.sample(1).action());
                assertEquals(.04, player.sample(1).snapshot().body(1).radiusOrX(), EPS);
                assertEquals(2, player.results.size());
            }
        });
    }

    @Test
    void cancellationRetriesButAnAlreadyInvalidIntervalSealsEvenLateSlots(@TempDir Path root) throws Exception {
        PhysicsInstallationFixture.run(root, (target, blue) -> {
            try (var retry = new Player(target); var failed = new Player(blue)) {
                int before = worldAttempts();
                retry.cancelled = true;
                failed.cancelled = true;
                assertEquals(123456, retry.round(INVENTORY, 1, 100, true));
                failed.write("lower", 20);
                assertEquals(12, failed.round(SHADOW, 1, 100, true));
                assertEquals(before, worldAttempts());
                assertTrue(failed.failure(0, Reason.INITIAL_VALUES).terminal());
                PhysicsRecordingTest.verify(root, failed.header, failed.results, "INITIAL_VALUES");
                assertNull(failed.poses.capture);
                failed.cancelled = false;
                failed.write("lower", -25);
                for (var source : PlayerPoseSource.values()) {
                    assertEquals(0, failed.round(source, 2, 101, true));
                    assertFalse(failed.poses.slot(source).physics.canSample());
                }
                assertEquals(1, failed.results.size());
                retry.write("offset", .02f);
                retry.cancelled = false;
                assertEquals(123456, retry.round(WORLD, 2, 101, true));
                assertEquals(.06, retry.sample(0).snapshot().body(1).radiusOrX(), EPS);
            }
        });
    }

    @Test
    void dynamicRejectionKeepsLegalValuesUnlessResolutionItselfFails(@TempDir Path root) throws Exception {
        PhysicsInstallationFixture.run(root, (target, blue) -> {
            int before = worldAttempts();
            for (int drive : new int[] {0, 2}) {
                try (var failed = new Player(target)) {
                    failed.write("mass", Float.MIN_VALUE);
                    failed.write("drive", drive);
                    assertEquals(drive == 0 ? 12345 : 123456, failed.round(WORLD, 1, 100, true));
                    failed.failure(0, Reason.CONFIGURATION);
                    PhysicsRecordingTest.verify(root, failed.header, failed.results, "CONFIGURATION");
                    assertEquals(0, failed.round(PAPER_DOLL, 2, 101, false));
                    assertFalse(failed.world.canSample());
                    assertEquals(1, failed.results.size());
                }
            }
            try (var player = new Player(blue)) {
                player.write("drive", 0);
                assertEquals(12345, player.round(WORLD, 1, 100, true));
                assertFalse(player.failure(0, Reason.INVALID_INPUT).terminal());
                assertEquals(0, player.round(WORLD, 1, 100, true));
                assertEquals(before, worldAttempts());
                player.write("drive", 3);
                player.write("offset", .02f);
                assertEquals(56, player.round(INVENTORY, 2, 101, false));
                assertEquals(56, player.round(WORLD, 2, 101, true));
                assertEquals(Action.RESET, player.sample(1).action());
                assertEquals(.04, player.sample(1).snapshot().body(1).radiusOrX(), EPS);
                assertEquals(2, player.results.size());
                PhysicsRecordingTest.verify(root, player.header, player.results, "MANUAL");
            }
        });
    }

    @Test
    void worldCreationFailureOnlySealsTheAttemptingSource(@TempDir Path root) throws Exception {
        PhysicsInstallationFixture.run(root, (target, blue) -> {
            for (var source : List.of(WORLD, INVENTORY)) {
                try (var player = new Player(target)) {
                    rejectWorldDuring(() -> assertEquals(123456, player.round(source, 1, 100, true)));
                    assertFalse(player.poses.slot(source).physics.canSample());
                    assertEquals(0, player.round(source, 2, 101, true));
                    if (source == WORLD) {
                        player.failure(0, Reason.WORLD_CREATION);
                        PhysicsRecordingTest.verify(root, player.header, player.results, "WORLD_CREATION");
                        assertTrue(player.world.hasDebugSelection(player.selection));
                        assertEquals(56, player.round(INVENTORY, 2, 101, false));
                    } else {
                        assertTrue(player.results.isEmpty());
                        assertEquals(56, player.round(WORLD, 2, 101, true));
                        assertEquals(.04, player.sample(0).snapshot().body(1).radiusOrX(), EPS);
                        PhysicsRecordingTest.verify(root, player.header, player.results, "MANUAL");
                    }
                    assertEquals(1, player.results.size());
                }
            }
        });
    }

    @Test
    void solverFaultSurvivesWorldCleanupAndDoesNotPoisonOtherSources(@TempDir Path root) throws Exception {
        PhysicsInstallationFixture.run(root, (target, blue) -> {
            try (var player = new Player(target)) {
                assertEquals(123456, player.round(WORLD, 1, 100, true));
                assertEquals(56, player.round(WORLD, 2, 101, true));
                player.attributes[3] = 2e38f;
                player.attributes[6] = player.attributes[7] = player.attributes[8] = .01f;
                assertEquals(56, player.round(WORLD, 3, 102, true));
                assertNull(player.world.debugSnapshot());
                assertFalse(player.world.canSample());
                assertNull(player.poses.capture);
                player.failure(2, Reason.SOLVER_FAULT);
                PhysicsRecordingTest.verify(root, player.header, player.results, "SOLVER_FAULT");
                player.attributes[3] = 0;
                player.attributes[6] = player.attributes[7] = player.attributes[8] = 1;
                assertEquals(0, player.round(WORLD, 4, 103, true));
                assertEquals(56, player.round(INVENTORY, 4, 103, false));
                assertEquals(3, player.results.size());
            }
        });
    }

    @Test
    void invalidHeldAndReusedInputsConsumeOneAttemptAndBreakContinuity(@TempDir Path root) throws Exception {
        PhysicsInstallationFixture.run(root, (target, blue) -> {
            try (var player = new Player(target)) {
                player.event = new PlayerPhysicsSession.Discontinuity(null);
                player.interpolating = true;
                player.attributes[6] = -1;
                assertEquals(0, player.round(WORLD, 1, 100, true));
                var diagnostic = player.failure(0, Reason.INVALID_INPUT).diagnostic();
                assertEquals(InvalidInputReason.NEGATIVE_SCALE, diagnostic.reason());
                assertEquals("P", diagnostic.boneName());
                player.attributes[6] = 1;
                player.interpolating = false;
                assertEquals(0, player.round(WORLD, 1, 100, true));
                assertEquals(123456, player.round(WORLD, 2, 101, true));
                player.attributes[6] = -1;
                assertEquals(0, player.round(WORLD, 3, 101, true));
                assertEquals(diagnostic, player.failure(2, Reason.INVALID_INPUT).diagnostic());
                assertNull(player.world.debugSnapshot());
                assertEquals(56, player.round(SHADOW, 3, 101, false));
                player.attributes[6] = 1;
                assertEquals(56, player.round(WORLD, 4, 102, true));
                assertEquals(Action.RESET, player.sample(3).action());
                PhysicsRecordingTest.verify(root, player.header, player.results, "MANUAL");
                assertEquals(4, player.results.size());
            }
        });
    }

    @Test
    void concurrentOwnersIncludeJoinDelayAndRetireAfterTheirOutermostDraw(@TempDir Path root) throws Exception {
        PhysicsInstallationFixture.run(root, (target, blue) -> {
            try (var first = new Player(target); var second = new Player(blue)) {
                second.write("offset", .02f);
                var started = new CountDownLatch(2);
                var finished = new CountDownLatch(2);
                var scheduler = new EntityExecutionLifecycle.Scheduler() {
                    public void execute(Runnable task) {
                        new Thread(() -> {
                            task.run();
                            finished.countDown();
                        }).start();
                    }

                    public boolean tryTakeQueued(Runnable task) {
                        return false;
                    }
                };
                var owners = List.of(first, second);
                var tasks = new ArrayList<EntityExecutionLifecycle<Runnable>>();
                for (var player : owners) {
                    var lifecycle = new EntityExecutionLifecycle<Runnable>(player.runtime, player.poses::close,
                        failure -> fail(failure), scheduler);
                    tasks.add(lifecycle);
                    assertTrue(lifecycle.submit(() -> lifecycle.inWorldExecution(() -> lifecycle.inCall(() -> {
                        started.countDown();
                        try {
                            assertTrue(started.await(10, TimeUnit.SECONDS));
                        } catch (InterruptedException failure) {
                            throw new AssertionError(failure);
                        }
                        assertEquals(123456, player.attempt(WORLD, 1, 100, true));
                        return null;
                    }))));
                }
                assertTrue(finished.await(10, TimeUnit.SECONDS));
                assertTrue(first.results.isEmpty());
                assertThrows(IllegalStateException.class, tasks.get(0)::assertStateAccess);
                Thread.sleep(30);
                for (int i = 0; i < owners.size(); i++) {
                    var player = owners.get(i);
                    var task = tasks.get(i);
                    assertNull(task.awaitTask());
                    player.handoff();
                    assertTrue(player.results.get(0).timeSeconds() >= .03);
                    assertEquals(.04 + .02 * i, player.sample(0).snapshot().body(1).radiusOrX(), EPS);
                }
                var retired = tasks.get(0);
                retired.inDraw(() -> {
                    retired.retire();
                    assertTrue(first.world.canSample());
                    return null;
                });
                assertFalse(first.world.canSample());
                var continuing = tasks.get(1);
                assertTrue(continuing.submit(() -> () -> continuing.inCall(() -> second.round(WORLD, 2, 101, true))));
                var resume = continuing.awaitTask();
                assertEquals(1, second.results.size());
                resume.run();
                assertEquals(.06, second.sample(1).snapshot().body(1).radiusOrX(), EPS);
                assertTrue(continuing.submit(() -> () -> fail("retirement must discard a pending continuation")));
                continuing.retire();
                assertFalse(second.world.canSample());
            }
        });
    }

    @Test
    void detachedResultsRespectLateStartTeleportStaleHandoffAndMissingPlayback(@TempDir Path root) throws Exception {
        PhysicsInstallationFixture.run(root, (target, blue) -> {
            try (var player = new Player(target)) {
                player.poses.capture = null;
                assertEquals(123456, player.round(WORLD, 1, 100, true));
                assertFalse(player.world.debugSnapshot().hasGravityFactors());
                player.poses.capture = new PhysicsCapture(player.id, 1, player.header);
                assertEquals(0, player.round(WORLD, 2, 100, true));
                player.attributes[3] = 1.5f;
                player.attributes[14] = 1.2f;
                player.x += .03125;
                assertEquals(56, player.round(WORLD, 3, 101, true));
                var first = player.sample(0);
                assertEquals(Action.ADVANCE, first.action());
                assertEquals(0.05, first.dtSeconds());
                assertNull(first.displacement());
                assertEquals(2, player.results.get(0).frame());
                assertTrue(first.snapshot().hasGravityFactors());
                var previous = first.delta().rotation(0);
                player.attributes[3] = 0;
                player.attributes[14] = 0;
                player.x += .03125;
                assertEquals(56, player.round(WORLD, 4, 102, true));
                assertEquals(.03125, player.sample(1).displacement().x(), EPS);
                assertEquals(-1.5 / 16, first.pose().translation(0).x(), EPS);
                assertEquals(previous, first.delta().rotation(0));
                assertNotEquals(previous, player.sample(1).delta().rotation(0));
                player.event = new PlayerPhysicsSession.Discontinuity(null);
                assertEquals(56, player.round(WORLD, 4, 102, false));
                assertEquals(3, player.results.get(2).frame());
                assertEquals(3, player.sample(2).snapshot().body(1).gravityScale());
                assertNull(player.sample(2).displacement());
                assertNull(player.sample(2).animations());
                assertEquals(56, player.attempt(WORLD, 5, 103, true));
                player.event = new PlayerPhysicsSession.Discontinuity(null);
                player.handoff();
                player.skipPlayback = true;
                assertEquals(56, player.round(WORLD, 6, 104, true));
                assertEquals(List.of(End.INCOMPLETE), player.endings);
                PhysicsRecordingTest.verify(root, player.header, player.results, "INCOMPLETE");
                assertNull(player.poses.capture);
                assertNotNull(player.world.debugSnapshot());
                assertEquals(56, player.round(WORLD, 7, 105, true));
                assertFalse(player.world.debugSnapshot().hasGravityFactors());
                assertEquals(3, player.results.size());
            }
        });
    }
}
