package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.natives.render.GeometryBakeOptions;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceCounter;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.schema.baked.model.BakedModelWriter;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoLocatorType;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.natives.render.NativeBakedModel;
import com.elfmcys.ysm.util.ProtoUtil;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.minecraft.resources.ResourceLocation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(60)
@EnabledIfSystemProperty(named = "ysm.geometryReadProbe", matches = "true")
class GeometryCacheReadTest {
    private static final GeometryBakeOptions OPTIONS = new GeometryBakeOptions(18, true, false, false);

    @Test
    void validatedPayloadIsConsumedOnceAndOptionalPersistencePreservesLiveGeometry(@TempDir Path root)
        throws Exception {
        var source = Path
            .of(Objects.requireNonNull(GeometryCacheReadTest.class.getResource("/assets/ysm/builtin/default")).toURI());
        try (var directory = new Directory(source)) {
            var parsed = ModelParser.parseBuiltinDefaultMemory(directory);
            var bytes = parsed.bytes();
            var content = ManagedContainer.openResidentDefault(bytes,
                new CatalogLocation(CatalogRootKind.BUILTIN, new ModelPath("default")));
            try (var representation = content.representation()) {
                var definition =
                    content.modelFile().requireRenderTarget("player").readDefinition(() -> false, content.chunks());
                var geometry = ModelRenderTargetLoader.geoModel(definition, "main");
                var shared = com.elfmcys.ysm.testutil.DerivedStorageTestScope
                    .track(new AtomicSharedCache(root.resolve("geometry")));
                var cache = new BakedModelCache(root.resolve("geometry"), shared);
                var textureHash = new byte[32];
                var id = representation.containerId();
                var expected = BakedModelCache.bakeHash(id, "main", textureHash, OPTIONS);
                var locators = new Locators();
                var index = shared.bakeIndex();
                final Path target;
                try (var staging = shared.reserve(com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool.BAKE)) {
                    try (var input = ArrayBuffer.move(ProtoUtil.serializeToArray(geometry));
                        var pixels = NativeBuffer.allocate(64 * 64 * 4)) {
                        for (int offset = 0; offset < pixels.size(); offset += 8)
                            pixels.nio().putLong(offset, -1L);
                        var baked = NativeBakedModel.bake(input, geometry.bones().size(), pixels, 64, 64, OPTIONS);
                        try (var nativeModel = baked.bakedModel(); var serialized = nativeModel.serialize()) {
                            try (var writer = new BakedModelWriter()) {
                                writer.setData(expected.bytes(), geometry, serialized);
                                writer.write(staging.file());
                            }
                        }
                    }
                    target = staging.publish(file -> true, move -> {
                        move.run();
                        index.publish(cache.key(id, expected), staging.location());
                    });
                }
                var valid = Files.readAllBytes(target);
                CheckedAction ordinary = () -> {
                    try (var model = cache.loadOrBake("sample.ysm", id, "main", textureHash, geometry, () -> {
                        throw new AssertionError("A warm hit must not produce geometry");
                    }, OPTIONS, locators)) {
                        var retained = model.bakedModel();
                        assertThrows(IllegalStateException.class, retained::close);
                        model.close();
                        try (var serialized = retained.serialize()) {
                            assertTrue(serialized.size() > 0, "Retiring a consumer destroyed warm geometry");
                            assertTrue(retained.storageBytes().backing() > 0, "Missing geometry");
                            assertEquals(serialized.size(), retained.storageBytes().serialization());
                        }
                    }
                };
                CheckedAction readExisting = () -> {
                    try (var model = cache.loadExisting("sample.ysm", id, "main", textureHash, OPTIONS, locators)) {
                        if (model == null)
                            throw new IOException("Geometry cache missed");
                        assertTrue(model.bakedModel().storageBytes().backing() > 0, "Missing cache-only geometry");
                    }
                };
                var normal = observe(null, null, ordinary);
                var offline = observe(null, null, readExisting);
                var legacy = new GeometryBakeOptions(17, true, false, false);
                assertNull(cache.loadExisting("sample.ysm", id, "main", textureHash, legacy, locators));
                if (Boolean.getBoolean("ysm.cacheReadProbe")) {
                    for (var failure : List.of("missing", "access", "io", "interrupted", "closed", "close", "cancelled",
                        "oom", "defect")) {
                        com.elfmcys.ysm.testutil.CacheReadFaults.set(target, failure);
                        try {
                            switch (failure) {
                                case "missing", "access", "io" -> assertNull(
                                    cache.loadExisting("sample.ysm", id, "main", textureHash, OPTIONS, locators));
                                case "cancelled" ->
                                    assertThrows(java.util.concurrent.CancellationException.class, ordinary::run);
                                case "oom" -> assertThrows(OutOfMemoryError.class, ordinary::run);
                                case "defect" -> assertThrows(IllegalStateException.class, ordinary::run);
                                default -> assertThrows(IOException.class, ordinary::run);
                            }
                        } finally {
                            com.elfmcys.ysm.testutil.CacheReadFaults.set(target, null);
                        }
                    }
                }
                for (var sample : List.of(normal, offline))
                    assertAll("A hit must parse, acquire, hash and decode exactly once",
                        () -> assertEquals(1, sample.metadata), () -> assertEquals(1, sample.payload),
                        () -> assertEquals(1, sample.hash), () -> assertEquals(1, sample.decode));

                var differentTexture = textureHash.clone();
                differentTexture[0] = 1;
                try (var other = shared.reserve(com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool.BAKE)) {
                    other.file().writeBytes(valid);
                    other.publish(file -> true, move -> {
                        move.run();
                        index.publish(cache.key(id, BakedModelCache.bakeHash(id, "main", differentTexture, OPTIONS)),
                            other.location());
                    });
                }
                observe(null, null, () -> assertNull(
                    cache.loadExisting("sample.ysm", id, "main", differentTexture, OPTIONS, locators)));

                var corrupt = valid.clone();
                corrupt[corrupt.length - 1] ^= 1;
                Files.write(target, corrupt);
                var damaged = observe(null, null, () -> expectFailure(readExisting));
                assertTrue(damaged.hash == 1 && damaged.decode == 0, "Damaged payload reached the native decoder");

                Files.write(target, valid);
                observe(() -> io(() -> Files.write(target, new byte[0])), null, () -> expectFailure(readExisting));

                Files.write(target, valid);
                var replacement = target.resolveSibling("replacement");
                Files.write(replacement, new byte[] {0});
                var replaced = observe(null,
                    () -> io(() -> Files.move(replacement, target, StandardCopyOption.REPLACE_EXISTING)), readExisting);
                assertTrue(replaced.decode == 1 && Files.size(target) == 1,
                    "Path replacement changed an already acquired payload");

                try (var writer = new BakedModelWriter(); var invalid = NativeBuffer.allocate(16); var channel =
                    Files.newByteChannel(target, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                    invalid.nio().putLong(0, 0).putLong(8, 0);
                    writer.setData(expected.bytes(), geometry, invalid);
                    writer.write(channel);
                }
                var nativeFailure = observe(null, null, () -> expectFailure(readExisting));
                assertTrue(nativeFailure.hash == 1 && nativeFailure.decode == 1,
                    "Valid container did not exercise native rejection");

                var producerFailure = new IOException("Required producer failed");
                try {
                    cache.loadOrBake("sample.ysm", id, "main", textureHash, geometry, () -> {
                        throw producerFailure;
                    }, OPTIONS, locators);
                    throw new AssertionError("Required failure was hidden");
                } catch (IOException failure) {
                    assertSame(producerFailure, failure, "Optional I/O handling swallowed the producer failure");
                }
                Files.write(target, valid);
                observe(null, null, () -> {
                    Thread.currentThread().interrupt();
                    try {
                        expectFailure(readExisting);
                    } finally {
                        Thread.interrupted();
                    }
                });
                assertEquals(0, shared.derivedWork().snapshot().jobs(), "Cache-only created storage work");
                var held = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                var coldHash = BakedModelCache.bakeHash(id, "cold", textureHash, OPTIONS);

                var blocker = shared.derivedWork().submit(gate -> {
                    held.countDown();
                    try {
                        if (!release.await(20, TimeUnit.SECONDS))
                            throw new IOException("Derived storage barrier timed out");
                    } catch (InterruptedException failure) {
                        throw new IOException(failure);
                    }
                    gate.commit(() -> {
                    });
                });
                assertTrue(held.await(5, TimeUnit.SECONDS), "The real same-key lock was not acquired");
                try (var pixels = new com.mojang.blaze3d.platform.NativeImage(64, 64, false)) {
                    pixels.fillRect(0, 0, 64, 64, -1);
                    try (var cold = cache.loadOrBake("sample.ysm", id, "cold", textureHash, geometry, () -> pixels,
                        OPTIONS, locators)) {
                        assertTrue(index.find(cache.key(id, coldHash)).isEmpty(),
                            "Blocked storage committed before release");
                        assertEquals(2, shared.derivedWork().snapshot().jobs(), "Cold geometry was not admitted");
                        var retained = cold.bakedModel();
                        cold.close();
                        try (var usable = retained.serialize()) {
                            assertTrue(usable.size() > 0, "Retiring a consumer destroyed a live storage borrow");
                        }
                    }
                } finally {
                    release.countDown();
                    shared.derivedWork().awaitIdle();
                }
                try (var reopened = cache.loadExisting("sample.ysm", id, "cold", textureHash, OPTIONS, locators)) {
                    assertTrue(reopened.bakedModel().storageBytes().backing() > 0, "Cold write was incomplete");
                }
                recordsTenIndependentBakesAndLoads(cache, shared, id, geometry, locators);
                shared.derivedWork().close();
            }
        }
    }

    private static void recordsTenIndependentBakesAndLoads(BakedModelCache cache, AtomicSharedCache shared,
        com.elfmcys.ysm.model.domain.Hash256 container,
        com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto geometry, Locators locators) throws Exception {
        var hash = new byte[32];
        try (var log = new TraceTestScope(); var pixels = new com.mojang.blaze3d.platform.NativeImage(64, 64, false);
            var ignored = StorageTrace.use(log.client().context())) {
            pixels.fillRect(0, 0, 64, 64, -1);
            log.client().set(TraceCategory.RESOURCE, true);
            var noise = TraceCounter.info(TraceCategory.RESOURCE, 510, "geom-probe");
            for (int i = 0; i < 20; i++)
                log.client().context().count(noise, 1, Integer.toString(i));
            for (int i = 0; i < 10; i++) {
                try (var model = cache.loadOrBake("sample.ysm", container, "trace-" + i, hash, geometry, () -> pixels,
                    OPTIONS, locators)) {
                    assertTrue(model.bakedModel().storageBytes().backing() > 0);
                }
            }
            shared.derivedWork().awaitIdle();
            for (int i = 0; i < 10; i++) {
                try (var model = cache.loadExisting("sample.ysm", container, "trace-" + i, hash, OPTIONS, locators)) {
                    assertNotNull(model);
                    assertTrue(model.bakedModel().storageBytes().backing() > 0);
                }
            }
            var messages = log.events().stream().filter(e -> e.getLevel() == org.apache.logging.log4j.Level.INFO)
                .map(event -> event.getMessage().getFormattedMessage()).toList();
            for (int i = 0; i < 10; i++) {
                var identity = BakedModelCache.bakeHash(container, "trace-" + i, hash, OPTIONS);
                assertEquals(1, messages.stream()
                    .filter(line -> line.contains("geometry_bake resource=" + identity + " result=success")).count());
                assertEquals(1,
                    messages.stream()
                        .filter(line -> line.contains("geometry_cache_load resource=" + identity + " result=success"))
                        .count());
            }
            log.flush();
            assertEquals(20, log.count(org.apache.logging.log4j.Level.INFO, "geom-probe"));
            if (Boolean.getBoolean("ysm.cacheReadProbe")) {
                var identity = BakedModelCache.bakeHash(container, "trace-0", hash, OPTIONS);
                var path = cache.path(container, identity);
                com.elfmcys.ysm.testutil.CacheReadFaults.set(path, "cancelled");
                try {
                    assertThrows(java.util.concurrent.CancellationException.class,
                        () -> cache.loadExisting("sample.ysm", container, "trace-0", hash, OPTIONS, locators));
                } finally {
                    com.elfmcys.ysm.testutil.CacheReadFaults.set(path, null);
                }
                assertTrue(log.events().stream().anyMatch(event -> event.getMessage().getFormattedMessage()
                    .contains("geometry_cache_load resource=" + identity + " result=cancelled")));
                com.elfmcys.ysm.testutil.CacheReadFaults.set(path, "access");
                try {
                    assertNull(cache.loadExisting("sample.ysm", container, "trace-0", hash, OPTIONS, locators));
                } finally {
                    com.elfmcys.ysm.testutil.CacheReadFaults.set(path, null);
                }
                assertEquals(1,
                    log.events().stream().filter(event -> event.getLevel() == org.apache.logging.log4j.Level.ERROR)
                        .filter(event -> event.getMessage().getFormattedMessage()
                            .contains("geometry_cache_load resource=sample.ysm / trace-0 result=failed"))
                        .count());
            }
        }
    }

    private static GeometryReadProbe.Observation observe(Runnable beforePayload, Runnable beforeDecode,
        CheckedAction action) throws Exception {
        var observation = GeometryReadProbe.start(beforePayload, beforeDecode);
        try {
            action.run();
            return observation;
        } finally {
            GeometryReadProbe.stop();
        }
    }

    private static void expectFailure(CheckedAction action) {
        assertThrows(IOException.class, action::run);
    }

    private static void io(IoAction action) {
        try {
            action.run();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @FunctionalInterface
    private interface CheckedAction {
        void run() throws Exception;
    }

    @FunctionalInterface
    private interface IoAction {
        void run() throws IOException;
    }

    private static final class Locators extends GeoLocatorType {
        @SuppressWarnings("removal")
        Locators() {
            super(new ResourceLocation("ysm", "geometry-cache-read"));
            freeze();
        }
    }
}
