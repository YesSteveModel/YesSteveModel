package com.elfmcys.ysm.natives.render;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.ArrayStorage;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.Body;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.ConstraintDisableReason;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.Joint;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.Vec3;
import com.elfmcys.ysm.proto.baked.physics.CompiledBoneProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledPhysicsSpecProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledQuatProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledVec3Proto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;

import static com.elfmcys.ysm.natives.render.NativePhysicsWorld.Action.*;
import static com.elfmcys.ysm.natives.render.NativePhysicsWorld.Result;
import static com.elfmcys.ysm.natives.render.PhysicsFixtures.asset;
import static com.elfmcys.ysm.natives.render.PhysicsFixtures.identityPose;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class NativePhysicsWorldIntegrationTest {
    @Test
    void assetRejectionIdentifiesOutOfOrderParent() {
        var zero = CompiledVec3Proto.newBuilder().build();
        var bone = CompiledBoneProto.newBuilder().setParentIndex(1).setGeomPivotPx(zero).setBindPosM(zero)
            .setBindRotQuat(CompiledQuatProto.newBuilder().setW(1).build()).setRequiresUniformScale(true).build();
        var spec = CompiledPhysicsSpecProto.newBuilder().setDynamicBoneCount(0).setGravity(zero).addBones(bone).build();
        var failure = assertThrows(IllegalStateException.class, () -> asset(spec));
        assertTrue(failure.getMessage().contains("bone[0]"), failure::getMessage);
        assertTrue(failure.getMessage().contains("parent index 1"), failure::getMessage);
    }

    @Test
    void worldsRetainBackingAndOnlyPublishCompleteSamples() throws IOException {
        var frames = identityPose();
        try (var input = PhysicsFixtures.goldenInput(); var asset = NativePhysicsAsset.create(input, 1, 3, 2, 1, 0);
            var world = NativePhysicsWorld.create(asset)) {
            asset.close();
            input.close();
            var disabled = assertThrows(IllegalStateException.class, world::readDebugSnapshot);
            assertTrue(disabled.getMessage().contains("setDebugContactCapture(true)"));
            world.setDebugContactCapture(true);
            var initial = step(world, RESET, frames);
            assertEquals(Result.RESET, initial.result());
            assertEquals(1, initial.delta().boneIndex(0));
            assertEquals(1, initial.delta().component(0, 6));
            var before = world.readDebugSnapshot();
            assertEquals(3, before.bodyCount());
            assertEquals(2, before.jointCount());
            assertEquals(1, before.distanceJointCount());
            assertEquals(1, before.distanceJoint(0).bodyA());
            assertEquals(2, before.distanceJoint(0).bodyB());
            assertEquals(0.5f, before.distanceJoint(0).minDistance(), 1e-6f);
            assertEquals(2.0f, before.distanceJoint(0).maxDistance(), 1e-6f);
            assertTrue(before.distanceJoint(0).enabled());
            assertEquals(0, before.joint(0).bodyA());
            assertEquals(2, before.joint(1).bodyB());
            assertEquals(0.25f, before.body(1).radiusOrX());
            for (var action : new NativePhysicsWorld.Action[] {HOLD, REUSE}) {
                var skipped = step(world, action, frames);
                assertEquals(Result.SKIPPED, skipped.result());
                assertNull(skipped.delta());
            }
            frames[6] = Float.NaN;
            for (var action : NativePhysicsWorld.Action.values()) {
                var invalid = step(world, action, frames);
                assertEquals(Result.INVALID_INPUT, invalid.result());
                assertNull(invalid.delta());
                assertNotNull(world.lastInvalidInput());
                assertEquals(NativePhysicsWorld.InvalidInputReason.NON_FINITE_ATTRIBUTE,
                    world.lastInvalidInput().reason());
                assertEquals(0, world.lastInvalidInput().boneSlot());
            }
            frames[6] = 1;
            assertEquals(Result.RESET, sample(world, RESET, frames, new float[0]).result());
            var first = step(world, ADVANCE, frames);
            assertEquals(Result.OK, first.result());
            assertNull(world.lastInvalidInput());
            var copy = new float[7];
            for (int i = 0; i < 7; ++i)
                copy[i] = first.delta().component(0, i);
            assertEquals(Result.OK, step(world, ADVANCE, frames).result());
            var borrowed = world.processBorrowed(ADVANCE, .05, 1, 0, 0, 0, 0, 0, 1, frames, null);
            assertEquals(Result.OK, borrowed.result());
            assertNotSame(first.delta(), borrowed.delta());
            assertEquals(Result.OK, world.processBorrowed(ADVANCE, .05, 2, 0, 0, 0, 0, 0, 1, frames, null).result());
            for (int i = 0; i < 7; ++i)
                assertEquals(copy[i], first.delta().component(0, i));
            assertNotEquals(before.body(1), world.readDebugSnapshot().body(1));
            world.setDebugContactCapture(false);
            assertThrows(IllegalStateException.class, world::readDebugSnapshot);
            world.close();
            assertThrows(IllegalStateException.class, world::readDebugSnapshot);
        }
    }

    @Test
    void snapshotsReflectTheSubmittedSlotsAndKeepIndependentWorlds() throws IOException {
        var pose = identityPose();
        var values = new float[] {60, -80, 0, 1, 2, 0.25f, 0.125f, 0.5f, 0.75f, 0.2f, 0.3f, 1, 0, 0.4f, 10, 11, 12, 13,
            1, 0.15f, 0.3f, 0.75f, 3, 0.96f};
        try (var input = slotFixture(); var asset = slotAsset(input, values.length);
            var world = NativePhysicsWorld.create(asset); var other = NativePhysicsWorld.create(asset)) {
            world.setDebugContactCapture(true);
            other.setDebugContactCapture(true);
            assertEquals(Result.RESET, sample(world, RESET, pose, values).result());
            var initial = world.readDebugSnapshot();
            assertFalse(initial.contactsSampled());
            assertEquals(new Vec3(60, -80, 0), initial.gravity());
            assertEquals(PhysicsDebugSnapshot.DisableReason.AUTHOR, initial.body(3).disableReason());
            var body = initial.body(1);
            assertTrue(body.active());
            assertEquals(2, body.gravityScale());
            assertEquals(0.25f, body.gravityFalloff());
            assertEquals(0.125f, body.immobile());
            assertEquals(0.5f, body.friction());
            assertEquals(0.75f, body.restitution());
            assertEquals(0.2f, body.linearDecayRate());
            assertEquals(0.3f, body.angularDecayRate());
            var joint = initial.joint(0);
            assertTrue(joint.active());
            assertTrue(joint.enabled());
            assertEquals(PhysicsTargetPose.REST_POSE, joint.targetPose());
            assertEquals(new Vec3(0, 0, 0), joint.targetPosition());
            assertEquals(new PhysicsDebugSnapshot.Quat(0, 0, 0, 1), joint.targetRotation());
            assertEquals(new Vec3(1, 10, 3), joint.linearSpringP1());
            assertEquals(new Vec3(0, 4, 11), joint.linearSpringP2());
            assertEquals(new Vec3(12, 6, 7), joint.angularSpringP1());
            assertEquals(new Vec3(0, 13, 0), joint.angularSpringP2());
            assertEquals(ConstraintDisableReason.AUTHOR, initial.joint(1).disableReason());
            assertEquals(0.4f, initial.joint(1).coneHalfAngle());
            assertTrue(Float.isNaN(initial.joint(1).targetPosition().x()));
            var edge = initial.distanceJoint(0);
            assertTrue(edge.active());
            assertTrue(edge.enabled());
            assertEquals(0.15f, edge.minDistance());
            assertEquals(0.3f, edge.maxDistance());
            assertEquals(3, edge.springP1());
            assertEquals(0.96f, edge.springP2());
            assertEquals(ConstraintDisableReason.AUTHOR, initial.distanceJoint(1).disableReason());
            assertEquals(0.5f, initial.distanceJoint(1).minDistance());
            assertEquals(0.75f, initial.distanceJoint(1).maxDistance());

            values[0] = values[3] = values[11] = 0;
            values[23] = 0.2f;
            assertEquals(Result.RESET, sample(other, RESET, pose, values).result());
            var stopped = other.readDebugSnapshot();
            assertEquals(new Vec3(0, -80, 0), stopped.gravity());
            assertFalse(stopped.body(1).active());
            assertEquals(ConstraintDisableReason.AUTHOR, stopped.joint(0).disableReason());
            assertEquals(ConstraintDisableReason.ENDPOINT, stopped.distanceJoint(0).disableReason());
            assertEquals(0.2f, stopped.distanceJoint(0).springP2());
            assertEquals(Result.SKIPPED, step(world, REUSE, pose).result());
            assertEquals(initial.gravity(), world.readDebugSnapshot().gravity());
            assertEquals(edge, world.readDebugSnapshot().distanceJoint(0));

            values[3] = values[11] = values[12] = 1;
            values[18] = 0;
            assertEquals(Result.OK, sample(world, ADVANCE, pose, values).result());
            var advanced = world.readDebugSnapshot();
            assertTrue(advanced.contactsSampled());
            assertEquals(PhysicsTargetPose.ANIMATION, advanced.joint(0).targetPose());
            assertEquals(ConstraintDisableReason.AUTHOR, advanced.distanceJoint(0).disableReason());
            assertEquals(0.2f, advanced.distanceJoint(0).springP2());
            assertEquals(0.96f, edge.springP2());
        }
    }

    @Test
    void recordingReportsOnlyTheUndampedFactorOfTheCurrentParticipatingBodies() throws IOException {
        var pose = identityPose();
        var values = new float[] {0, -10, 0, 1, 2, 0.25f, 0.125f, 0.5f, 0.75f, 0.2f, 0.3f, 1, 0, 0.4f, 10, 11,
            12, 13, 1, 0.15f, 0.3f, 0.75f, 3, 0.96f};
        try (var input = slotFixture(); var asset = slotAsset(input, values.length);
            var world = NativePhysicsWorld.create(asset)) {
            world.setDebugContactCapture(true);
            assertEquals(Result.RESET, sample(world, RESET, pose, values).result());
            var initial = world.readRecordingSnapshot();
            assertTrue(Float.isNaN(initial.gravityFactor(0)));
            assertEquals(1.5f, initial.gravityFactor(1));
            assertTrue(Float.isNaN(initial.gravityFactor(3)));
            pose[16] = (float)(Math.PI / 2);
            assertEquals(Result.OK, sample(world, ADVANCE, pose, values).result());
            assertEquals(2, world.readRecordingSnapshot().gravityFactor(1), 1e-6);
            values[1] = 0;
            assertEquals(Result.OK, sample(world, ADVANCE, pose, values).result());
            assertEquals(0, world.readRecordingSnapshot().gravityFactor(1));
            values[3] = 0;
            assertEquals(Result.OK, sample(world, ADVANCE, pose, values).result());
            assertTrue(Float.isNaN(world.readRecordingSnapshot().gravityFactor(1)));
            values[0] = 10;
            values[3] = 1;
            values[4] = 3;
            values[5] = 0.5f;
            values[9] = 2;
            assertEquals(Result.OK, world.process(ADVANCE, 0.05, 0, 0, 0, 0, 0, 0, 1, pose, values).result());
            var resumed = world.readRecordingSnapshot();
            assertEquals(1.5, resumed.gravityFactor(1), 1e-6);
            pose[16] = Float.NaN;
            assertEquals(Result.INVALID_INPUT, sample(world, ADVANCE, pose, values).result());
            assertEquals(1.5f, initial.gravityFactor(1));
            pose[16] = 0;
            assertEquals(Result.RESET, sample(world, RESET, pose, values).result());
            assertEquals(3, world.readRecordingSnapshot().gravityFactor(1));
        }
    }

    @Test
    void batchLengthMismatchFailsTheCallWhileScaledOverflowInvalidatesTheSample() throws IOException {
        try (var input = slotFixture()) {
            var failure = assertThrows(IllegalStateException.class, () -> slotAsset(input, 23));
            assertTrue(failure.getMessage().contains("parameters 23/24"), failure::getMessage);
            try (var asset = slotAsset(input, 24); var world = NativePhysicsWorld.create(asset)) {
                var pose = identityPose();
                var values =
                    new float[] {0, -10, 0, 1, 1, 0, 0, 0, 0, 0, 0, 1, 0, 1, 0, 0, 0, 0, 1, 0.2f, 0.3f, 0.5f, 3, 0.75f};
                for (int length : new int[] {0, 23, 25})
                    assertThrows(IllegalStateException.class, () -> sample(world, RESET, pose, new float[length]));
                assertThrows(IllegalStateException.class, () -> step(world, RESET, pose));
                assertEquals(Result.RESET, sample(world, RESET, pose, values).result());
                for (var action : new NativePhysicsWorld.Action[] {HOLD, REUSE}) {
                    assertThrows(IllegalStateException.class, () -> sample(world, action, pose, values));
                    assertEquals(Result.SKIPPED, sample(world, action, pose, new float[0]).result());
                }
                assertThrows(IllegalStateException.class, () -> step(world, ADVANCE, pose));
                values[4] = Float.MAX_VALUE;
                var invalid = sample(world, ADVANCE, pose, values);
                assertEquals(Result.INVALID_INPUT, invalid.result());
                assertNull(invalid.delta());
                assertEquals(NativePhysicsWorld.InvalidInputReason.NON_FINITE_PARAMETER,
                    world.lastInvalidInput().reason());
                assertEquals(-1, world.lastInvalidInput().boneSlot());
                values[4] = 1;
                assertEquals(Result.RESET, sample(world, RESET, pose, values).result());
                assertNull(world.lastInvalidInput());
            }
        }
    }

    private static NativePhysicsAsset slotAsset(ArrayBuffer input, int parameters) {
        return NativePhysicsAsset.create(input, 1, 4, 2, 2, parameters);
    }

    private ArrayStorage slotFixture() throws IOException {
        try (var resource = getClass().getResourceAsStream("/format/physics-slots.bin")) {
            var spec = CompiledPhysicsSpecProto.parseFrom(resource.readAllBytes());
            assertEquals(24, spec.slots().size());
            return ArrayBuffer.move(spec.toByteArray());
        }
    }

    private static NativePhysicsWorld.Sample sample(NativePhysicsWorld world, NativePhysicsWorld.Action action,
        float[] frames, float[] parameters) {
        return world.process(action, 1.0 / 60, 0, 0, 0, 0, 0, 0, 1, frames, parameters);
    }

    @Test
    void visibilityAndZeroScaleRespectBoundAndUnboundBodies() throws IOException {
        var pose = identityPose();
        try (var asset = asset(); var world = NativePhysicsWorld.create(asset)) {
            world.setDebugContactCapture(true);
            assertEquals(Result.RESET, step(world, RESET, pose).result());
            pose[3] = -16;
            pose[9] = 1;
            assertEquals(Result.OK, step(world, ADVANCE, pose).result());
            assertPosition(world.readDebugSnapshot().body(0), 3, 0, 0);

            pose[3] = -32;
            pose[9] = 0;
            pose[10] = 1;
            assertEquals(Result.OK, step(world, ADVANCE, pose).result());
            assertPosition(world.readDebugSnapshot().body(0), 4, 0, 0);

            pose[3] = -48;
            pose[9] = pose[10] = 1;
            var hidden = step(world, ADVANCE, pose);
            assertEquals(Result.OK, hidden.result());
            assertNotEquals(0F, hidden.delta().component(0, 1),
                "The hidden child opted out of visibility-based deactivation");
            var before = world.readDebugSnapshot();
            assertEquals(PhysicsDebugSnapshot.DisableReason.HIDDEN, before.body(0).disableReason());
            assertPosition(before.body(0), 5, 0, 0);

            pose[7] = 0;
            var stopped = step(world, ADVANCE, pose);
            assertEquals(Result.OK, stopped.result());
            assertEquals(1, stopped.delta().boneIndex(0));
            for (int component = 0; component < 7; ++component) {
                assertEquals(component == 6 ? 1F : 0F, stopped.delta().component(0, component));
            }
            var after = world.readDebugSnapshot();
            assertEquals(PhysicsDebugSnapshot.DisableReason.ZERO_SCALE, after.body(0).disableReason());
            assertEquals(0F, after.body(0).scale());
            assertFalse(after.joint(0).enabled());
            assertFalse(after.distanceJoint(0).enabled());
            assertEquals(before.bodyCount(), after.bodyCount());
            assertEquals(before.jointCount(), after.jointCount());
            assertNotEquals(before.body(2), after.body(2), "The unbound body still advances");
        }
    }

    @Test
    void resetPublishesUnequalEndpointScalesInModelSpace() throws IOException {
        var pose = identityPose();
        try (var asset = asset(); var world = NativePhysicsWorld.create(asset)) {
            world.setDebugContactCapture(true);
            for (float scale : new float[] {0.01F, 100F}) {
                pose[6] = pose[7] = pose[8] = scale;
                assertEquals(Result.RESET, step(world, RESET, pose).result());
                assertEquals(0.25F * scale, world.readDebugSnapshot().body(1).radiusOrX(), 1e-6F);
            }

            // The child inherits the root scale before applying its own local scale.
            pose[6] = pose[7] = pose[8] = 2;
            pose[20] = pose[21] = pose[22] = 0.25F;
            assertEquals(Result.RESET, step(world, RESET, pose).result());
            var snapshot = world.readDebugSnapshot();
            assertPosition(snapshot.body(0), 3, 0, 0);
            assertPosition(snapshot.body(1), 1, 2.25F, 0);
            assertPosition(snapshot.body(2), 0.5F, 0, 0.25F);
            assertEquals(0.125F, snapshot.body(1).radiusOrX());
            assertEquals(0.375F, snapshot.body(1).y());
            assertEquals(0.25F, snapshot.body(2).radiusOrX());
            assertAnchors(snapshot.joint(0), 3, 4, 1, 1.5F, 2.5F, 0.25F);
            assertAnchors(snapshot.joint(1), 1, 2, 0, 1, 1, 0);
        }
    }

    private static void assertPosition(Body body, float x, float y, float z) {
        assertArrayEquals(new float[] {x, y, z}, new float[] {body.px(), body.py(), body.pz()}, 1e-6F);
    }

    private static void assertAnchors(Joint joint, float ax, float ay, float az, float bx, float by, float bz) {
        assertArrayEquals(new float[] {ax, ay, az, bx, by, bz},
            new float[] {joint.ax(), joint.ay(), joint.az(), joint.bx(), joint.by(), joint.bz()}, 1e-6F);
    }

    private static NativePhysicsWorld.Sample step(NativePhysicsWorld world, NativePhysicsWorld.Action action,
        float[] frames) {
        return world.process(action, 1.0 / 60, 1_000_000, 0, -1_000_000, 0, 0, 0, 1, frames);
    }
}
