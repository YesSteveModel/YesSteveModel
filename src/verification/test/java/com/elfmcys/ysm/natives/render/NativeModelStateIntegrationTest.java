package com.elfmcys.ysm.natives.render;

import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.CubeLegacyProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.CubesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoPropertiesProto;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import com.elfmcys.ysm.util.ProtoUtil;
import java.nio.ByteBuffer;
import java.util.List;
import org.joml.Vector2f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class NativeModelStateIntegrationTest {
    @Test
    void releasesGeometryAfterReplacementDropsTheLastNativeReference() throws Exception {
        var source = quadModel();
        try (var modelData = ArrayBuffer.move(ProtoUtil.serializeToArray(source));
            var texture = NativeBuffer.allocate(16); var logs = new TraceTestScope();
            var state = NativeModelState.create()) {
            texture.nio().putLong(0, -1L).putLong(8, -1L);
            var trace = logs.client();
            var original = trace.context();
            var other = logs.startServer();
            other.set(TraceCategory.RESOURCE, true);
            trace.set(TraceCategory.RESOURCE, true);
            try (var ignored = StorageTrace.use(original);
                var anchor = NativeBakedModel.bake(modelData, 1, texture, 2, 2, false).bakedModel();
                var bytes = anchor.serialize();
                var backing = NativeBakedModel.read(bytes, 1, "retained-by-state").bakedModel()) {
                var attributes = new float[AnimatedGeoModel.BONE_ATTRIBUTE_COUNT];
                attributes[6] = 1;
                attributes[7] = 1;
                attributes[8] = 1;
                attributes[13] = 0xffff;
                assertTrue(state.extract(backing, attributes));
                backing.close();
                assertEquals(0, releases(logs));
                try (var otherCall = StorageTrace.use(other.context())) {
                    assertTrue(state.extract(anchor, attributes));
                }
                assertEquals(1, releases(logs));
                backing.close();
                assertEquals(1, releases(logs));
            }
        }
    }

    private static long releases(TraceTestScope logs) {
        return logs.events().stream().filter(event -> event.getLevel() == org.apache.logging.log4j.Level.INFO)
            .map(event -> event.getMessage().getFormattedMessage())
            .filter(line -> line.contains("origin=client geometry_physical_release resource=retained-by-state"))
            .count();
    }

    @Test
    void tryBakeRejectsMalformedJavaOwnedGeometry() {
        try (var modelData = ArrayBuffer.move(new byte[] {(byte)0xff}); var texture = NativeBuffer.allocate(4)) {
            assertFalse(NativeBakedModel.tryBake(modelData, texture, 1, 1,
                new GeometryBakeOptions(0, false, false, false)));
            var failure = assertThrows(RuntimeException.class,
                () -> NativeBakedModel.bake(modelData, 0, texture, 1, 1, false));
            assertTrue(failure.getMessage().contains("Invalid geometry protobuf"), failure::getMessage);
        }
    }

    @Test
    void bakeReportsMissingParentWithOriginalNames() throws Exception {
        var child = BoneProto.newBuilder().setName("wing🪽").setParent("missing-root").addPivot(0, 0, 0)
            .addRotate(0, 0, 0).build();
        var model = GeoModelProto.newBuilder().addBones(child).setProperties(properties())
            .setCubes(ByteBuffer.allocate(0)).build();
        try (var modelData = ArrayBuffer.move(ProtoUtil.serializeToArray(model));
            var texture = NativeBuffer.allocate(4)) {
            assertFalse(NativeBakedModel.tryBake(modelData, texture, 1, 1,
                new GeometryBakeOptions(0, false, false, false)));
            var failure = assertThrows(RuntimeException.class,
                () -> NativeBakedModel.bake(modelData, 1, texture, 1, 1, false));
            assertTrue(failure.getMessage().contains(child.name()), failure::getMessage);
            assertTrue(failure.getMessage().contains("missing parent \"missing-root\""), failure::getMessage);
        }
    }

    @Test
    void originVersionSwitchesForceCullingWithoutChangingUvQuantization() throws Exception {
        var model = quadModel(0.75f);
        try (var data = ArrayBuffer.move(ProtoUtil.serializeToArray(model)); var texture = NativeBuffer.allocate(16)) {
            texture.nio().putLong(0, -1L).putLong(8, -1L).put(3, (byte)128);
            var sorted = new GeometryBakeOptions(18, true, false, false);
            var legacy = new GeometryBakeOptions(17, true, false, false);
            assertTrue(NativeBakedModel.tryBake(model, texture, 2, 2, legacy));
            try (var current = NativeBakedModel.bake(data, 1, texture, 2, 2, sorted).bakedModel();
                var old = NativeBakedModel.bake(data, 1, texture, 2, 2, legacy).bakedModel()) {
                assertEquals(1, current.getBoneInfo(0, 1)[0].translucent().cubeCount());
                assertEquals(1, old.getBoneInfo(0, 1)[0].cutoutNoCulling().cubeCount());
                var uv = current.getCubeData(0, 2, 0, 1)[0].quads()[0].uv();
                assertEquals(new Vector2f(0.5f, 1.0f), uv[2]);
                assertArrayEquals(uv, old.getCubeData(0, 1, 0, 1)[0].quads()[0].uv());
            }
            texture.nio().putLong(0, 0).putLong(8, 0);
            var skin = new GeometryBakeOptions(17, true, true, true);
            try (var dynamic = NativeBakedModel.bake(data, 1, texture, 2, 2, skin).bakedModel()) {
                assertTrue(dynamic.getInfo().hasPbr());
                assertEquals(1, dynamic.getBoneInfo(0, 1)[0].translucent().cubeCount());
            }
        }
    }

    @Test
    void preservesIndependentCoverageAcrossJniAndValidatesEffectBoneOrder() throws Exception {
        var source = quadModel(1);
        var defaults = new GeometryBakeOptions(18, false, false, false);
        var shell = defaults.withEffects(false, List.of(new GeometryBakeOptions.EffectBone(0, 0, true, true)));
        var target = defaults.withEffects(false, List.of(new GeometryBakeOptions.EffectBone(0, 255, false, true)));
        var emission = defaults.withEffects(true, List.of());
        var dynamic = new GeometryBakeOptions(18, false, true, false).withEffects(true, target.effectBones());
        try (var input = ArrayBuffer.move(ProtoUtil.serializeToArray(source)); var texture = NativeBuffer.allocate(4)) {
            texture.nio().putInt(0, 0);
            var wrong = defaults.withEffects(false, List.of(new GeometryBakeOptions.EffectBone(1, 1, false, true)));
            assertFalse(NativeBakedModel.tryBake(source, texture, 1, 1, wrong));
            assertThrows(RuntimeException.class, () -> NativeBakedModel.bake(input, 1, texture, 1, 1, wrong));
            try (var empty = NativeBakedModel.bake(input, 1, texture, 1, 1, defaults).bakedModel();
                var skin = NativeBakedModel.bake(input, 1, texture, 1, 1, dynamic).bakedModel()) {
                assertEquals(4, skin.getBoneInfo(0, 1)[0].translucent().vertexCount());
                for (var options : List.of(emission, target, shell)) {
                    if (options == shell)
                        texture.nio().putInt(0, -1);
                    assertTrue(NativeBakedModel.tryBake(source, texture, 1, 1, options));
                    try (var model = NativeBakedModel.bake(input, 1, texture, 1, 1, options).bakedModel();
                        var serialized = model.serialize();
                        var restored = NativeBakedModel.read(serialized, 1).bakedModel()) {
                        assertTrue(model.storageBytes().backing() > empty.storageBytes().backing());
                        assertEquals(serialized.size(), restored.storageBytes().serialization());
                        assertEquals(empty.getBoneInfo(0, 1)[0], restored.getBoneInfo(0, 1)[0]);
                    }
                }
            }
        }
    }

    @Test
    void extractsQuadUv() throws Exception {
        var model = quadModel();
        try (var modelData = ArrayBuffer.allocate(model.getSerializedSize()); var texture = NativeBuffer.allocate(16)) {
            model.writeTo(ProtoUtil.sink(modelData));
            texture.nio().putLong(0, -1L).putLong(8, -1L);
            var baked = NativeBakedModel.bake(modelData, 1, texture, 2, 2, false);
            try (var directModel = baked.bakedModel(); var bakedData = directModel.serialize()) {
                var read = NativeBakedModel.read(bakedData, 1);
                try (var bakedModel = read.bakedModel()) {
                    var uv = bakedModel.getCubeData(0, 1, 0, 1)[0].quads()[0].uv();
                    assertArrayEquals(new Vector2f[] {new Vector2f(0, 0), new Vector2f(0.5f, 0),
                        new Vector2f(0.5f, 0.5f), new Vector2f(0, 0.5f)}, uv);
                    assertArrayEquals(baked.sortedBoneIndices(), read.sortedBoneIndices());
                    assertArrayEquals(new float[] {0, 0, 0, 1, 1, 0}, bakedModel.getBoneBounds(1));
                    assertArrayEquals(uv, directModel.getCubeData(0, 1, 0, 1)[0].quads()[0].uv());
                    assertEquals(bakedModel.getBoneInfo(0, 1)[0], directModel.getBoneInfo(0, 1)[0]);
                    assertEquals(new org.joml.Vector4f(0, 0, 0, 0),
                        directModel.getCubeData(0, 1, 0, 1)[0].quads()[0].tangent());
                }
            }
        }
    }

    @Test
    void extractsBorrowedViewsAndCountsWithNoRenderBones() throws Exception {
        var model = GeoModelProto
            .newBuilder().addBones(BoneProto.newBuilder().setName("root").addRotate(0).addRotate(0).addRotate(0)
                .addPivot(0).addPivot(0).addPivot(0).build())
            .setProperties(properties()).setCubes(ByteBuffer.allocate(0)).build();

        try (var modelData = ArrayBuffer.allocate(model.getSerializedSize()); var texture = NativeBuffer.allocate(4)) {
            model.writeTo(ProtoUtil.sink(modelData));
            var baked = NativeBakedModel.bake(modelData, 1, texture, 1, 1, false);
            try (var bakedModel = baked.bakedModel(); var state = NativeModelState.create()) {
                var attributes = new float[AnimatedGeoModel.BONE_ATTRIBUTE_COUNT];
                attributes[6] = 1;
                attributes[7] = 1;
                attributes[8] = 1;
                attributes[13] = 0xFFFF;

                assertTrue(state.extract(bakedModel, attributes));
                assertEquals(1, state.getBonePoses().getBoneCount());
                assertEquals(0, state.getRenderBoneIndices().capacity());
                assertTrue(state.getLocatorBoneIndices().isEmpty());
                assertEquals(0, state.getTotalVertexCount());
                assertEquals(0, state.getTranslucentVertexCount());

                state.close();
                assertFalse(state.isValid());
                assertNull(state.getBonePoses());
                assertNull(state.getRenderBoneIndices());
                assertThrows(IllegalStateException.class, state::get);
            }
        }
    }

    @Test
    void modelAndSerializedBytesHaveIndependentLifetimes() throws Exception {
        var model = quadModel();
        NativeBakedModel.ModelResult baked;
        try (var modelData = ArrayBuffer.allocate(model.getSerializedSize()); var texture = NativeBuffer.allocate(16)) {
            model.writeTo(ProtoUtil.sink(modelData));
            texture.nio().putLong(0, -1L).putLong(8, -1L);
            baked = NativeBakedModel.bake(modelData, 1, texture, 2, 2, false);
        }
        NativeStorage bytes;
        try (var direct = baked.bakedModel()) {
            assertEquals(1, direct.getInfo().boneCount());
            assertEquals(new Vector2f(0.5f, 0.5f), direct.getCubeData(0, 1, 0, 1)[0].quads()[0].uv()[2]);
            try (var disposable = direct.serialize()) {
                assertTrue(disposable.size() > 0);
            }
            assertEquals(1, direct.getInfo().boneCount());
            assertEquals(new Vector2f(0.5f, 0.5f), direct.getCubeData(0, 1, 0, 1)[0].quads()[0].uv()[2]);
            bytes = direct.serialize();
        }
        try (bytes; var restored = NativeBakedModel.read(bytes, 1).bakedModel()) {
            assertEquals(1, restored.getInfo().boneCount());
            assertEquals(new Vector2f(0.5f, 0.5f), restored.getCubeData(0, 1, 0, 1)[0].quads()[0].uv()[2]);
        }
        assertThrows(IllegalStateException.class, baked.bakedModel()::serialize);
        baked.bakedModel().close();
    }

    @Test
    void mappingDeliveryRejectsWrongBoneCount() throws Exception {
        var model = GeoModelProto.newBuilder()
            .addBones(BoneProto.newBuilder().setName("root").addPivot(0).addPivot(0).addPivot(0).addRotate(0)
                .addRotate(0).addRotate(0).build())
            .setProperties(properties()).setCubes(ByteBuffer.allocate(0)).build();
        try (var modelData = ArrayBuffer.allocate(model.getSerializedSize()); var texture = NativeBuffer.allocate(4)) {
            model.writeTo(ProtoUtil.sink(modelData));
            try (var direct = NativeBakedModel.bake(modelData, 1, texture, 1, 1, false).bakedModel();
                var bytes = direct.serialize()) {
                for (int count : new int[] {0, 2}) {
                    var failure = assertThrows(RuntimeException.class,
                        () -> NativeBakedModel.bake(modelData, count, texture, 1, 1, false));
                    assertTrue(failure.getMessage().contains("bone count mismatch"), failure::getMessage);
                    assertThrows(com.elfmcys.ysm.format.AssetLoadException.class,
                        () -> NativeBakedModel.read(bytes, count));
                }
                assertEquals(1, direct.getInfo().boneCount());
            }
        }
    }

    @Test
    void firstNonemptyCubeInfoMatchesKnownQuadOnFreshThread() throws Exception {
        // A fresh consumer thread makes first-use carrier growth independent of test order.
        var verification = new java.util.concurrent.FutureTask<Void>(() -> {
            var source = quadModel();
            try (var input = ArrayBuffer.move(ProtoUtil.serializeToArray(source));
                var texture = NativeBuffer.allocate(16)) {
                texture.nio().putLong(0, -1L).putLong(8, -1L);
                try (var model = NativeBakedModel.bake(input, 1, texture, 2, 2, false).bakedModel();
                    var state = NativeModelState.create()) {
                    var attributes = new float[AnimatedGeoModel.BONE_ATTRIBUTE_COUNT];
                    attributes[6] = attributes[7] = attributes[8] = 1;
                    attributes[13] = 0xFFFF;
                    assertTrue(state.extract(model, attributes));
                    var cubes = state.calculateRenderCubeInfo();
                    assertEquals(1, cubes.boneCount());
                    assertEquals(1, cubes.cubeCount());
                    assertEquals(1, cubes.getCutoutNoCullingCubeCount(0));
                    assertEquals(new NativeModelState.VertexRange(0, 4), cubes.getCutoutNoCulling(0, 0));
                }
            }
            return null;
        });
        new Thread(verification, "cube-info-first-use").start();
        verification.get(30, java.util.concurrent.TimeUnit.SECONDS);
    }

    @Test
    void emptyModelIsDirectlyUsable() throws Exception {
        var source = GeoModelProto.newBuilder().setProperties(properties()).setCubes(ByteBuffer.allocate(0)).build();
        try (var input = ArrayBuffer.move(ProtoUtil.serializeToArray(source)); var texture = NativeBuffer.allocate(4);
            var model = NativeBakedModel.bake(input, 0, texture, 1, 1, false).bakedModel()) {
            assertEquals(0, model.getInfo().boneCount());
            assertArrayEquals(new float[0], model.getBoneBounds(0));
            try (var state = NativeModelState.create()) {
                assertTrue(state.extract(model, new float[0]));
                assertEquals(0, state.getTotalVertexCount());
            }
        }
    }

    private static GeoModelProto quadModel() throws java.io.IOException {
        return quadModel(0.5f);
    }

    private static GeoModelProto quadModel(float maxUv) throws java.io.IOException {
        var cube = CubeLegacyProto.newBuilder().setFaceCount(1).addPos(0).addPos(0).addPos(0).addPos(1).addPos(0)
            .addPos(0).addPos(1).addPos(1).addPos(0).addPos(0).addPos(1).addPos(0).addPosIndices(0).addPosIndices(1)
            .addPosIndices(2).addPosIndices(3).addUv(0).addUv(0).addUv(maxUv).addUv(0).addUv(maxUv).addUv(maxUv)
            .addUv(0).addUv(maxUv).addUvIndices(0).addUvIndices(1).addUvIndices(2).addUvIndices(3).addNormal(0)
            .addNormal(0).addNormal(1).build();
        var cubes = CubesProto.newBuilder().addCubesLegacy(cube).build();
        return GeoModelProto.newBuilder()
            .addBones(BoneProto.newBuilder().setName("root").addPivot(0).addPivot(0).addPivot(0).addRotate(0)
                .addRotate(0).addRotate(0).setCubeCount(1).build())
            .setProperties(properties()).setCubes(ByteBuffer.wrap(ProtoUtil.serializeToArray(cubes))).build();
    }

    private static GeoPropertiesProto properties() {
        return GeoPropertiesProto.newBuilder().setTextureHeight(0).setTextureWidth(0).build();
    }
}
