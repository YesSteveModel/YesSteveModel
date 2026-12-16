package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.geckolib3.geo.RiderPose;
import com.elfmcys.ysm.client.entity.PhysicsLodScheduler.LodMode;
import com.elfmcys.ysm.geckolib3.geo.PhysicsRenderRoot;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.natives.render.NativePhysicsAsset;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.Action;
import com.elfmcys.ysm.proto.baked.physics.CompiledBoneProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledParameterField;
import com.elfmcys.ysm.proto.baked.physics.CompiledParameterSlotProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledPhysicsSpecProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledQuatProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledRigidBodyProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledVec3Proto;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;

import static com.elfmcys.ysm.natives.render.NativePhysicsWorld.Result.OK;
import static com.elfmcys.ysm.natives.render.NativePhysicsWorld.Result.RESET;
import static com.elfmcys.ysm.natives.render.PhysicsFixtures.asset;
import static com.elfmcys.ysm.natives.render.PhysicsFixtures.identityPose;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class PlayerPhysicsSessionIntegrationTest {
    private static final Object DEBUG_SELECTION = new Object();
    private static final Object EPOCH = new Object();
    private static final ResourceLocation PRIMARY = new ResourceLocation("ysm", "primary");
    private static final ResourceLocation SECONDARY = new ResourceLocation("ysm", "secondary");

    @Test
    void onlyStepsAndNewLandingsConsumeParameterBatches() {
        var slot = CompiledParameterSlotProto.newBuilder().setField(CompiledParameterField.GRAVITY_SCALE).build();
        var spec = spheres(1, 0).toBuilder().addSlots(slot).build();
        try (var asset = asset(spec); var player = session(asset)) {
            player.startDebug(DEBUG_SELECTION);
            var pose = identityPose();
            var batch = new float[1];
            var first = frame(1, 99, 0, null, false, true);
            assertNull(player.decide(first, false));
            var reset = player.decide(first, true);
            assertEquals(Action.RESET, reset);
            player.complete(first, reset, pose, 1, batch, false, null);
            assertNull(player.decide(first, true));
            assertNull(player.sample(PRIMARY, null, EPOCH));
            assertNull(player.debugSnapshot());

            double[] ticks = {100, 100.5, 100.5, 102.5, 107.5};
            var expected = new Action[] {Action.RESET, Action.ADVANCE, Action.REUSE, Action.ADVANCE, Action.RESET};
            for (int i = 0; i < ticks.length; i++) {
                var frame = frame(i + 2, ticks[i], 0, null, false, true);
                var action = player.decide(frame, true);
                assertEquals(expected[i], action);
                if (action != Action.REUSE)
                    batch[0]++;
                player.complete(frame, action, pose, 1, action == Action.REUSE ? null : batch, true, null);
                assertEquals(batch[0], player.debugSnapshot().body(0).gravityScale());
                assertNull(player.decide(frame, true));
            }
            assertEquals(4F, batch[0]);
            var jump = new PlayerPhysicsSession.Discontinuity(new Vec3(32, 0, 0));
            var waiting = frame(6, 107.5, 16, jump, true, true);
            assertEquals(Action.HOLD, process(player, waiting, pose));
            assertNull(player.decide(waiting, true));
            assertNull(player.debugSnapshot());
            var landing = frame(6, 107.5, 32, jump, false, true);
            assertTrue(player.needsDiscontinuitySample(landing));
            var action = player.decide(landing, true);
            assertEquals(Action.RESET, action);
            batch[0]++;
            player.complete(landing, action, pose, 1, batch, true, null);
            assertEquals(5F, player.debugSnapshot().body(0).gravityScale());
            assertNull(player.decide(landing, true));
            var invalid = frame(7, 108, 33, jump, false, true);
            var advance = player.decide(invalid, true);
            assertEquals(Action.ADVANCE, advance);
            player.complete(invalid, advance, pose, 1, batch, false, null);
            assertNull(player.decide(invalid, true));
            assertNull(player.debugSnapshot());
            assertNull(player.sample(PRIMARY, jump, EPOCH));
            assertTrue(player.canSample());
        }
    }

    @Test
    void missedDisableInvalidatesSamplesWithoutGrantingAnotherStepInTheSameFrame() throws IOException {
        try (var asset = asset(); var player = session(asset)) {
            player.startDebug(DEBUG_SELECTION);
            var input = identityPose();
            process(player, frame(1, 100, 0, null, false, true), input);
            var moving = frame(2, 101, 1, null, false, true);
            process(player, moving, input);
            assertSame(moving.root(), player.renderRoot(2, PRIMARY, null, EPOCH));
            var epoch = new Object();
            assertNull(player.sample(PRIMARY, null, null));
            assertNull(player.sample(PRIMARY, null, epoch));
            assertNull(player.renderRoot(2, PRIMARY, null, epoch));
            assertNull(player.decide(new PlayerPhysicsSession.Frame(2, PRIMARY, 102, null, false, root(2), 0, 0, false,
                DEBUG_SELECTION, LodMode.FULL, epoch), true));
            assertNull(player.debugSnapshot());
            var resumed = new PlayerPhysicsSession.Frame(3, PRIMARY, 103, null, false, root(3), 0, 0, false,
                DEBUG_SELECTION, LodMode.FULL, epoch);
            assertEquals(Action.RESET, process(player, resumed, input));
            assertFalse(player.debugSnapshot().contactsSampled());
            assertNull(player.decide(new PlayerPhysicsSession.Frame(3, PRIMARY, 103, null, false, null, 0, 0, false,
                DEBUG_SELECTION, LodMode.FULL, null), false));
            assertNull(player.sample(PRIMARY, null, epoch));
            assertNull(player.debugSnapshot());
        }
    }

    @Test
    void oneCompletionPerFrameAndEventsPrecedePausedReuse() throws IOException {
        try (var asset = asset(); var player = session(asset);
            var other = session(asset)) {
            var input = identityPose();
            other.startDebug(DEBUG_SELECTION);
            process(other, frame(1, 100, 0, null, false, true), input);
            var otherInitial = other.sample(PRIMARY, null, EPOCH);
            assertFalse(other.debugSnapshot().contactsSampled());
            other.stopDebug(DEBUG_SELECTION);

            process(player, 1, 100, 0, null, false, input);
            var initial = player.sample(PRIMARY, null, EPOCH);
            var initialIdentity = player.sampleIdentity(PRIMARY, null, EPOCH);
            assertEquals(RESET, initial.result());
            player.startDebug(DEBUG_SELECTION);
            process(player, frame(2, 101, 1, null, false, true), input);
            var moving = player.sample(PRIMARY, null, EPOCH);
            assertEquals(OK, moving.result());
            assertNotEquals(0, moving.delta().component(0, 1));
            var movingBody = player.debugSnapshot().body(1);
            process(player, 2, 102, 2, null, false, input);
            assertSame(moving, player.sample(PRIMARY, null, EPOCH));
            process(player, 3, 101, 1, null, false, input);
            assertSame(moving, player.sample(PRIMARY, null, EPOCH));
            assertEquals(movingBody, player.debugSnapshot().body(1));
            assertSame(otherInitial, other.sample(PRIMARY, null, EPOCH));
            assertNull(other.debugSnapshot());

            var teleport = new PlayerPhysicsSession.Discontinuity(null);
            assertNull(player.sample(PRIMARY, teleport, EPOCH));
            var firstAfterTeleport = frame(3, 101, 4, teleport, false, false);
            assertTrue(player.needsDiscontinuitySample(firstAfterTeleport));
            process(player, firstAfterTeleport, input);
            var landed = player.sample(PRIMARY, teleport, EPOCH);
            assertEquals(RESET, landed.result());
            assertNotSame(initialIdentity, player.sampleIdentity(PRIMARY, teleport, EPOCH));
            assertSame(initial.delta(), landed.delta());
            assertFalse(player.needsDiscontinuitySample(firstAfterTeleport));
            assertFalse(player.needsDiscontinuitySample(frame(4, 101, 4, teleport, false, false)));
            process(player, 4, 102, 20, teleport, false, input);
            assertEquals(RESET, player.sample(PRIMARY, teleport, EPOCH).result());
            process(player, 5, 107, 20, teleport, false, input);
            assertEquals(RESET, player.sample(PRIMARY, teleport, EPOCH).result());
            assertNull(player.sample(SECONDARY, teleport, EPOCH));
            process(player, new PlayerPhysicsSession.Frame(5, SECONDARY, 107, teleport, false, root(20), 0, 0, false,
                null, LodMode.FULL, EPOCH), input);
            assertNull(player.sample(PRIMARY, teleport, EPOCH));
            assertEquals(RESET, player.sample(SECONDARY, teleport, EPOCH).result());
        }
    }

    @Test
    void remoteRetargetAndInvalidPausedInputRevokeUntilValidLanding() throws IOException {
        try (var asset = asset(); var player = session(asset)) {
            var input = identityPose();
            process(player, 1, 100, 0, null, false, input);
            process(player, 2, 101, 1, null, false, input);
            var remote = new PlayerPhysicsSession.Discontinuity(new Vec3(25, 0, 0));
            assertNull(player.sample(PRIMARY, remote, EPOCH));
            assertFalse(player.needsDiscontinuitySample(frame(3, 102, 9, remote, true, false)));
            process(player, 3, 102, 9, remote, true, input);
            assertNull(player.sample(PRIMARY, remote, EPOCH));
            process(player, 4, 103, 17, remote, true, input);
            assertNull(player.sample(PRIMARY, remote, EPOCH));
            var changedTarget = new PlayerPhysicsSession.Discontinuity(new Vec3(41, 0, 0));
            input[7] = 2;
            process(player, 5, 104, 25, changedTarget, true, input);
            assertNull(player.sample(PRIMARY, changedTarget, EPOCH));
            assertNotNull(player.lastInvalidInput());
            input[7] = 1;
            var sameFrame = frame(5, 104, 41, changedTarget, false, false);
            assertFalse(player.needsDiscontinuitySample(sameFrame));
            assertNull(player.decide(sameFrame, true));
            process(player, 6, 105, 33, changedTarget, true, input);
            assertNull(player.sample(PRIMARY, changedTarget, EPOCH));
            assertTrue(player.needsDiscontinuitySample(frame(7, 106, 41, changedTarget, false, false)));
            input[6] = Float.NaN;
            process(player, 7, 106, 41, changedTarget, false, input);
            assertNull(player.sample(PRIMARY, changedTarget, EPOCH));
            assertFalse(player.needsDiscontinuitySample(frame(8, 106, 41, changedTarget, false, false)));
            input[6] = 1;
            process(player, 8, 106, 41, changedTarget, false, input);
            assertEquals(RESET, player.sample(PRIMARY, changedTarget, EPOCH).result());
            process(player, 9, 107, 41, changedTarget, false, input);
            assertEquals(OK, player.sample(PRIMARY, changedTarget, EPOCH).result());

            long frame = 9;
            for (var illegalScale : new float[][] {{-1, -1, -1, 1}, {2, 1, 1, 1}, {0.005F, 0.005F, 0.005F, 1},
                {20, 20, 20, 20}, {0, 1, Float.NaN, 1}}) {
                input[6] = illegalScale[0];
                input[7] = illegalScale[1];
                input[8] = illegalScale[2];
                input[20] = input[21] = input[22] = illegalScale[3];
                input[9] = input[10] = 1;
                process(player, ++frame, 107, 41, changedTarget, false, input);
                assertTrue(player.canSample());
                assertNull(player.sample(PRIMARY, changedTarget, EPOCH));
                assertNotNull(player.lastInvalidInput());
                input = identityPose();
                process(player, ++frame, 107, 41, changedTarget, false, input);
                assertEquals(RESET, player.sample(PRIMARY, changedTarget, EPOCH).result());
                assertNull(player.lastInvalidInput());
            }
        }
    }

    @Test
    void garmentChangesWaitForAdvanceOrAPausedDiscontinuityReset() throws IOException {
        try (var asset = asset(); var player = session(asset)) {
            var visible = identityPose();
            process(player, 1, 100, 0, null, false, visible);
            player.startDebug(DEBUG_SELECTION);
            process(player, frame(2, 101, 1, null, false, true), visible);
            var moving = player.sample(PRIMARY, null, EPOCH);
            var snapshot = player.debugSnapshot();
            assertEquals(OK, moving.result());
            assertNotEquals(0F, moving.delta().component(0, 1));
            assertNotNull(snapshot);

            var hidden = visible.clone();
            hidden[7] = 0;
            process(player, frame(2, 102, 1, null, false, true), hidden);
            assertSame(moving, player.sample(PRIMARY, null, EPOCH));
            assertSame(snapshot, player.debugSnapshot());
            process(player, frame(3, 101, 1, null, false, true), hidden);
            assertSame(moving, player.sample(PRIMARY, null, EPOCH));
            assertSame(snapshot, player.debugSnapshot());

            process(player, frame(4, 102, 1, null, false, true), hidden);
            var stopped = player.sample(PRIMARY, null, EPOCH);
            assertEquals(OK, stopped.result());
            for (int component = 0; component < 7; ++component) {
                assertEquals(component == 6 ? 1F : 0F, stopped.delta().component(0, component));
            }

            var teleport = new PlayerPhysicsSession.Discontinuity(null);
            var restored = frame(5, 102, 8, teleport, false, true);
            visible[6] = visible[7] = visible[8] = 2;
            assertNull(player.sample(PRIMARY, teleport, EPOCH));
            assertTrue(player.needsDiscontinuitySample(restored));
            process(player, restored, visible);
            assertEquals(RESET, player.sample(PRIMARY, teleport, EPOCH).result());
            var body = player.debugSnapshot().body(1);
            assertEquals(0.5F, body.radiusOrX());
            assertEquals(3F, body.py());
            assertFalse(player.needsDiscontinuitySample(restored));
        }
    }

    @Test
    void pausedEnableAndResetNeverPresentUnsampledContactsAsSeparation() throws IOException {
        try (var asset = asset(); var player = session(asset);
            var control = session(asset)) {
            var input = identityPose();
            process(player, 1, 100, 0, null, false, input);
            process(control, 1, 100, 0, null, false, input);
            var initial = player.sample(PRIMARY, null, EPOCH);
            assertNull(player.debugSnapshot());
            player.startDebug(DEBUG_SELECTION);
            var paused = player.debugSnapshot();
            assertFalse(paused.contactsSampled());

            process(player, frame(3, 100, 0, null, false, true), input);
            assertSame(initial, player.sample(PRIMARY, null, EPOCH));
            assertSame(paused, player.debugSnapshot());

            process(player, frame(7, 102, 1, null, false, true), input);
            process(control, 2, 102, 1, null, false, input);
            var moving = player.sample(PRIMARY, null, EPOCH);
            var snapshot = player.debugSnapshot();
            assertEquals(OK, moving.result());
            assertEquals(control.sample(PRIMARY, null, EPOCH).delta().component(0, 1), moving.delta().component(0, 1));
            assertTrue(snapshot.contactsSampled());
            var body = snapshot.body(1);
            assertNull(control.debugSnapshot());
            player.stopDebug(DEBUG_SELECTION);
            player.startDebug(DEBUG_SELECTION);
            assertFalse(player.debugSnapshot().contactsSampled());
            assertEquals(body, player.debugSnapshot().body(1));

            process(player, frame(8, 107, 1, null, false, true), input);
            assertEquals(RESET, player.sample(PRIMARY, null, EPOCH).result());
            assertFalse(player.debugSnapshot().contactsSampled());
            player.stopDebug(DEBUG_SELECTION);
            assertNull(player.debugSnapshot());
            assertTrue(snapshot.contactsSampled());
            assertEquals(body, snapshot.body(1));
        }
    }

    @Test
    void capacityFaultClosesOnlyThatWorldAndReplacementMaySolve() {
        // Twelve overlapping spheres exceed the default capacity of 48 contact constraints.
        try (var dense = asset(spheres(12, 0.001f)); var sparse = asset(spheres(12, 0.2f));
            var world = NativePhysicsWorld.create(dense); var limited = new PlayerPhysicsSession(world);
            var other = session(sparse)) {
            var input = identityPose();
            limited.startDebug(DEBUG_SELECTION);
            process(limited, frame(1, 100, 0, null, false, true), input);
            assertNotNull(limited.debugSnapshot());
            process(other, 1, 100, 0, null, false, input);
            assertEquals(RESET, limited.sample(PRIMARY, null, EPOCH).result());
            process(limited, frame(2, 101, 1, null, false, true), input);
            assertTrue(limited.hasDebugSelection(DEBUG_SELECTION));
            assertNull(limited.debugSnapshot());
            assertFalse(limited.canSample());
            assertNull(limited.sample(PRIMARY, null, EPOCH));
            assertThrows(IllegalStateException.class, world::readDebugSnapshot);
            process(limited, 3, 102, 1, new PlayerPhysicsSession.Discontinuity(null), false, input);
            assertFalse(limited.canSample());
            limited.close();
            assertFalse(limited.hasDebugSelection(DEBUG_SELECTION));
            process(other, 2, 101, 1, null, false, input);
            assertEquals(OK, other.sample(PRIMARY, null, EPOCH).result());
            try (var replacement = session(sparse)) {
                process(replacement, 3, 102, 1, null, false, input);
                assertEquals(RESET, replacement.sample(PRIMARY, null, EPOCH).result());
                process(replacement, 4, 103, 1, null, false, input);
                assertEquals(OK, replacement.sample(PRIMARY, null, EPOCH).result());
            }
        }
    }

    @Test
    void nonfiniteWritebackRevokesCompletedSampleAndClosesOnlyThatWorld() {
        try (var asset = asset(spheres(1, 0)); var world = NativePhysicsWorld.create(asset);
            var faulty = new PlayerPhysicsSession(world); var other = session(asset)) {
            var input = identityPose();
            process(faulty, 1, 100, 0, null, false, input);
            process(other, 1, 100, 0, null, false, input);
            process(faulty, 2, 101, 0, null, false, input);
            assertEquals(OK, faulty.sample(PRIMARY, null, EPOCH).result());

            var overflow = input.clone();
            // The body stays finite in model space. The animated parent moves far enough that
            // dividing by its legal scale overflows the child's local translation.
            overflow[3] = 2e38f;
            overflow[6] = overflow[7] = overflow[8] = 0.01f;
            process(faulty, 3, 102, 0, null, false, overflow);
            assertFalse(faulty.canSample());
            assertNull(faulty.sample(PRIMARY, null, EPOCH));
            assertThrows(IllegalStateException.class, world::readDebugSnapshot);
            process(other, 2, 101, 0, null, false, input);
            assertEquals(OK, other.sample(PRIMARY, null, EPOCH).result());
        }
    }

    @Test
    void reducedRateSkipsTransientInvalidInputAndAdvancesWithoutReset() throws IOException {
        try (var asset = asset(); var player = session(asset)) {
            var input = identityPose();
            process(player, 1, 100, 0, null, false, input);
            assertEquals(RESET, player.sample(PRIMARY, null, EPOCH).result());
            process(player, 2, 101, 1, null, false, input);
            var stepped = player.sample(PRIMARY, null, EPOCH);
            assertEquals(OK, stepped.result());

            input[6] = -1;
            process(player, new PlayerPhysicsSession.Frame(3, PRIMARY, 102, null, false, root(2), 0, 0, false, null,
                LodMode.REUSE_ONLY, EPOCH), input);
            assertNull(player.decide(frame(3, 102, 2, null, false, false), true));
            assertSame(stepped, player.sample(PRIMARY, null, EPOCH));
            assertNull(player.lastInvalidInput());
            input[6] = 1;
            process(player, 4, 103, 3, null, false, input);
            assertEquals(OK, player.sample(PRIMARY, null, EPOCH).result());
            input[6] = -1;
            var paused = frame(5, 103, 3, null, false, false);
            assertEquals(Action.REUSE, process(player, paused, input));
            assertNull(player.sample(PRIMARY, null, EPOCH));
            assertNotNull(player.lastInvalidInput());
            assertNull(player.decide(paused, true));
        }
    }

    @Test
    void suspensionRevokesPresentationEvenWhenAnimationSkipsTheFrame() throws IOException {
        try (var asset = asset(); var player = session(asset)) {
            var input = identityPose();
            player.startDebug(DEBUG_SELECTION);
            process(player, frame(1, 100, 0, null, false, true), input);
            process(player, frame(2, 101, 1, null, false, true), input);
            var stepped = player.sample(PRIMARY, null, EPOCH);
            assertNotEquals(0, stepped.delta().component(0, 1));
            process(player, frame(3, 102, 2, null, false, true), null);
            assertSame(stepped, player.sample(PRIMARY, null, EPOCH));
            assertNotNull(player.debugSnapshot());
            process(player, new PlayerPhysicsSession.Frame(4, PRIMARY, 103, null, false, null, 0, 0, false,
                DEBUG_SELECTION, LodMode.SUSPENDED, EPOCH), null);
            assertNull(player.sample(PRIMARY, null, EPOCH));
            assertNull(player.debugSnapshot());

            var resumed = frame(5, 104, 3, null, false, true);
            process(player, resumed, null);
            assertNull(player.sample(PRIMARY, null, EPOCH));
            process(player, resumed, input);
            assertEquals(RESET, player.sample(PRIMARY, null, EPOCH).result());
            assertNotNull(player.debugSnapshot());
        }
    }

    @Test
    void suspendedLandingDefersThePausedResampleUntilPhysicsResumes() throws IOException {
        try (var asset = asset(); var player = session(asset)) {
            var jump = new PlayerPhysicsSession.Discontinuity(new Vec3(32, 0, 0));
            var landed = new PlayerPhysicsSession.Frame(1, PRIMARY, 100, jump, false, null, 0, 0, false, null,
                LodMode.SUSPENDED, EPOCH);
            assertFalse(player.needsDiscontinuitySample(landed));
            process(player, landed, identityPose());
            assertNull(player.sample(PRIMARY, jump, EPOCH));
            var resumed = frame(2, 100, 32, jump, false, false);
            assertTrue(player.needsDiscontinuitySample(resumed));
            process(player, resumed, identityPose());
            assertEquals(RESET, player.sample(PRIMARY, jump, EPOCH).result());
            assertFalse(player.needsDiscontinuitySample(resumed));
        }
    }

    @Test
    void reducedRateStillAdvancesWhenAnimationOnlyCompletesOnReuseFrames() throws IOException {
        try (var asset = asset(); var player = session(asset)) {
            var input = identityPose();
            for (int id = 2; id <= 16; id += 2) {
                process(player, new PlayerPhysicsSession.Frame(id, PRIMARY, 100 + id / 2, null, false, root(0), 0, 0,
                    false, null, LodMode.REUSE_ONLY, EPOCH), input);
                assertEquals(id == 2 ? RESET : OK, player.sample(PRIMARY, null, EPOCH).result());
            }
        }
    }

    private static PlayerPhysicsSession session(NativePhysicsAsset asset) {
        var physics = new ModelRenderTarget.Physics(asset, null, null, "fixture");
        return new PlayerPhysicsSession(new PlayerPoses.Configuration(physics));
    }

    private static CompiledPhysicsSpecProto spheres(int count, float spacing) {
        var zero = CompiledVec3Proto.newBuilder().build();
        var identity = CompiledQuatProto.newBuilder().setW(1).build();
        var spec = CompiledPhysicsSpecProto.newBuilder().setDynamicBoneCount(1).setGravity(zero);
        spec.addBones(CompiledBoneProto.newBuilder().setGeomPivotPx(zero).setBindPosM(zero).setBindRotQuat(identity)
            .setRequiresUniformScale(true).build());
        spec.addBones(CompiledBoneProto.newBuilder().setParentIndex(0).setGeomPivotPx(zero).setBindPosM(zero)
            .setBindRotQuat(identity).setRequiresUniformScale(true).build());
        for (int i = 0; i < count; i++) {
            var body = CompiledRigidBodyProto.newBuilder().setMode(1).setShapeType(1).setCollisionGroup(0)
                .setNonCollisionMask(0).setNonCollisionSet(0)
                .setShapeParams(CompiledVec3Proto.newBuilder().setX(0.05f).build())
                .setLocalPos(CompiledVec3Proto.newBuilder().setX(i * spacing).build()).setLocalRot(identity).setMass(1)
                .setGravityScale(1).setDisableWhenHidden(true);
            if (i == 0) {
                body.setBoneIndex(1);
            }
            spec.addBodies(body.build());
        }
        return spec.build();
    }

    private static void process(PlayerPhysicsSession player, long frame, double tick, double x,
        PlayerPhysicsSession.Discontinuity event, boolean interpolating, float[] pose) {
        process(player, frame(frame, tick, x, event, interpolating, false), pose);
    }

    private static Action process(PlayerPhysicsSession player, PlayerPhysicsSession.Frame frame, float[] pose) {
        var action = player.decide(frame, pose != null);
        if (action != null)
            player.complete(frame, action, pose, 1, null, true, null);
        return action;
    }

    private static PlayerPhysicsSession.Frame frame(long frame, double tick, double x,
        PlayerPhysicsSession.Discontinuity event, boolean interpolating, boolean debugEnabled) {
        return new PlayerPhysicsSession.Frame(frame, PRIMARY, tick, event, interpolating, root(x), 0, 0, false,
            debugEnabled ? DEBUG_SELECTION : null, LodMode.FULL, EPOCH);
    }

    private static PhysicsRenderRoot root(double x) {
        return new PhysicsRenderRoot(x, 0, 0, 0, 0, 0, 0, 0, 0, 1, RiderPose.NONE);
    }
}
