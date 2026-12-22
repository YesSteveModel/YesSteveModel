package com.elfmcys.ysm.natives.render;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.natives.render.GeometryBakeOptions.EffectBone;
import com.elfmcys.ysm.natives.render.NativeEffectExtractor.Batch;
import com.elfmcys.ysm.natives.render.NativeEffectExtractor.BodyMaterial;
import com.elfmcys.ysm.natives.render.NativeEffectExtractor.CullMode;
import com.elfmcys.ysm.natives.render.NativeEffectExtractor.MaskMaterial;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.CubeLegacyProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.CubesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoPropertiesProto;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import com.elfmcys.ysm.util.ProtoUtil;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class NativeEffectExtractorIntegrationTest {
    private static final GeometryBakeOptions STATIC = new GeometryBakeOptions(18, false, false, true);
    private static final MaskMaterial MATERIAL = new MaskMaterial(BodyMaterial.CUTOUT, 0.1f, false);
    private static final byte[] ROOT = {1};

    @Test
    void emptyBaseHasIndependentEmissiveCoverageAndCanBecomeADynamicSkin() throws IOException {
        var faces = List.of(quad(3));
        var skin = new GeometryBakeOptions(18, false, true, false);
        try (var plain = bake(STATIC, faces); var dynamic = bake(skin, faces);
            var emissive = bake(STATIC.withEffects(true, List.of()), faces); var bytes = emissive.serialize();
            var restored = NativeBakedModel.read(bytes, 1).bakedModel(); var state = NativeModelState.create();
            var fx = new NativeEffectExtractor(); var matrices = NativeBuffer.allocate(256, 64)) {
            matrices(matrices, 1);
            var pose = pose(1);
            pose[13] = 0x0fff;
            assertTrue(state.extract(plain, pose));
            assertEquals(0, state.getTotalVertexCount());
            assertTrue(fx.bloom(state, null));
            assertEquals(0, fx.vertexCount());

            for (var model : List.of(emissive, restored)) {
                assertTrue(state.extract(model, pose));
                assertEquals(0, state.getTotalVertexCount());
                assertTrue(fx.mask(state, matrices, -1, MATERIAL));
                assertEquals(0, fx.vertexCount());
                assertTrue(fx.bloom(state, null));
                assertEquals(4, fx.vertexCount(Batch.EXTRA_TWO_SIDED));
                checkBuiltin(fx, 1, 1, 1, 1);
                // The 4x1 base must leave the last column of a 7x3 emission map addressable.
                var v = vertices(fx);
                float u = 6.5f / 7, t = 1.5f / 3;
                assertTrue(v.getFloat(24) < u && u < v.getFloat(2 * 56 + 24));
                assertTrue(v.getFloat(28) < t && t < v.getFloat(2 * 56 + 28));
                assertTrue(fx.bloom(state, new float[] {2, 3, 4, 0}));
                assertEquals(0, fx.vertexCount());
                assertTrue(fx.bloom(state, new float[] {2, Float.MAX_VALUE, 0.25f, 64}));
                checkBuiltin(fx, 128, Float.MAX_VALUE, 16, 1);
            }

            assertTrue(state.extract(dynamic, pose));
            assertEquals(4, state.getTranslucentVertexCount());
            assertTrue(fx.mask(state, matrices, -1, MATERIAL));
            assertEquals(4, fx.vertexCount());
            assertEquals(1, vertices(fx).getInt(36));
            assertTrue(fx.bloom(state, null));
            assertEquals(0, fx.vertexCount());
            assertTrue(fx.bloom(state, new float[] {1, 2, 3, 2}));
            checkBuiltin(fx, 2, 4, 6, 0);
        }
    }

    @Test
    void transparentTargetAndDedicatedShellKeepTheirOwnCullingAndFrameStorage() throws IOException {
        try (var fx = new NativeEffectExtractor(); var flow = new NativeEffectExtractor()) {
            try (var state = NativeModelState.create();
                var model = bake(new GeometryBakeOptions(18, true, false, false).withEffects(false,
                    List.of(new EffectBone(0, 7, false, true))), List.of(box(3, false)));
                var shell = bake(STATIC.withEffects(false, List.of(new EffectBone(0, 0, true, true))),
                    List.of(box(0, false)))) {
                var pose = pose(1);
                for (var baked : List.of(model, shell)) {
                    assertTrue(state.extract(baked, pose));
                    assertEquals(0, state.getTotalVertexCount());
                    var batch = baked == model ? Batch.EXTRA_CULLING : Batch.EXTRA_TWO_SIDED;
                    for (var mode : CullMode.values()) {
                        assertTrue(fx.custom(state, ROOT, mode, false));
                        assertEquals(24, fx.vertexCount(batch));
                        assertEquals(24, fx.vertexCount());
                        var auto = baked == model ? CullMode.BACK : CullMode.NONE;
                        assertEquals(mode == CullMode.AUTO ? auto : mode, fx.cull(batch));
                        assertNull(fx.bounds());
                    }
                    assertTrue(flow.distortion(state, ROOT, CullMode.FRONT, new float[] {0}));
                    assertEquals(0, flow.vertexCount());
                    assertTrue(flow.distortion(state, ROOT, CullMode.FRONT, new float[] {2.5f}));
                    assertEquals(CullMode.FRONT, flow.cull(batch));
                    checkBuiltin(flow, 2.5f, 0, 0, 0);
                }
                pose[3] = -16000;
                pose[6] = -2;
                pose[12] = 0x332211;
                pose[13] = 0xff40;
                assertTrue(state.extract(shell, pose));
                assertTrue(fx.custom(state, ROOT, CullMode.AUTO, true));
                assertTrue(flow.distortion(state, ROOT, CullMode.AUTO, null));
                pose[9] = 1;
                assertTrue(state.extract(shell, pose));
            }
            assertEquals(40, fx.stride());
            assertEquals(24, fx.vertexCount());
            checkBounds(fx);
            checkBuiltin(flow, 1, 0, 0, 0);
            var v = vertices(fx);
            var other = vertices(flow);
            for (int i = 0; i < 24; i++) {
                assertEquals(v.slice(40 * i, 40), other.slice(56 * i, 40));
                assertEquals(0x40332211, v.getInt(40 * i + 32));
                assertEquals(0, v.getInt(40 * i + 36));
                assertEquals(1000 - 2 * X[INDICES[i]], v.getFloat(40 * i));
                assertEquals(-NORMALS[i / 4][0], v.getFloat(40 * i + 12), 0.00001f);
            }
        }
    }

    @Test
    void hideBasePreservesSeatAndChildButHiddenOrInvalidPosesCannotLeak() throws IOException {
        var options =
            STATIC.withEffects(true, List.of(new EffectBone(1, 0, true, true), new EffectBone(0, 255, false, true)));
        try (var model = bake(options, List.of(quad(0)), List.of(quad(1))); var state = NativeModelState.create();
            var fx = new NativeEffectExtractor(); var matrices = NativeBuffer.allocate(256, 64)) {
            matrices(matrices, 1);
            var pose = pose(2);
            pose[11] = 1;
            pose[14 + 3] = 16;
            var both = new byte[] {1, 1};
            assertTrue(state.extract(model, pose));
            assertArrayEquals(new short[] {0}, state.getLocatorBoneIndices().toShortArray());
            assertEquals(4, state.getTotalVertexCount());
            assertTrue(fx.mask(state, matrices, -1, MATERIAL));
            assertEquals(4, fx.vertexCount());
            assertEquals(255, vertices(fx).getInt(36));
            assertTrue(fx.custom(state, new byte[] {1, 0}, CullMode.AUTO, false));
            assertEquals(4, fx.vertexCount());
            assertEquals(0, vertices(fx).getInt(36));
            assertTrue(fx.distortion(state, new byte[] {0, 1}, CullMode.AUTO, new float[] {4, 2}));
            assertEquals(4, fx.vertexCount());
            checkBuiltin(fx, 2, 0, 0, 0);
            assertEquals(255, vertices(fx).getInt(36));
            assertTrue(fx.bloom(state, new float[] {0, 0, 0, 0, 0, 0, 0, -1}));
            assertEquals(4, fx.vertexCount());
            checkBuiltin(fx, 1, 1, 1, 1);
            assertEquals(255, vertices(fx).getInt(36));

            for (int field : new int[] {9, 10, 6, 3}) {
                pose[field] = field == 6 ? 0 : field == 3 ? Float.NaN : 1;
                assertTrue(state.extract(model, pose));
                assertTrue(fx.custom(state, both, CullMode.AUTO, true));
                assertEquals(field == 9 || field == 10 ? 4 : 0, fx.vertexCount());
                if (fx.vertexCount() == 0)
                    assertNull(fx.bounds());
                else
                    assertEquals(field == 9 ? 255 : 0, vertices(fx).getInt(36));
                assertEquals(field == 10 ? 1 : 0, state.getLocatorBoneIndices().size());
                assertTrue(fx.mask(state, matrices, -1, MATERIAL));
                assertEquals(field == 9 ? 4 : 0, fx.vertexCount());

                pose[field] = field == 6 ? 1 : 0;
                pose[4] += 32;
                assertTrue(state.extract(model, pose));
                assertTrue(fx.custom(state, both, CullMode.AUTO, true));
                assertEquals(8, fx.vertexCount());
                assertEquals(-1, vertices(fx).getFloat(0));
                assertEquals(pose[4] / 16, vertices(fx).getFloat(4 * 40 + 4));
                checkBounds(fx);
            }
            state.invalidate();
            assertFalse(fx.custom(state, both, CullMode.AUTO, true));
            assertEquals(0, fx.vertexCount());
        }
    }

    @ParameterizedTest
    @CsvSource({"1,1", "-1,1", "1,-1", "-1,-1"})
    void maskUsesProjectedWindingRealAlphaAndOnlySurvivingFaces(int boneX, int outerX) throws IOException {
        var faces = List.of(quad(1), box(0, false), quad(0), box(1, true));
        var options = STATIC.withEffects(false, List.of(new EffectBone(0, 7, false, true)));
        try (var model = bake(options, faces); var state = NativeModelState.create();
            var fx = new NativeEffectExtractor(); var matrices = NativeBuffer.allocate(256, 64)) {
            matrices(matrices, outerX);
            var pose = pose(1);
            pose[6] = boneX;
            pose[12] = 0x332211;
            pose[13] = 0xff40;
            assertTrue(state.extract(model, pose));
            assertTrue(fx.custom(state, ROOT, CullMode.AUTO, false));
            assertEquals(56, fx.vertexCount());
            assertEquals(CullMode.BACK, fx.cull(Batch.CUTOUT));
            assertEquals(CullMode.NONE, fx.cull(Batch.TRANSLUCENT));
            for (var type : BodyMaterial.values()) {
                var material = new MaskMaterial(type, 0.25f, type == BodyMaterial.TRANSLUCENT);
                assertTrue(fx.mask(state, matrices, 0x83ff80ff, material));
                assertEquals(material, fx.maskMaterial());
                assertEquals(40, fx.stride());
                assertEquals(16, fx.vertexCount());
                var v = vertices(fx);
                for (var batch : List.of(Batch.CUTOUT, Batch.CUTOUT_NO_CULLING, Batch.TRANSLUCENT,
                    Batch.TRANSLUCENT_CULLING)) {
                    assertEquals(4, fx.vertexCount(batch));
                    assertEquals(CullMode.NONE, fx.cull(batch));
                }
                for (int i = 0; i < 16; i++) {
                    assertEquals(i < 8 ? 0x83331111 : 0x21331111, v.getInt(40 * i + 32));
                    assertEquals(7, v.getInt(40 * i + 36));
                }
                assertEquals(boneX == outerX ? 1 : 0, v.getFloat(8));
                assertEquals(boneX == outerX ? 0 : 1, v.getFloat(12 * 40 + 8));
            }
            assertTrue(fx.mask(state, matrices, 0x00ffffff, MATERIAL));
            assertEquals(0, fx.vertexCount());
            assertTrue(fx.custom(state, ROOT, CullMode.AUTO, false));
            assertNull(fx.maskMaterial());
            matrices.nio().putFloat(0, Float.NaN);
            assertFalse(fx.mask(state, matrices, -1, MATERIAL));
            assertEquals(0, fx.vertexCount());
            assertNull(fx.maskMaterial());
            assertTrue(state.isValid());
        }
    }

    @Test
    void overlappingMaskUsesBakedBoneAndFaceOrderAcrossCompletionOrders() throws Exception {
        var faces = List.of(quad(2), quad(1));
        var options = STATIC.withEffects(false,
            List.of(new EffectBone(1, 7, false, false), new EffectBone(0, 255, false, false)));
        try (var model = bake(options, faces, faces); var matrices = NativeBuffer.allocate(256, 64);
            var fx = new NativeEffectExtractor(); var state = NativeModelState.create();
            var other = NativeModelState.create()) {
            matrices(matrices, 1);
            for (int bits : new int[] {3, 1, 2, 0, 3}) {
                var pose = pose(2);
                pose[13] = (bits & 1) == 0 ? 0xff00 : 0xffff;
                pose[27] = (bits & 2) == 0 ? 0xff00 : 0xffff;
                for (var order : List.of(List.of(state, other), List.of(other, state))) {
                    for (var target : order) {
                        var task = new FutureTask<>(() -> target.extract(model, target == state ? pose : pose(2)));
                        new Thread(task).start();
                        assertTrue(task.get(10, TimeUnit.SECONDS));
                    }
                    assertTrue(fx.mask(state, matrices, -1, MATERIAL));
                    assertEquals(Integer.bitCount(bits) * 8, fx.vertexCount());
                    if (bits == 0)
                        continue;
                    var v = vertices(fx);
                    for (int i = 0; i < fx.vertexCount(); i += 4) {
                        assertEquals(bits == 2 || i >= 8 ? 255 : 7, v.getInt(i * 40 + 36));
                        assertEquals(i % 8 == 0 ? 0.5f : 0.25f, v.getFloat(i * 40 + 24));
                    }
                }
            }
        }
    }

    private static void checkBuiltin(NativeEffectExtractor fx, float r, float g, float b, float a) {
        assertEquals(56, fx.stride());
        assertTrue(fx.vertexCount() > 0);
        var v = vertices(fx);
        for (int i = 0; i < fx.vertexCount(); i++) {
            int start = i * 56 + 40;
            assertArrayEquals(new float[] {r, g, b, a},
                new float[] {v.getFloat(start), v.getFloat(start + 4), v.getFloat(start + 8), v.getFloat(start + 12)});
        }
    }

    private static ByteBuffer vertices(NativeEffectExtractor fx) {
        assertEquals(fx.vertexCount() * fx.stride(), fx.vertices().size());
        return fx.vertices().nio().order(ByteOrder.nativeOrder());
    }

    private static void checkBounds(NativeEffectExtractor fx) {
        var bounds = fx.bounds();
        assertNotNull(bounds);
        var v = vertices(fx);
        for (int i = 0; i < fx.vertexCount(); i++) {
            var x = v.getFloat(i * 40);
            var y = v.getFloat(i * 40 + 4);
            var z = v.getFloat(i * 40 + 8);
            assertTrue(bounds.minX() <= x && x <= bounds.maxX());
            assertTrue(bounds.minY() <= y && y <= bounds.maxY());
            assertTrue(bounds.minZ() <= z && z <= bounds.maxZ());
        }
    }

    private static void matrices(NativeBuffer matrices, int x) {
        var v = matrices.nio().order(ByteOrder.nativeOrder());
        new Matrix4f().scaling(x, 1, 1).get(0, v);
        new Matrix4f().get(64, v);
        new Matrix4f().get(128, v);
        new Matrix3f().scaling(x, 1, 1).get(192, v);
    }

    private static float[] pose(int count) {
        var pose = new float[14 * count];
        for (int i = 0; i < pose.length; i += 14) {
            pose[i + 6] = pose[i + 7] = pose[i + 8] = 1;
            pose[i + 12] = 0xffffff;
            pose[i + 13] = 0xffff;
        }
        return pose;
    }

    @SafeVarargs
    private static NativeBakedModel bake(GeometryBakeOptions options, List<CubeLegacyProto>... bones)
        throws IOException {
        var model = GeoModelProto.newBuilder()
            .setProperties(GeoPropertiesProto.newBuilder().setTextureWidth(4).setTextureHeight(1).build());
        var cubes = CubesProto.newBuilder();
        // Child first keeps source order distinguishable from baked order.
        for (int i = bones.length - 1; i >= 0; --i) {
            var bone = BoneProto.newBuilder().setName(i == 0 ? "PassengerLocator" : "child").addPivot(0, 0, 0)
                .addRotate(0, 0, 0).setCubeCount(bones[i].size());
            if (i != 0)
                bone.setParent("PassengerLocator");
            model.addBones(bone.build());
            bones[i].forEach(cubes::addCubesLegacy);
        }
        model.setCubes(ByteBuffer.wrap(ProtoUtil.serializeToArray(cubes.build())));
        try (var data = ArrayBuffer.move(ProtoUtil.serializeToArray(model.build()));
            var pixels = NativeBuffer.allocate(16)) {
            pixels.nio().put(new byte[] {1, 2, 3, -1, 1, 2, 3, -128, 1, 2, 3, 96, 1, 2, 3, 0});
            return NativeBakedModel.bake(data, bones.length, pixels, 4, 1, options).bakedModel();
        }
    }

    private static CubeLegacyProto quad(int column) {
        return geometry(column, false, 1);
    }

    private static CubeLegacyProto box(int column, boolean inverted) {
        return geometry(column, inverted, 6);
    }

    private static final int[] X = {0, 1, 1, 0, 0, 1, 1, 0};
    private static final int[] INDICES = {4, 5, 6, 7, 3, 2, 1, 0, 1, 2, 6, 5, 4, 7, 3, 0, 7, 6, 2, 3, 0, 1, 5, 4};
    private static final int[][] NORMALS = {{0, 0, 1}, {0, 0, -1}, {1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}};

    private static CubeLegacyProto geometry(int column, boolean inverted, int count) {
        float u = column * 0.25f;
        var cube = CubeLegacyProto.newBuilder().setFaceCount(count)
            .addPos(0, 0, 0, 1, 0, 0, 1, 1, 0, 0, 1, 0, 0, 0, 1, 1, 0, 1, 1, 1, 1, 0, 1, 1)
            .addUv(u, 0, u + 0.25f, 0, u + 0.25f, 1, u, 1);
        int sign = inverted ? -1 : 1;
        for (int i = 0; i < count; i++) {
            var n = NORMALS[i];
            cube.addNormal(sign * n[0], sign * n[1], sign * n[2]).addUvIndices(0, 1, 2, 3);
            for (int j = 0; j < 4; j++)
                cube.addPosIndices(INDICES[i * 4 + (inverted ? 3 - j : j)]);
        }
        return cube.build();
    }
}
