package com.elfmcys.ysm.model.storage;

import static com.elfmcys.ysm.model.storage.PruneResetTestSupport.awaitReset;
import com.elfmcys.ysm.AssetDirectoryPlatform;
import com.elfmcys.ysm.AssetPaths;
import com.elfmcys.ysm.model.catalog.ReloadableModelCatalog;
import com.elfmcys.ysm.model.catalog.builtin.BuiltinModelCatalog;
import com.elfmcys.ysm.model.catalog.builtin.BuiltinModelIndex;
import com.elfmcys.ysm.model.catalog.source.ModelCatalogSources;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.ReferenceState;
import com.elfmcys.ysm.natives.storage.NativeBakeIndex;
import com.elfmcys.ysm.natives.storage.NativeCacheCatalog;
import com.elfmcys.ysm.natives.storage.NativeCacheRemote;
import com.elfmcys.ysm.testutil.StorageFiles;
import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class CacheMaintenanceCatalogTest {
    @TempDir
    Path temp;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void realStartupScanQualifiesTheHealthyRootAndReloadDoesNotRetry(boolean localFails) throws Exception {
        var builtin = builtinFixture(temp);
        var paths = AssetPaths.discover(temp.resolve("game"), temp.resolve("config"), builtin,
            Map.of("YSM_HOME", temp.resolve("home").toString()), AssetDirectoryPlatform.Kind.WINDOWS, null);
        assertTrue(paths.globalEnabled(), paths.diagnostics().toString());
        var failedModels = localFails ? paths.modelsRoot() : paths.global().orElseThrow().modelsRoot();
        Files.createDirectories(failedModels.getParent());
        Files.deleteIfExists(failedModels);
        Files.writeString(failedModels, "invalid source root");
        try (var storage = ModelStorageInfra.open(paths, CacheMaintenanceTest.clock(1_800_000_000L));
            var builtins =
                BuiltinModelCatalog.open(contract(builtin), builtin, ContentStorageBinding.builtin(storage.local()));
            var catalog = new ReloadableModelCatalog(storage, ModelCatalogSources.sources(paths), builtins)) {
            var healthy = (localFails ? storage.remote() : storage.local()).cache();
            var failed = (localFails ? storage.local() : storage.remote()).cache();
            assertSame(storage.local(), storage.scope(ModelCatalogSources.builtin(paths).identity()).region());
            catalog.activate();
            finish(catalog);
            assertEquals(1_800_000_000L, CacheMaintenanceTest.state(healthy).lastSuccessUtc().orElseThrow());
            assertTrue(CacheMaintenanceTest.state(failed).lastSuccessUtc().isEmpty());
            Files.delete(failedModels);
            Files.createDirectory(failedModels);
            var reload = catalog.reload();
            finish(catalog);
            assertEquals(com.elfmcys.ysm.model.catalog.ReloadStatus.COMMITTED,
                reload.get(5, TimeUnit.SECONDS).status());
            assertTrue(CacheMaintenanceTest.state(failed).lastSuccessUtc().isEmpty());
        }
    }

    @Test
    void rejectedConversionBatchKeepsTheModelButDisqualifiesStartupPruning() throws Exception {
        var builtin = builtinFixture(temp);
        var paths = AssetPaths.localOnly(temp.resolve("game"), temp.resolve("config"), builtin);
        var source = builtinRoot().resolve("misc/2_steve");
        try (var entries = Files.walk(source)) {
            for (var entry : entries.toList()) {
                var target = paths.modelsRoot().resolve("hero").resolve(source.relativize(entry).toString());
                if (Files.isDirectory(entry))
                    Files.createDirectories(target);
                else
                    Files.copy(entry, target);
            }
        }
        try (var storage = ModelStorageInfra.open(paths, CacheMaintenanceTest.clock(1_800_000_000L));
            var builtins =
                BuiltinModelCatalog.open(contract(builtin), builtin, ContentStorageBinding.builtin(storage.local()));
            var catalog = new ReloadableModelCatalog(storage, ModelCatalogSources.sources(paths), builtins)) {
            var cache = storage.local().cache();
            try (
                var db = java.sql.DriverManager
                    .getConnection("jdbc:sqlite:" + cache.layoutRoot().resolve(StorageFiles.CATALOG));
                var sql = db.createStatement()) {
                sql.execute("CREATE TRIGGER reject_objects BEFORE INSERT ON objects BEGIN SELECT RAISE(IGNORE); END");
            }
            catalog.activate();
            finish(catalog);
            assertTrue(catalog.index().entries().stream().anyMatch(entry -> entry.location().entry().equals("hero")),
                catalog.current().report().toString());
            assertTrue(CacheMaintenanceTest.state(cache).lastSuccessUtc().isEmpty());
        }
    }

    @Test
    void openingStorageKeepsCoverageUnknownWhenAnEmptyBakeIndexExists() throws Exception {
        var paths = AssetPaths.localOnly(temp.resolve("game"), temp.resolve("config"), builtinRoot());
        var layout = Files.createDirectories(paths.gameCacheRoot().resolve("f"));
        var unknown = new Hash256(new byte[Hash256.SIZE]);
        try (var token = NativeCancellation.create(); var bake = NativeBakeIndex.open(layout, token);
            var catalog = NativeCacheCatalog.open(layout, token); var remote = NativeCacheRemote.open(layout, token)) {
            assertTrue(bake.pageObjects(java.util.OptionalLong.empty(), token).rows().isEmpty());
            assertTrue(catalog.setReferencesComplete(false, token).committed());
            assertTrue(remote.setReferencesComplete(false, token).committed());
        }
        try (var storage = ModelStorageInfra.open(paths, CacheMaintenanceTest.clock(1_800_000_000L));
            var token = NativeCancellation.create(); var catalog = NativeCacheCatalog.openExisting(layout, token);
            var remote = NativeCacheRemote.openExisting(layout, token)) {
            assertEquals(ReferenceState.UNKNOWN, catalog.references(unknown, token).rows().get(0).state());
            assertEquals(ReferenceState.UNKNOWN, remote.references(unknown, token).rows().get(0).state());
            assertTrue(CacheMaintenanceTest.state(storage.local().cache()).lastSuccessUtc().isEmpty());
        }
    }

    @Test
    void commandBeforeActivationDefersBothTheStartupScanAndLaterReload() throws Exception {
        var builtin = builtinFixture(temp);
        var paths = AssetPaths.localOnly(temp.resolve("game"), temp.resolve("config"), builtin);
        try (var storage = ModelStorageInfra.open(paths, CacheMaintenanceTest.clock(1_800_000_000L));
            var builtins =
                BuiltinModelCatalog.open(contract(builtin), builtin, ContentStorageBinding.builtin(storage.local()));
            var catalog = new ReloadableModelCatalog(storage, ModelCatalogSources.sources(paths), builtins)) {
            assertTrue(awaitReset(storage.pruneNext(false)).get(0).succeeded());
            catalog.activate();
            finish(catalog);
            assertTrue(CacheMaintenanceTest.state(storage.local().cache()).lastSuccessUtc().isEmpty());
            catalog.reload();
            finish(catalog);
            assertTrue(CacheMaintenanceTest.state(storage.local().cache()).lastSuccessUtc().isEmpty());
        }
    }

    private static Path builtinRoot() throws Exception {
        return Path.of(Objects
            .requireNonNull(CacheMaintenanceCatalogTest.class.getResource("/assets/ysm/builtin/default/ysm.json"))
            .toURI()).getParent().getParent();
    }

    static Path builtinFixture(Path root) throws Exception {
        var source = builtinRoot();
        var builtin = root.resolve("builtin");
        var models = Set.of("default", "misc/1_alex");
        for (var model : models) {
            try (var entries = Files.walk(source.resolve(model))) {
                for (var entry : entries.toList()) {
                    var target = builtin.resolve(source.relativize(entry).toString());
                    if (Files.isDirectory(entry))
                        Files.createDirectories(target);
                    else
                        Files.copy(entry, target);
                }
            }
        }
        var contract =
            JsonParser.parseString(Files.readString(source.resolveSibling("builtin-index.json"))).getAsJsonObject();
        var entries = contract.getAsJsonArray("models");
        for (var index = entries.size() - 1; index >= 0; index--) {
            if (!models.contains(entries.get(index).getAsJsonObject().get("path").getAsString()))
                entries.remove(index);
        }
        Files.writeString(builtin.resolveSibling("builtin-index.json"), contract.toString());
        return builtin;
    }

    private static BuiltinModelIndex contract(Path builtin) throws Exception {
        return BuiltinModelIndex.read(builtin.resolveSibling("builtin-index.json"));
    }

    private static void finish(ReloadableModelCatalog catalog) throws Exception {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (catalog.busy() && System.nanoTime() < deadline) {
            catalog.tick();
            Thread.sleep(5);
        }
        assertFalse(catalog.busy(), catalog.current().report().toString());
    }
}
