package com.elfmcys.ysm.natives.render;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.Body;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.Joint;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;

import static com.elfmcys.ysm.natives.render.NativePhysicsWorld.Action.*;
import static com.elfmcys.ysm.natives.render.NativePhysicsWorld.Result;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class NativePhysicsWorldIntegrationTest {
    @Test
    void worldsRetainBackingAndOnlyPublishCompleteSamples() throws IOException {
        var spec = fixtureBytes();
        var frames = identityPose();
        try (var input = ArrayBuffer.move(spec); var asset = NativePhysicsAsset.create(input, 1, 3, 2, 1);
            var world = NativePhysicsWorld.create(asset)) {
            asset.close();
            input.close();
            assertThrows(IllegalStateException.class, world::readDebugSnapshot);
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
                assertEquals(before.body(1), world.readDebugSnapshot().body(1));
            }
            frames[6] = 1;
            var first = step(world, ADVANCE, frames);
            assertEquals(Result.OK, first.result());
            assertNull(world.lastInvalidInput());
            var copy = new float[7];
            for (int i = 0; i < 7; ++i)
                copy[i] = first.delta().component(0, i);
            assertEquals(Result.OK, step(world, ADVANCE, frames).result());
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
    void visibilityAndZeroScaleRespectBoundAndUnboundBodies() throws IOException {
        var pose = identityPose();
        try (var input = ArrayBuffer.move(fixtureBytes()); var asset = NativePhysicsAsset.create(input, 1, 3, 2, 1);
            var world = NativePhysicsWorld.create(asset)) {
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
        try (var input = ArrayBuffer.move(fixtureBytes()); var asset = NativePhysicsAsset.create(input, 1, 3, 2, 1);
            var world = NativePhysicsWorld.create(asset)) {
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

    private byte[] fixtureBytes() throws IOException {
        try (var resource = getClass().getResourceAsStream("/format/physics-spec-v1.bin")) {
            return resource.readAllBytes();
        }
    }

    private static float[] identityPose() {
        var pose = new float[28];
        for (int i : new int[] {6, 7, 8, 20, 21, 22})
            pose[i] = 1;
        return pose;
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
