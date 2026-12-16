package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.testutil.StorageFiles;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;

import com.elfmcys.ysm.natives.storage.CacheStorageTypes.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class FlatCachePublicationTest {
    @TempDir
    Path temp;

    @Test
    void databasesAllocateIndependentlyAndIgnoreOldFiles() throws Exception {
        var root = temp.resolve("cache");
        var layout = Files.createDirectories(root.resolve("f"));
        var legacy = java.util.List.of("ids.sqlite", "catalog.sqlite", "bake.sqlite", "remote.sqlite",
            "catalog-c2.sqlite", "remote-c2.sqlite", "bake-c2.sqlite", "p2/0000000000000001");
        for (var name : legacy) {
            Files.createDirectories(layout.resolve(name).getParent());
            Files.writeString(layout.resolve(name), "old");
        }
        var expected = java.util.Map.of(Pool.CONVERTED, "catalog-c1/converted", Pool.CATALOG_PREVIEW,
            "catalog-c1/preview", Pool.BAKE, "bake-c1/objects", Pool.METADATA, "remote-c1/metadata", Pool.CHUNK,
            "remote-c1/chunk", Pool.REMOTE_PREVIEW, "remote-c1/preview");
        for (int pass = 0; pass < 2; pass++) {
            var next = new java.util.HashMap<Path, Long>();
            long first = 1L + pass * com.elfmcys.ysm.natives.storage.StorageResult.MAXIMUM_ROWS;
            try (var cache = new AtomicSharedCache(root)) {
                for (var pool : Pool.values()) {
                    var folder = layout.resolve(expected.get(pool));
                    var id = next.compute(folder.getParent(), (path, last) -> last == null ? first : last + 1);
                    try (var staged = cache.reserve(pool)) {
                        assertEquals(id.longValue(), staged.location().fileId());
                        assertEquals(folder.resolve("s").resolve("%016x".formatted(id)), staged.path());
                        assertTrue(Files.isRegularFile(folder.getParent().resolve("index.sqlite")));
                        staged.file().writeBytes(new byte[] {7});
                        assertEquals(folder.resolve("%016x".formatted(id)),
                            staged.publish(file -> true, AtomicSharedCache.AtomicReplacement::run));
                    }
                }
            }
        }
        for (var name : legacy)
            assertEquals("old", Files.readString(layout.resolve(name)));
    }

    @Test
    void anInternalDatabaseLinkCannotRedirectAllocation() throws Exception {
        var root = temp.resolve("cache");
        var layout = Files.createDirectories(root.resolve("f"));
        var outside = Files.createDirectory(temp.resolve("outside"));
        var link = layout.resolve(StorageFiles.CATALOG).getParent();
        if (System.getProperty("os.name").startsWith("Windows")) {
            var process = new ProcessBuilder("cmd.exe", "/c", "mklink", "/J", link.toString(), outside.toString())
                .redirectErrorStream(true).start();
            assertEquals(0, process.waitFor(), new String(process.getInputStream().readAllBytes()));
        } else
            Files.createSymbolicLink(link, outside);
        try (var cache = new AtomicSharedCache(root)) {
            assertThrows(java.io.IOException.class, () -> cache.reserve(Pool.CONVERTED));
            assertFalse(Files.exists(outside.resolve("index.sqlite")));
        } finally {
            Files.delete(link);
        }
    }

    @Test
    void lateFinalNameCollisionLeavesTheCompetingFileIntact() throws Exception {
        try (var cache = new AtomicSharedCache(temp.resolve("cache")); var staged = cache.reserve(Pool.BAKE)) {
            var target = cache.path(Pool.BAKE, staged.location().fileId());
            staged.file().writeBytes(new byte[] {1});
            Files.writeString(target, "other");
            assertThrows(java.nio.file.FileAlreadyExistsException.class,
                () -> staged.publish(file -> true, AtomicSharedCache.AtomicReplacement::run));
            assertEquals("other", Files.readString(target));
        }
    }

    @Test
    void rebuiltAllocatorSkipsBothOccupiedNamesAndPreservesUnknownBytes() throws Exception {
        var root = temp.resolve("cache");
        var old = new byte[] {1, 2, 3};
        try (var cache = new AtomicSharedCache(root); var staged = cache.reserve(Pool.CONVERTED)) {
            assertEquals(1, staged.location().fileId());
            staged.file().writeBytes(old);
            staged.publish(file -> Arrays.equals(old, file.readAllBytes()), AtomicSharedCache.AtomicReplacement::run);
        }
        Files.delete(root.resolve("f").resolve(StorageFiles.CATALOG));
        var occupiedStaging = Pool.CONVERTED.path(root).resolve("s/0000000000000002");
        Files.writeString(occupiedStaging, "unknown-staging");
        try (var cache = new AtomicSharedCache(root); var staged = cache.reserve(Pool.CONVERTED)) {
            assertEquals(3, staged.location().fileId());
            assertEquals("0000000000000003", staged.path().getFileName().toString());
            assertEquals(Pool.CONVERTED.path(root).resolve("s"), staged.path().getParent());
            staged.file().writeBytes(new byte[] {4, 5});
            var output = staged.publish(file -> Arrays.equals(new byte[] {4, 5}, file.readAllBytes()),
                AtomicSharedCache.AtomicReplacement::run);
            assertArrayEquals(new byte[] {4, 5}, Files.readAllBytes(output));
        }
        assertArrayEquals(old, Files.readAllBytes(Pool.CONVERTED.path(root).resolve("0000000000000001")));
        assertEquals("unknown-staging", Files.readString(occupiedStaging));
    }

    @Test
    void indexFailureLeavesCompleteNewFileAndOldSourceQualification() throws Exception {
        try (var cache = new AtomicSharedCache(temp.resolve("cache"))) {
            var scope = ConvertedScope.of(temp.resolve("data"), "schema");
            var sources = new ConvertedSourceIndexStore(scope, cache);
            var old = sources.publish(StorageContainerFixture.produce(scope, cache, "custom/model"));
            var oldBytes = Files.readAllBytes(old.file());
            var fresh = StorageContainerFixture.produce(scope, cache, "custom/model");
            try (
                var db = DriverManager.getConnection("jdbc:sqlite:" + cache.layoutRoot().resolve(StorageFiles.CATALOG));
                var statement = db.createStatement()) {
                statement.execute(
                    "CREATE TRIGGER fail_source BEFORE INSERT ON sources BEGIN SELECT RAISE(ABORT,'injected'); END");
                assertThrows(IllegalStateException.class, () -> sources.publish(fresh));
            }
            assertEquals(old, sources.find("custom/model").orElseThrow());
            assertArrayEquals(oldBytes, Files.readAllBytes(old.file()));
            assertArrayEquals(StorageContainerFixture.bytes(), Files.readAllBytes(fresh.file()));
            try (var entries = Files.list(cache.path(Pool.CONVERTED, 0).getParent())) {
                assertTrue(entries.filter(Files::isRegularFile)
                    .allMatch(path -> path.getFileName().toString().matches("[0-9a-f]{16}")));
            }
        }
    }

    @Test
    void staleDeletionCannotDeleteReusedNumberOrUnknownFiles() throws Exception {
        try (var cache = new AtomicSharedCache(temp.resolve("cache"))) {
            var scope = ConvertedScope.of(temp.resolve("data"), "schema");
            var sources = new ConvertedSourceIndexStore(scope, cache);
            var identity = identity();
            var old = new Converted(new Location(8, UUID.randomUUID()), sources.key(), "schema", identity, true);
            var current = new Converted(new Location(8, UUID.randomUUID()), sources.key(), "schema", identity, true);
            var file = cache.path(Pool.CONVERTED, 8);
            Files.createDirectories(file.getParent());
            Files.writeString(file, "old");
            StorageIndex.require(cache.catalog()
                .execute((db, token) -> db.publishSource(sources.key(),
                    new Source("custom/model", identity, Optional.of(old), java.util.Optional.empty(),
                        java.util.List.of(), java.util.Optional.of(old.identity().containerId())),
                    token)));
            var objects = new ConvertedObjectStore(cache);
            assertTrue(cache.coordinator().cleanup(() -> objects.delete(old), false));
            Files.writeString(file, "new-instance");
            StorageIndex
                .require(
                    cache.catalog()
                        .execute(
                            (db, token) -> db.publishSource(sources.key(),
                                new Source("custom/model", identity, Optional.of(current), java.util.Optional.empty(),
                                    java.util.List.of(), java.util.Optional.of(current.identity().containerId())),
                                token)));
            assertFalse(cache.coordinator().cleanup(() -> objects.delete(old), true));
            sources.revoke(old.location());
            assertEquals("new-instance", Files.readString(file));
            var unknown = new Converted(new Location(9, UUID.randomUUID()), sources.key(), "schema", identity, true);
            var orphan = Files.writeString(cache.path(Pool.CONVERTED, 9), "unowned-bytes");
            assertFalse(cache.coordinator().cleanup(() -> objects.delete(unknown), true));
            assertEquals("unowned-bytes", Files.readString(orphan));
            assertThrows(IllegalStateException.class, () -> objects.delete(current));
        }
    }

    private static com.elfmcys.ysm.model.domain.ModelFileIdentity identity() throws Exception {
        var file = Files.createTempFile("ysm-identity-", ".mxc");
        try {
            Files.write(file, StorageContainerFixture.bytes());
            try (var verified = ManagedContainer.verifyFile(file)) {
                return verified.identity();
            }
        } finally {
            Files.delete(file);
        }
    }
}
