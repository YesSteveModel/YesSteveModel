package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.client.animation.AnimationParallelTicker.RiderPose;
import com.elfmcys.ysm.client.entity.PhysicsLodScheduler.LodMode;
import com.elfmcys.ysm.geckolib3.geo.PhysicsRenderRoot;
import com.elfmcys.ysm.natives.render.NativePhysicsAsset;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld;
import com.elfmcys.ysm.proto.baked.physics.CompiledBoneProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledPhysicsSpecProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledQuatProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledRigidBodyProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledVec3Proto;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;

import static com.elfmcys.ysm.natives.render.NativePhysicsWorld.Result.OK;
import static com.elfmcys.ysm.natives.render.NativePhysicsWorld.Result.RESET;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class PlayerPhysicsSessionIntegrationTest {
    private static final Object DEBUG_SELECTION = new Object();

    @BeforeAll
    static void bootstrap() throws Exception {
        PlayerAnimationHostFixture.animationSubject();
    }

    @Test
    void oneCompletionPerFrameAndEventsPrecedePausedReuse() throws IOException {
        try (var asset = asset(); var player = new PlayerPhysicsSession(asset);
            var other = new PlayerPhysicsSession(asset)) {
            var input = identityPose();
            other.startDebug(DEBUG_SELECTION);
            other.process(frame(1, 100, 0, null, false, true), input, 1);
            var otherInitial = other.sample(Level.OVERWORLD, null);
            assertFalse(other.debugSnapshot().contactsSampled());
            other.stopDebug(DEBUG_SELECTION);

            process(player, 1, 100, 0, null, false, input);
            var initial = player.sample(Level.OVERWORLD, null);
            assertEquals(RESET, initial.result());
            player.startDebug(DEBUG_SELECTION);
            player.process(frame(2, 101, 1, null, false, true), input, 1);
            var moving = player.sample(Level.OVERWORLD, null);
            assertEquals(OK, moving.result());
            assertNotEquals(0, moving.delta().component(0, 1));
            var movingBody = player.debugSnapshot().body(1);
            process(player, 2, 102, 2, null, false, input);
            assertSame(moving, player.sample(Level.OVERWORLD, null));
            process(player, 3, 101, 1, null, false, input);
            assertSame(moving, player.sample(Level.OVERWORLD, null));
            assertEquals(movingBody, player.debugSnapshot().body(1));
            assertSame(otherInitial, other.sample(Level.OVERWORLD, null));
            assertNull(other.debugSnapshot());

            var teleport = new PlayerPhysicsSession.Discontinuity(null);
            assertNull(player.sample(Level.OVERWORLD, teleport));
            var firstAfterTeleport = frame(3, 101, 4, teleport, false, false);
            assertTrue(player.needsDiscontinuitySample(firstAfterTeleport));
            player.process(firstAfterTeleport, input, 1);
            var landed = player.sample(Level.OVERWORLD, teleport);
            assertEquals(RESET, landed.result());
            assertNotSame(initial, landed);
            assertSame(initial.delta(), landed.delta());
            assertFalse(player.needsDiscontinuitySample(firstAfterTeleport));
            assertFalse(player.needsDiscontinuitySample(frame(4, 101, 4, teleport, false, false)));
            process(player, 4, 102, 20, teleport, false, input);
            assertEquals(RESET, player.sample(Level.OVERWORLD, teleport).result());
            process(player, 5, 107, 20, teleport, false, input);
            assertEquals(RESET, player.sample(Level.OVERWORLD, teleport).result());
            assertNull(player.sample(Level.NETHER, teleport));
            player.process(
                new PlayerPhysicsSession.Frame(5, Level.NETHER, 107, teleport, false, root(20), 0, 0, false, null),
                input, 1);
            assertNull(player.sample(Level.OVERWORLD, teleport));
            assertEquals(RESET, player.sample(Level.NETHER, teleport).result());
        }
    }

    @Test
    void remoteRetargetAndInvalidPausedInputRevokeUntilValidLanding() throws IOException {
        try (var asset = asset(); var player = new PlayerPhysicsSession(asset)) {
            var input = identityPose();
            process(player, 1, 100, 0, null, false, input);
            process(player, 2, 101, 1, null, false, input);
            var remote = new PlayerPhysicsSession.Discontinuity(new Vec3(25, 0, 0));
            assertNull(player.sample(Level.OVERWORLD, remote));
            assertFalse(player.needsDiscontinuitySample(frame(3, 102, 9, remote, true, false)));
            process(player, 3, 102, 9, remote, true, input);
            assertNull(player.sample(Level.OVERWORLD, remote));
            process(player, 4, 103, 17, remote, true, input);
            assertNull(player.sample(Level.OVERWORLD, remote));
            var changedTarget = new PlayerPhysicsSession.Discontinuity(new Vec3(41, 0, 0));
            input[7] = 2;
            process(player, 5, 104, 25, changedTarget, true, input);
            assertNull(player.sample(Level.OVERWORLD, changedTarget));
            input[7] = 1;
            process(player, 6, 105, 33, changedTarget, true, input);
            assertNull(player.sample(Level.OVERWORLD, changedTarget));
            assertTrue(player.needsDiscontinuitySample(frame(7, 106, 41, changedTarget, false, false)));
            input[6] = Float.NaN;
            process(player, 7, 106, 41, changedTarget, false, input);
            assertNull(player.sample(Level.OVERWORLD, changedTarget));
            assertFalse(player.needsDiscontinuitySample(frame(8, 106, 41, changedTarget, false, false)));
            input[6] = 1;
            process(player, 8, 106, 41, changedTarget, false, input);
            assertEquals(RESET, player.sample(Level.OVERWORLD, changedTarget).result());
            process(player, 9, 107, 41, changedTarget, false, input);
            assertEquals(OK, player.sample(Level.OVERWORLD, changedTarget).result());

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
                assertNull(player.sample(Level.OVERWORLD, changedTarget));
                assertNotNull(player.lastInvalidInput());
                input = identityPose();
                process(player, ++frame, 107, 41, changedTarget, false, input);
                assertEquals(RESET, player.sample(Level.OVERWORLD, changedTarget).result());
                assertNull(player.lastInvalidInput());
            }
        }
    }

    @Test
    void garmentChangesWaitForAdvanceOrAPausedDiscontinuityReset() throws IOException {
        try (var asset = asset(); var player = new PlayerPhysicsSession(asset)) {
            var visible = identityPose();
            process(player, 1, 100, 0, null, false, visible);
            player.startDebug(DEBUG_SELECTION);
            player.process(frame(2, 101, 1, null, false, true), visible, 1);
            var moving = player.sample(Level.OVERWORLD, null);
            var snapshot = player.debugSnapshot();
            assertEquals(OK, moving.result());
            assertNotEquals(0F, moving.delta().component(0, 1));
            assertNotNull(snapshot);

            var hidden = visible.clone();
            hidden[7] = 0;
            player.process(frame(2, 102, 1, null, false, true), hidden, 1);
            assertSame(moving, player.sample(Level.OVERWORLD, null));
            assertSame(snapshot, player.debugSnapshot());
            player.process(frame(3, 101, 1, null, false, true), hidden, 1);
            assertSame(moving, player.sample(Level.OVERWORLD, null));
            assertSame(snapshot, player.debugSnapshot());

            player.process(frame(4, 102, 1, null, false, true), hidden, 1);
            var stopped = player.sample(Level.OVERWORLD, null);
            assertEquals(OK, stopped.result());
            for (int component = 0; component < 7; ++component) {
                assertEquals(component == 6 ? 1F : 0F, stopped.delta().component(0, component));
            }

            var teleport = new PlayerPhysicsSession.Discontinuity(null);
            var restored = frame(5, 102, 8, teleport, false, true);
            visible[6] = visible[7] = visible[8] = 2;
            assertNull(player.sample(Level.OVERWORLD, teleport));
            assertTrue(player.needsDiscontinuitySample(restored));
            player.process(restored, visible, 1);
            assertEquals(RESET, player.sample(Level.OVERWORLD, teleport).result());
            var body = player.debugSnapshot().body(1);
            assertEquals(0.5F, body.radiusOrX());
            assertEquals(3F, body.py());
            assertFalse(player.needsDiscontinuitySample(restored));
        }
    }

    @Test
    void pausedEnableAndResetNeverPresentUnsampledContactsAsSeparation() throws IOException {
        try (var asset = asset(); var player = new PlayerPhysicsSession(asset);
            var control = new PlayerPhysicsSession(asset)) {
            var input = identityPose();
            process(player, 1, 100, 0, null, false, input);
            process(control, 1, 100, 0, null, false, input);
            var initial = player.sample(Level.OVERWORLD, null);
            assertNull(player.debugSnapshot());
            player.startDebug(DEBUG_SELECTION);
            var paused = player.debugSnapshot();
            assertFalse(paused.contactsSampled());

            player.process(frame(3, 100, 0, null, false, true), input, 1);
            assertSame(initial, player.sample(Level.OVERWORLD, null));
            assertSame(paused, player.debugSnapshot());

            player.process(frame(7, 102, 1, null, false, true), input, 1);
            process(control, 2, 102, 1, null, false, input);
            var moving = player.sample(Level.OVERWORLD, null);
            var snapshot = player.debugSnapshot();
            assertEquals(OK, moving.result());
            assertEquals(control.sample(Level.OVERWORLD, null).delta().component(0, 1), moving.delta().component(0, 1));
            assertTrue(snapshot.contactsSampled());
            var body = snapshot.body(1);

            player.process(frame(8, 107, 1, null, false, true), input, 1);
            assertEquals(RESET, player.sample(Level.OVERWORLD, null).result());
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
        try (var dense = sphereAsset(12, 0.001f); var sparse = sphereAsset(12, 0.2f);
            var world = NativePhysicsWorld.create(dense);
            var limited = new PlayerPhysicsSession(world); var other = new PlayerPhysicsSession(sparse)) {
            var input = identityPose();
            process(limited, 1, 100, 0, null, false, input);
            process(other, 1, 100, 0, null, false, input);
            assertEquals(RESET, limited.sample(Level.OVERWORLD, null).result());
            process(limited, 2, 101, 1, null, false, input);
            assertFalse(limited.canSample());
            assertNull(limited.sample(Level.OVERWORLD, null));
            assertThrows(IllegalStateException.class, world::readDebugSnapshot);
            process(limited, 3, 102, 1, new PlayerPhysicsSession.Discontinuity(null), false, input);
            assertFalse(limited.canSample());
            process(other, 2, 101, 1, null, false, input);
            assertEquals(OK, other.sample(Level.OVERWORLD, null).result());
            try (var replacement = new PlayerPhysicsSession(sparse)) {
                process(replacement, 3, 102, 1, null, false, input);
                assertEquals(RESET, replacement.sample(Level.OVERWORLD, null).result());
                process(replacement, 4, 103, 1, null, false, input);
                assertEquals(OK, replacement.sample(Level.OVERWORLD, null).result());
            }
        }
    }

    @Test
    void nonfiniteWritebackRevokesCompletedSampleAndClosesOnlyThatWorld() {
        try (var asset = sphereAsset(1, 0); var world = NativePhysicsWorld.create(asset);
            var faulty = new PlayerPhysicsSession(world); var other = new PlayerPhysicsSession(asset)) {
            var input = identityPose();
            process(faulty, 1, 100, 0, null, false, input);
            process(other, 1, 100, 0, null, false, input);
            process(faulty, 2, 101, 0, null, false, input);
            assertEquals(OK, faulty.sample(Level.OVERWORLD, null).result());

            var overflow = input.clone();
            // The body stays finite in model space. The animated parent moves far enough that
            // dividing by its legal scale overflows the child's local translation.
            overflow[3] = 2e38f;
            overflow[6] = overflow[7] = overflow[8] = 0.01f;
            process(faulty, 3, 102, 0, null, false, overflow);
            assertFalse(faulty.canSample());
            assertNull(faulty.sample(Level.OVERWORLD, null));
            assertThrows(IllegalStateException.class, world::readDebugSnapshot);
            process(other, 2, 101, 0, null, false, input);
            assertEquals(OK, other.sample(Level.OVERWORLD, null).result());
        }
    }

    @Test
    void lodModesReuseWithoutSteppingAndSuspendUntilReset() throws IOException {
        try (var asset = asset(); var player = new PlayerPhysicsSession(asset)) {
            var input = identityPose();
            process(player, 1, 100, 0, null, false, input);
            assertEquals(RESET, player.sample(Level.OVERWORLD, null).result());
            process(player, 2, 101, 1, null, false, input);
            var stepped = player.sample(Level.OVERWORLD, null);
            assertEquals(OK, stepped.result());

            player.process(new PlayerPhysicsSession.Frame(3, Level.OVERWORLD, 102, null, false, root(2), 0, 0, false,
                null, LodMode.REUSE_ONLY), input, 1);
            assertSame(stepped, player.sample(Level.OVERWORLD, null));

            player.process(new PlayerPhysicsSession.Frame(4, Level.OVERWORLD, 103, null, false, root(3), 0, 0, false,
                null, LodMode.SUSPENDED), input, 1);
            assertNull(player.sample(Level.OVERWORLD, null));

            process(player, 5, 104, 3, null, false, input);
            assertEquals(RESET, player.sample(Level.OVERWORLD, null).result());
        }
    }

    private static NativePhysicsAsset sphereAsset(int count, float spacing) {
        var zero = CompiledVec3Proto.newBuilder().build();
        var identity = CompiledQuatProto.newBuilder().setW(1).build();
        var spec = CompiledPhysicsSpecProto.newBuilder().setDynamicBoneCount(1).setGravity(zero);
        spec.addBones(CompiledBoneProto.newBuilder().setGeomPivotPx(zero).setBindPosM(zero).setBindRotQuat(identity)
            .setRequiresUniformScale(true).build());
        spec.addBones(CompiledBoneProto.newBuilder().setParentIndex(0).setGeomPivotPx(zero).setBindPosM(zero)
            .setBindRotQuat(identity).setRequiresUniformScale(true).build());
        for (int i = 0; i < count; i++) {
            var body = CompiledRigidBodyProto.newBuilder()
                .setMode(1).setShapeType(1).setCollisionGroup(0).setNonCollisionMask(0).setNonCollisionSet(0)
                .setShapeParams(CompiledVec3Proto.newBuilder().setX(0.05f).build())
                .setLocalPos(CompiledVec3Proto.newBuilder().setX(i * spacing).build())
                .setLocalRot(identity)
                .setMass(1).setGravityScale(1).setDisableWhenHidden(true);
            if (i == 0) {
                body.setBoneIndex(1);
            }
            spec.addBodies(body.build());
        }
        try (var input = ArrayBuffer.move(spec.build().toByteArray())) {
            return NativePhysicsAsset.create(input, 1, count, 0, 0);
        }
    }

    private NativePhysicsAsset asset() throws IOException {
        try (var resource = getClass().getResourceAsStream("/format/physics-spec-v1.bin");
            var input = ArrayBuffer.move(resource.readAllBytes())) {
            return NativePhysicsAsset.create(input, 1, 3, 2, 1);
        }
    }

    private static float[] identityPose() {
        var attributes = new float[28];
        for (int slot : new int[] {6, 7, 8, 20, 21, 22})
            attributes[slot] = 1;
        return attributes;
    }

    private static void process(PlayerPhysicsSession player, long frame, double tick, double x,
        PlayerPhysicsSession.Discontinuity event, boolean interpolating, float[] pose) {
        player.process(frame(frame, tick, x, event, interpolating, false), pose, 1);
    }

    private static PlayerPhysicsSession.Frame frame(long frame, double tick, double x,
        PlayerPhysicsSession.Discontinuity event, boolean interpolating, boolean debugEnabled) {
        return new PlayerPhysicsSession.Frame(frame, Level.OVERWORLD, tick, event, interpolating, root(x), 0, 0, false,
            debugEnabled ? DEBUG_SELECTION : null);
    }

    private static PhysicsRenderRoot root(double x) {
        return new PhysicsRenderRoot(x, 0, 0, 0, 0, 0, 0, 0, 0, 1, RiderPose.NONE);
    }
}
