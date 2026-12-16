package com.elfmcys.ysm.natives.render;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.client.physics.debug.PhysicsObservation.Delta;
import com.elfmcys.ysm.client.physics.debug.PhysicsObservation.Pose;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoBone;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoBone;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.Quat;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.Vec3;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.CubeLegacyProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.CubesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoPropertiesProto;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import com.elfmcys.ysm.util.ProtoUtil;
import java.nio.ByteBuffer;
import java.util.Arrays;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class PhysicsObservationExtractTest {
    private static final float RIGHT_ANGLE = (float)(Math.PI / 2);
    private static final float HALF_SINE = (float)Math.sqrt(0.5);

    @Test
    void detachedInputsMatchTheSameExtractionAcrossVisibilityChangesAndReset() throws Exception {
        var model = geometry();
        try (var data = ArrayBuffer.move(ProtoUtil.serializeToArray(model));
            var texture = NativeBuffer.allocate(16);
            var state = NativeModelState.create()) {
            texture.nio().putLong(0, -1L).putLong(8, -1L);
            var baked = NativeBakedModel.bake(data, 2, texture, 2, 2, false);
            try (var geometry = baked.bakedModel()) {
                assertArrayEquals(new short[] {1, 0}, baked.sortedBoneIndices());
                var attributes = new float[2 * AnimatedGeoModel.BONE_ATTRIBUTE_COUNT];
                var root = new AnimatedGeoBone(new GeoBone(model.bones().get(1), null), attributes, 0);
                AnimatedGeoBone.initializeAttributes(new GeoBone(model.bones().get(0), null), attributes, 1);
                var delta = new BonePhysicsDelta(new short[] {0});
                delta.values[5] = delta.values[6] = HALF_SINE;

                var first = capture(state, geometry, attributes, delta, 0, 1);
                first.checkPoint(state, 1, 0.10f, 0, 0, 0, 0.10f, 0);
                root.setRotationZ(RIGHT_ANGLE);
                delta.values[5] = 0;
                delta.values[3] = HALF_SINE;
                // Qx followed by Rz sends +Y to +Z. Reversing them would send it to -X.
                var turned = capture(state, geometry, attributes, delta, 0, 1);
                turned.checkPoint(state, 0, 0, 1, 0, 0, 0, 1);

                root.setPosition(-2, 4, -8);
                root.setScale(2, 3, 4);
                root.setHidden(true, false);
                delta.values[0] = 0.0625f;
                delta.values[1] = -0.125f;
                delta.values[2] = 0.25f;
                var scaled = capture(state, geometry, attributes, delta, 1);
                assertTrue(scaled.pose.cubesHidden(0));
                assertFalse(scaled.pose.childrenHidden(0));
                assertEquals(new Vec3(0.125f, 0.25f, -0.5f), scaled.pose.translation(0));
                assertEquals(new Vec3(0.0625f, -0.125f, 0.25f), scaled.delta.translation(0));
                // The unbound child's own Z rotation moves this point to X=0.08 before its parent scales X by 2.
                scaled.checkPoint(state, 1, 0.10f, 0.02f, 0, 0.1875f, 0.285f, -0.25f);

                root.setHidden(false, true);
                var hidden = capture(state, geometry, attributes, delta, 0);
                assertFalse(hidden.pose.cubesHidden(0));
                assertTrue(hidden.pose.childrenHidden(0));
                hidden.checkPoint(state, 0, 0, 0.10f, 0, 0.1875f, 0.125f, 0.05f);
                root.setHidden(false, false);
                root.setScale(1, 0, 1);
                var skipped = capture(state, geometry, attributes, delta);
                assertEquals(new Vec3(1, 0, 1), skipped.pose.scale(0));

                AnimatedGeoBone.initializeAttributes(root.getBoneData(), attributes, 0);
                Arrays.fill(delta.values, 0);
                delta.values[6] = 1;
                var reset = capture(state, geometry, attributes, delta, 0, 1);
                reset.checkPoint(state, 1, 0.10f, 0.02f, 0, 0.08f, 0, 0);
                // Separate Euler order from the order of animation and physical rotations.
                root.setRotation(RIGHT_ANGLE, 0, RIGHT_ANGLE);
                var euler = capture(state, geometry, attributes, delta, 0, 1);
                euler.checkPoint(state, 0, 0, 1, 0, 0, 0, 1);
                assertEquals(new Quat(0, 0, HALF_SINE, HALF_SINE), first.delta.rotation(0));
                assertTrue(scaled.pose.cubesHidden(0));
                assertEquals(new Vec3(2, 3, 4), scaled.pose.scale(0));
                assertEquals(new Vec3(0.0625f, -0.125f, 0.25f), scaled.delta.translation(0));
            }
        }
    }

    private static Inputs capture(NativeModelState state, NativeBakedModel geometry, float[] attributes,
        BonePhysicsDelta delta, int... visible) {
        var inputs = new Inputs(new Pose(attributes), new Delta(delta));
        assertTrue(state.extract(geometry, attributes, delta));
        assertEquals(2, inputs.pose.size());
        assertEquals(1, inputs.delta.size());
        var indices = state.getRenderBoneIndices();
        assertEquals(visible.length, indices.remaining());
        for (int i = 0; i < visible.length; i++)
            assertEquals(visible[i], indices.get(i));
        return inputs;
    }

    private record Inputs(Pose pose, Delta delta) {
        void checkPoint(NativeModelState state, int bone, float x, float y, float z, float ex, float ey, float ez) {
            var actual = state.getBonePoses().getPose(bone, new Matrix4f());
            var t = pose.translation(0);
            var d = delta.translation(0);
            var scale = pose.scale(0);
            var recorded = new Matrix4f().translate(t.x() + d.x(), t.y() + d.y(), t.z() + d.z())
                .rotate(rotation(pose.rotation(0))).rotate(rotation(delta.rotation(0)))
                .scale(scale.x(), scale.y(), scale.z());
            if (bone == 1)
                recorded.translate(0.10f, 0, 0).rotate(rotation(pose.rotation(1))).translate(-0.10f, 0, 0);
            for (var transform : new Matrix4f[] {actual, recorded}) {
                var point = transform.transformPosition(new Vector3f(x, y, z));
                assertEquals(ex, point.x, 1e-6f);
                assertEquals(ey, point.y, 1e-6f);
                assertEquals(ez, point.z, 1e-6f);
            }
        }

        private static Quaternionf rotation(Quat q) {
            return new Quaternionf(q.x(), q.y(), q.z(), q.w());
        }
    }

    private static GeoModelProto geometry() throws java.io.IOException {
        var quad = CubeLegacyProto.newBuilder().setFaceCount(1)
            .addPos(0, 0, 0, 1, 0, 0, 1, 1, 0, 0, 1, 0).addPosIndices(0, 1, 2, 3)
            .addUv(0, 0, 0.5f, 0, 0.5f, 0.5f, 0, 0.5f).addUvIndices(0, 1, 2, 3).addNormal(0, 0, 1).build();
        var cubes = CubesProto.newBuilder().addCubesLegacy(quad).addCubesLegacy(quad).build();
        return GeoModelProto.newBuilder()
            .addBones(BoneProto.newBuilder().setName("tip").setParent("root").addPivot(1.6f, 0, 0)
                .addRotate(0, 0, RIGHT_ANGLE).setCubeCount(1).build())
            .addBones(BoneProto.newBuilder().setName("root").addPivot(0, 0, 0).addRotate(0, 0, 0)
                .setCubeCount(1).build())
            .setProperties(GeoPropertiesProto.newBuilder().setTextureHeight(2).setTextureWidth(2).build())
            .setCubes(ByteBuffer.wrap(ProtoUtil.serializeToArray(cubes))).build();
    }
}
