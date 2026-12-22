package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.client.model.locator.VehicleLocator;
import com.elfmcys.ysm.format.schema.baked.model.BakedModelWriter;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.ModelHashing;
import com.elfmcys.ysm.natives.render.GeometryBakeOptions;
import com.elfmcys.ysm.natives.render.GeometryBakeOptions.EffectBone;
import com.elfmcys.ysm.natives.render.NativeBakedModel;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoPropertiesProto;
import com.elfmcys.ysm.testutil.DerivedStorageTestScope;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import com.elfmcys.ysm.util.ProtoUtil;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class GeometryEffectCacheTest {
    private static final Hash256 CONTAINER = new Hash256(new byte[Hash256.SIZE]);
    private static final byte[] TEXTURE = new byte[Hash256.SIZE];
    private static final GeometryBakeOptions BASE = new GeometryBakeOptions(18, false, false, false);

    @Test
    void oldDomainAndEveryEffectInputAreIsolated() {
        var legacy = ("ysm." + BakedModelCache.CACHE_ABI + "\0").getBytes(StandardCharsets.UTF_8);
        var name = "main".getBytes(StandardCharsets.UTF_8);
        var old = ByteBuffer.allocate(legacy.length + Hash256.SIZE * 2 + name.length + 16).put(legacy)
            .put(CONTAINER.bytes()).putInt(name.length).put(name).putInt(TEXTURE.length).put(TEXTURE).putLong(18);
        assertNotEquals(ModelHashing.blake3(old.array()), key(BASE));

        var a = new EffectBone(1, 1, false, false);
        var b = new EffectBone(0, 7, false, false);
        var cases = List.of(BASE, BASE.withEffects(true, List.of()), BASE.withEffects(false, List.of(a, b)),
            BASE.withEffects(false, List.of(b, a)),
            BASE.withEffects(false, List.of(a, new EffectBone(0, 255, false, false))),
            BASE.withEffects(false, List.of(a, new EffectBone(0, 7, true, false))),
            BASE.withEffects(false, List.of(a, new EffectBone(0, 7, false, true))));
        assertEquals(cases.size(), cases.stream().map(GeometryEffectCacheTest::key).distinct().count());
    }

    @Test
    void cacheOnlyAndOrdinaryHitRestoreBakedOrderAndEffectOnlySeat(@TempDir Path root) throws Exception {
        VehicleLocator.init(event -> {
        });
        var locator = VehicleLocator.get();
        var source = GeoModelProto.newBuilder()
            .addBones(BoneProto.newBuilder().setName("child").setParent("PassengerLocator2").addPivot(0, 0, 0)
                .addRotate(0, 0, 0).build())
            .addBones(BoneProto.newBuilder().setName("PassengerLocator2").addPivot(0, 0, 0).addRotate(0, 0, 0).build())
            .setProperties(GeoPropertiesProto.newBuilder().setTextureWidth(1).setTextureHeight(1).build())
            .setCubes(ByteBuffer.allocate(0)).build();
        var table = List.of(new EffectBone(1, 0, true, true), new EffectBone(0, 255, false, false));
        var options = BASE.withEffects(true, table);
        var hash = key(options);
        var shared = DerivedStorageTestScope.track(new AtomicSharedCache(root));
        var cache = new BakedModelCache(root, shared);
        try (var staging = shared.reserve(Pool.BAKE); var input = ArrayBuffer.move(ProtoUtil.serializeToArray(source));
            var pixel = NativeBuffer.allocate(4)) {
            pixel.nio().putInt(0, -1);
            var wrong = BASE.withEffects(true, List.of(table.get(1), table.get(0)));
            assertFalse(NativeBakedModel.tryBake(source, pixel, 1, 1, wrong));
            assertThrows(RuntimeException.class, () -> NativeBakedModel.bake(input, 2, pixel, 1, 1, wrong));
            var result = NativeBakedModel.bake(input, 2, pixel, 1, 1, options);
            try (var model = result.bakedModel(); var data = model.serialize(); var writer = new BakedModelWriter()) {
                assertArrayEquals(new short[] {1, 0}, result.sortedBoneIndices());
                writer.setData(hash.bytes(), source, data);
                writer.write(staging.file());
            }
            staging.publish(file -> true, move -> {
                move.run();
                shared.bakeIndex().publish(cache.key(CONTAINER, hash), staging.location());
            });
        }
        try (var existing = cache.loadExisting("sample", CONTAINER, "main", TEXTURE, options, locator);
            var hit = cache.loadOrBake("sample", CONTAINER, "main", TEXTURE, source, () -> fail("Unexpected cold bake"),
                options, locator)) {
            for (var model : List.of(existing, hit)) {
                assertEquals(hash.toString(), model.identity());
                assertEquals(0, model.passengerBone(1));
                assertEquals("child", model.sortedBones().get(1).name());
            }
        }
        assertNull(cache.loadExisting("sample", CONTAINER, "main", TEXTURE, BASE.withEffects(false, table), locator));
        assertNull(
            cache.loadExisting("sample", CONTAINER, "main", TEXTURE, BASE.withEffects(true, List.of()), locator));
    }

    private static Hash256 key(GeometryBakeOptions options) {
        return BakedModelCache.bakeHash(CONTAINER, "main", TEXTURE, options);
    }
}
