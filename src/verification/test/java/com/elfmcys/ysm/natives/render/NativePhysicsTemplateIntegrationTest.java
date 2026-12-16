package com.elfmcys.ysm.natives.render;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.Result;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.Vec3;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import java.io.IOException;
import java.util.Arrays;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;

import static com.elfmcys.ysm.natives.render.NativePhysicsWorld.Action.*;
import static com.elfmcys.ysm.natives.render.PhysicsFixtures.identityPose;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class NativePhysicsTemplateIntegrationTest {
    private static NativePhysicsTemplate template(int count) throws IOException {
        try (var file = NativePhysicsTemplateIntegrationTest.class.getResourceAsStream("/format/physics-initial.bin");
            var bytes = ArrayBuffer.move(Objects.requireNonNull(file).readAllBytes())) {
            return (NativePhysicsTemplate)NativePhysicsBinding.create(bytes, 1, 3, 2, 1, 0, count, null,
                new String[] {"root", "child"});
        }
    }

    private static float[] initial() {
        return new float[] {-0.25f, 2, 0.125f, 0.25f, 1.5f};
    }

    @Test
    void badProtocolAndUnrepresentableConfigurationHaveDifferentFailureBoundaries() throws Exception {
        var mismatch = assertThrows(IllegalStateException.class, () -> template(4));
        assertTrue(mismatch.getMessage().contains("initial 4/5"), mismatch::getMessage);
        try (var template = template(5)) {
            assertThrowsExactly(IllegalStateException.class, () -> template.resolve(new float[4]));
            assertThrowsExactly(IllegalStateException.class,
                () -> template.validateInput(0, 0, 0, 0, 0, 0, 0, 1, new float[27]));
            var invalid = initial();
            invalid[1] = Float.MIN_VALUE;
            assertThrowsExactly(NativePhysicsTemplate.ConfigurationFailure.class, () -> template.resolve(invalid));
            try (var cancelled = template.resolve(initial())) {
                assertEquals(1, cancelled.readLayout().slotCount());
            }
            try (var retry = template.resolve(initial()); var world = NativePhysicsWorld.create(retry)) {
                assertEquals(Result.RESET, world.process(RESET, 0, 0, 0, 0, 0, 0, 0, 1, identityPose()).result());
            }
        }
    }

    @Test
    void registrationAndResolutionUseTheSameBakedSlotsWhileWorldsOutliveTheirInputs() throws Exception {
        var values = initial();
        try (var template = template(5); var asset = template.resolve(values);
            var world = NativePhysicsWorld.create(asset); var second = NativePhysicsWorld.create(asset)) {
            var before = template.readLayout();
            var after = asset.readLayout();
            values[0] = -0.1f;
            values[1] = 0.5f;
            values[2] = -0.375f;
            values[4] = 0.3f;
            try (var changed = template.resolve(values); var other = NativePhysicsWorld.create(changed)) {
                changed.close();
                asset.close();
                template.close();
                Arrays.fill(values, Float.NaN);
                for (var layout : new NativePhysicsBinding.Layout[] {before, after}) {
                    assertEquals(-1, layout.parent(0));
                    assertEquals(0, layout.parent(1));
                    assertEquals(new Vec3(1, 1, 0), layout.pivot(1));
                    assertEquals(1, layout.bodyBone(1));
                    assertEquals(-1, layout.bodyBone(2));
                    assertEquals(0, layout.immobileReferenceBone(1));
                    assertEquals(-1, layout.immobileReferenceBone(2));
                    assertEquals(1, layout.slotCount());
                    assertEquals(1, layout.boneIndex(0));
                }
                assertReset(world, before, 2, 0.125f, -0.25f, 1.5f);
                world.close();
                assertReset(other, after, 0.5f, -0.375f, -0.1f, 0.3f);
                assertReset(second, after, 2, 0.125f, -0.25f, 1.5f);
            }
        }
    }

    private static void assertReset(NativePhysicsWorld world, NativePhysicsBinding.Layout layout, float mass,
        float offset, float lower, float upper) {
        world.setDebugContactCapture(true);
        var pose = identityPose();
        var delta = world.process(RESET, 0, 0, 0, 0, 0, 0, 0, 1, pose);
        assertEquals(Result.RESET, delta.result());
        assertEquals(layout.boneIndex(0), delta.delta().boneIndex(0));
        var sample = world.readRecordingSnapshot();
        assertFalse(sample.contactsSampled());
        assertTrue(sample.hasGravityFactors());
        assertTrue(Float.isNaN(sample.gravityFactor(0)));
        assertTrue(Float.isNaN(sample.body(0).mass()));
        assertEquals(mass, sample.body(1).mass());
        assertEquals(offset, sample.body(0).py(), 1e-6);
        var joint = sample.joint(0);
        assertEquals(layout.hardLimitChild(0), joint.hardLimitChild());
        assertEquals(layout.hardLimitChild(1), sample.joint(1).hardLimitChild());
        assertEquals(2, joint.ax(), 1e-6);
        assertEquals(2, joint.ay(), 1e-6);
        assertEquals(0.5, joint.az(), 1e-6);
        assertEquals(joint.ax(), joint.bx(), 1e-6);
        assertEquals(joint.ay(), joint.by(), 1e-6);
        assertEquals(joint.az(), joint.bz(), 1e-6);
        assertTrue(joint.translationLocked());
        assertEquals(lower, joint.swingZMin());
        assertEquals(upper, joint.twistMax());
        assertTrue(Float.isNaN(joint.coneHalfAngle()));
        assertTrue(Float.isNaN(sample.joint(1).swingYMin()));
        assertEquals(Result.OK, world.process(ADVANCE, 1.0 / 60, 0, 0, 0, 0, 0, 0, 1, pose).result());
        var advanced = world.readDebugSnapshot();
        assertTrue(advanced.contactsSampled());
        assertFalse(advanced.hasGravityFactors());
        assertThrows(IllegalStateException.class, () -> advanced.gravityFactor(1));
        assertEquals(Result.RESET, world.process(RESET, 0, 0, 0, 0, 0, 0, 0, 1, pose).result());
        assertFalse(world.readDebugSnapshot().contactsSampled());
    }

    @Test
    void waitingAndHeldWorldReportTheSameFirstInvalidAttributeAndScale() throws Exception {
        try (var template = template(5); var asset = template.resolve(initial());
            var world = NativePhysicsWorld.create(asset)) {
            for (var action : new NativePhysicsWorld.Action[] {HOLD, REUSE}) {
                for (float scale : new float[] {1, 0, -1, Float.NaN, 0.125f, 0.01f, 1.001f, 16, 100}) {
                    var pose = identityPose();
                    pose[20] = scale;
                    var pending = template.validateInput(0, 0, 0, 0, 0, 0, 0, 1, pose);
                    var held = world.process(action, 0, 0, 0, 0, 0, 0, 0, 1, pose);
                    if (pending == null) {
                        assertEquals(Result.SKIPPED, held.result());
                    } else {
                        assertEquals(Result.INVALID_INPUT, held.result());
                        assertEquals("child", pending.boneName());
                        assertEquals(pending, world.lastInvalidInput());
                    }
                }
            }
        }
    }
}
