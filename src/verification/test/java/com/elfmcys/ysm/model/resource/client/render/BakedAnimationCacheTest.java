package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.natives.render.GeometryBakeOptions;
import com.elfmcys.ysm.model.domain.ModelId;
import static com.elfmcys.ysm.testutil.DerivedStorageTestScope.track;

import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.LoopType;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class BakedAnimationCacheTest {
    private static final GeometryBakeOptions OPTIONS = new GeometryBakeOptions(18, false, false, false);

    @Test
    void allowsSameAnimationNameInDifferentAnimationSets() {
        var main = animationFile("main");
        var firstPerson = animationFile("fp_arm");

        assertEquals("parallel0", assertDoesNotThrow(() -> BakedAnimationCache.flatten(List.of(main))).get(0).name());
        assertEquals("parallel0",
            assertDoesNotThrow(() -> BakedAnimationCache.flatten(List.of(firstPerson))).get(0).name());
    }

    @Test
    void duplicateNamesUseTheLastAnimationInSourceOrder() throws Exception {
        assertEquals(1, BakedAnimationCache.flatten(List.of(animationFile("main"), animationFile("extra"))).size());
    }

    @Test
    void preservesSourceOrder() throws Exception {
        assertEquals(List.of("walk", "idle", "jump"),
            BakedAnimationCache
                .flatten(List.of(animationFile("first", "walk", "idle"), animationFile("second", "jump"))).stream()
                .map(AnimationProto::name).toList());
    }

    @Test
    void geometryBakeHashAndPathIncludeContainerResourceTextureAndOptions(@TempDir Path temp) {
        var containerId = container(1);
        var textureHash = hash(2).bytes();
        var base = BakedModelCache.bakeHash(containerId, "player/main", textureHash, OPTIONS);

        var sorted = new GeometryBakeOptions(18, true, false, false);
        var legacy = new GeometryBakeOptions(17, true, false, false);
        assertNotEquals(base, BakedModelCache.bakeHash(containerId, "player/main", textureHash, sorted));
        assertNotEquals(BakedModelCache.bakeHash(containerId, "player/main", textureHash, sorted),
            BakedModelCache.bakeHash(containerId, "player/main", textureHash, legacy));
        assertEquals(base, BakedModelCache.bakeHash(containerId, "player/main", textureHash, OPTIONS));
        assertNotEquals(base, BakedModelCache.bakeHash(container(3), "player/main", textureHash, OPTIONS));
        assertNotEquals(base, BakedModelCache.bakeHash(containerId, "player/arm", textureHash, OPTIONS));
        assertNotEquals(base, BakedModelCache.bakeHash(containerId, "player/main", hash(4).bytes(), OPTIONS));

        var cacheRoot = temp.resolve("cache");
        var cache = new BakedModelCache(cacheRoot, track(new AtomicSharedCache(cacheRoot)));
        assertEquals(com.elfmcys.ysm.compatibility.AbiVersion.CACHE_GEOMETRY,
            cache.key(containerId, base).partition().cacheVersion());
        assertNotEquals(cache.key(containerId, base),
            cache.key(container(3), BakedModelCache.bakeHash(container(3), "player/main", textureHash, OPTIONS)));

    }

    private static Map.Entry<String, AnimationFileProto> animationFile(String key) {
        return animationFile(key, "parallel0");
    }

    private static Map.Entry<String, AnimationFileProto> animationFile(String key, String... names) {
        var file = AnimationFileProto.newBuilder();
        for (var name : names) {
            file.addAnimations(
                AnimationProto.newBuilder().setName(name).setLength(0).setLoop(LoopType.PLAY_ONCE).build());
        }
        return Map.entry(key, file.build());
    }

    private static ModelId hash(int value) {
        var bytes = new byte[Hash256.SIZE];
        Arrays.fill(bytes, (byte)value);
        return ModelId.fromHash(new Hash256(bytes));
    }

    private static Hash256 container(int value) {
        return Hash256.parse(hash(value).toString().substring(5));
    }
}
