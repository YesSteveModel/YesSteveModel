package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.testutil.StorageFiles;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexEntry;

import com.elfmcys.ysm.model.domain.CatalogRoot;

import com.elfmcys.ysm.AssetDirectoryPlatform;

import com.elfmcys.ysm.AssetPaths;

import com.elfmcys.ysm.model.catalog.content.ConvertedContainerAdmission;

import com.elfmcys.ysm.model.catalog.content.ManagedContainer;

import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.format.container.AssetContainerConstant;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.RawCompileResult;
import com.elfmcys.ysm.format.parser.RawModelDiagnostic;
import com.elfmcys.ysm.format.schema.model.ModelFileConstant;
import com.elfmcys.ysm.format.schema.model.ModelFileWriter;
import com.elfmcys.ysm.model.catalog.RawModelImporter;
import com.elfmcys.ysm.model.domain.CatalogRootIdentity;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.catalog.source.ModelSourceDiscovery;
import com.elfmcys.ysm.model.catalog.source.ModelSourceKey;
import com.elfmcys.ysm.model.catalog.source.ModelSourceKind;
import com.elfmcys.ysm.model.catalog.source.ModelSourceResolver;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Converted;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Source;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class ConvertedSourceIndexStoreTest {
    @TempDir
    Path temp;

    @Test
    void sharedCacheReconcilesEqualRelativePathsInTheirOwnDataScopes() throws Exception {
        var relative = new ModelPath("same.zip");
        var cacheHome = temp.resolve("shared-cache");
        var firstPaths = layout("first", cacheHome);
        var secondPaths = layout("second", cacheHome);
        try (var first = ModelStorageInfra.open(firstPaths); var second = ModelStorageInfra.open(secondPaths)) {
            assertEquals(first.remote().root(), second.remote().root());
            var firstEntry = publishSource(first, relative);
            var secondEntry = publishSource(second, relative);
            var firstRoot = firstEntry.source().key().root();
            var secondRoot = secondEntry.source().key().root();
            var firstIndex = first.scope(firstRoot).indexes();
            var secondIndex = second.scope(secondRoot).indexes();
            assertNotEquals(firstIndex.key(), secondIndex.key());
            assertNotEquals(firstEntry.convertedIndex().location(), secondEntry.convertedIndex().location());
            var source = "models/" + relative.value();
            assertEquals(firstEntry.convertedIndex().location(), firstIndex.find(source).orElseThrow().location());
            assertEquals(secondEntry.convertedIndex().location(), secondIndex.find(source).orElseThrow().location());
            new ModelSourceResolver(new RawModelImporter(DefaultAnimationFilter.keepAll()), first)
                .replaceIndex(List.of(firstRoot), List.of(), List.of());
            assertTrue(firstIndex.find(source).isEmpty());
            assertEquals(secondEntry.convertedIndex().location(), secondIndex.find(source).orElseThrow().location());
        }
    }

    private AssetPaths layout(String name, Path cacheHome) {
        var paths = AssetPaths.discover(
            temp.resolve(name + "-game"), temp.resolve(name + "-config"), temp.resolve("builtin"), java.util.Map
                .of("XDG_DATA_HOME", temp.resolve(name + "-data").toString(), "XDG_CACHE_HOME", cacheHome.toString()),
            AssetDirectoryPlatform.Kind.LINUX, null);
        assertTrue(paths.globalEnabled(), paths.diagnostics().toString());
        return paths;
    }

    private static CatalogIndexEntry publishSource(ModelStorageInfra storage, ModelPath relative) throws Exception {
        var root = new CatalogRootIdentity(CatalogRoot.GLOBAL, storage.paths().global().orElseThrow().modelsRoot());
        var scope = storage.scope(root);
        var file = Files.write(root.configuredAbsoluteRoot().resolve(relative.value()), new byte[] {1});
        var observation =
            ModelSourceDiscovery.observe(new ModelSourceKey(root, relative, ModelSourceKind.CURRENT_RAW_ARCHIVE), file);
        var converted = scope.indexes().publish(
            StorageContainerFixture.produce(scope.identity(), scope.region().cache(), "models/" + relative.value()));
        var entry = new CatalogIndexEntry(converted.identity(), root.location(relative), converted.file(),
            storage.binding(root).withConverted(converted, scope.indexes()), converted, observation);
        new ModelSourceResolver(new RawModelImporter(DefaultAnimationFilter.keepAll()), storage)
            .replaceIndex(List.of(root), List.of(converted), List.of(entry));
        return entry;
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void restartingWithAnOldProfileRebuildsTheRoamingDeclarationFromRawSource(int oldProfileVersion) throws Exception {
        var fixture =
            Path.of(Objects.requireNonNull(getClass().getResource("/assets/ysm/builtin/misc/1_alex/ysm.json")).toURI())
                .getParent();
        var data = temp.resolve("data");
        var raw = data.resolve("alex");
        try (var files = Files.walk(fixture)) {
            for (var path : files.toList()) {
                var destination = raw.resolve(fixture.relativize(path));
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else {
                    Files.copy(path, destination);
                }
            }
        }
        var function = Files.writeString(Files.createDirectories(raw.resolve("functions")).resolve("wardrobe.molang"),
            "return v.roaming.hat;");
        var scope = ConvertedScope.of(data, "v1");
        var sourceKey = new ModelSourceKey(new CatalogRootIdentity(CatalogRootKind.MODELS, data), new ModelPath("alex"),
            ModelSourceKind.CURRENT_RAW_DIRECTORY);
        var observed = ModelSourceDiscovery.observe(sourceKey, raw);
        var cacheRoot = temp.resolve("cache");
        var oldProfile = Base64.getEncoder().encodeToString(scope.dataIdentity().getBytes(StandardCharsets.UTF_8)) + ":"
            + scope.version() + ":directory-inline-" + oldProfileVersion + ":" + ModelFileConstant.CURRENT_VERSION;
        final ConvertedContainerAdmission.Stored old;
        final String rawSource;
        try (var scratch = new AtomicSharedCache(temp.resolve("scratch"));
            var cache = new AtomicSharedCache(cacheRoot)) {
            var candidate = resolver(scope, scratch).resolve(observed);
            var compiled = candidate.convertedIndexEntry().orElseThrow();
            rawSource = compiled.rawRelativePath();
            var content = ManagedContainer.openIndexed(candidate.entry());
            var objects = new ConvertedObjectStore(cache);
            try (var representation = content.representation(); var writer = new ModelFileWriter();
                var staged = objects.stage()) {
                var manifest = content.modelFile().getManifest();
                var legacy = manifest.toBuilder().clearRenderTargets();
                manifest.renderTargets()
                    .forEach(target -> legacy.addRenderTargets(target.toBuilder().clearRoamingFields().build()));
                writer.setManifest(legacy.build());
                var ordinary = content.modelFile().getFileView().getAssetView().getChunkTable().values().stream()
                    .filter(chunk -> !chunk.type().equals(AssetContainerConstant.VERIFICATION_CHUNK_TYPE)
                        && !chunk.type().equals(ModelFileConstant.MANIFEST_CHUNK_NAME))
                    .sorted(Comparator.comparingInt(AssetContainerView.ChunkInfo::offset)).toList();
                for (var chunk : ordinary) {
                    writer.addStoredChunk(chunk, content.chunks().readStoredVerified(chunk, BufferType.ARRAY));
                }
                writer.write(staged.file());
                old = ConvertedContainerAdmission.commit(new RawCompileResult(compiled.modelId(), staged.path()),
                    candidate.entry().location(), staged);
            }
            var oldObject = new Converted(old.location(), oldProfile, scope.version(), old.identity(), true);
            var oldSource = new Source(rawSource, old.identity(), Optional.of(oldObject), compiled.observation(),
                compiled.diagnostics(), Optional.of(old.metadataDigest()));
            assertTrue(StorageIndex
                .require(cache.catalog().execute((db, token) -> db.publishSource(oldProfile, oldSource, token)))
                .committed());
        }
        try (var cache = new AtomicSharedCache(cacheRoot); var oldContainer = ManagedContainer.verifyFile(old.file())) {
            assertTrue(oldContainer.view().getPlayer().descriptor().roamingFields().isEmpty());
            var retained = StorageIndex
                .require(cache.catalog().read((db, token) -> db.lookupSource(oldProfile, rawSource, token))).rows();
            assertEquals(old.location(), retained.get(0).converted().orElseThrow().location());
            var resolver = resolver(scope, cache);
            var rebuilt = resolver.resolve(ModelSourceDiscovery.observe(sourceKey, raw));
            assertFalse(rebuilt.cacheCandidate());
            var instance = rebuilt.convertedIndexEntry().orElseThrow();
            assertNotEquals(old.location(), instance.location());
            assertEquals(old.identity().modelId(), instance.modelId());
            var opened = ManagedContainer.openIndexed(rebuilt.entry());
            try (var representation = opened.representation()) {
                assertTrue(opened.modelFile().getPlayer().descriptor().roamingFields().contains("hat"));
            }
            assertTrue(resolver.resolve(ModelSourceDiscovery.observe(sourceKey, raw)).cacheCandidate());
            assertEquals("return v.roaming.hat;", Files.readString(function));
        }
    }

    private static ModelSourceResolver resolver(ConvertedScope scope, AtomicSharedCache cache) {
        return new ModelSourceResolver(new RawModelImporter(DefaultAnimationFilter.keepAll()),
            new ConvertedSourceIndexStore(scope, cache), new ConvertedObjectStore(cache));
    }

    @Test
    void switchingToDirectKeepsTheSourceIdentityButDropsItsOldConvertedRelation() throws Exception {
        try (var cache = new AtomicSharedCache(temp.resolve("cache"))) {
            var store = new ConvertedSourceIndexStore(ConvertedScope.of(temp, "v1"), cache);
            var previous = store.publish(StorageContainerFixture.produce(store.scope(), cache, "models/model"));
            var resolver = new com.elfmcys.ysm.model.catalog.source.ModelSourceResolver(
                new com.elfmcys.ysm.model.catalog.RawModelImporter(
                    com.elfmcys.ysm.format.parser.DefaultAnimationFilter.keepAll()),
                store, new ConvertedObjectStore(cache));
            var location =
                new com.elfmcys.ysm.model.domain.CatalogLocation(com.elfmcys.ysm.model.domain.CatalogRootKind.MODELS,
                    new com.elfmcys.ysm.model.domain.ModelPath("model"));
            resolver.replaceIndex(Set.of("models"), List.of(),
                List.of(new com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexEntry(previous.identity(), location,
                    temp.resolve("direct.mxc"))));
            assertTrue(store.find("models/model").isEmpty());
            var source = StorageIndex
                .require(cache.catalog().read((db, token) -> db.pageSources(store.key(), "", token))).rows().get(0);
            assertEquals(previous.identity(), source.identity());
            assertTrue(source.converted().isEmpty());
        }
    }

    @Test
    void metadataOnlyDirectAndBuiltinReferencesSurviveOtherScopeScansAndConvertedRevocation() throws Exception {
        try (var cache = new AtomicSharedCache(temp.resolve("cache"))) {
            var store = new ConvertedSourceIndexStore(ConvertedScope.of(temp.resolve("data"), "v1"), cache);
            var other = new ConvertedSourceIndexStore(ConvertedScope.of(temp.resolve("other"), "v1"), cache);
            var converted = store.publish(StorageContainerFixture.produce(store.scope(), cache, "models/raw"));
            var identity = converted.identity();
            store.replaceScopes(Set.of("models", "builtin"), List.of(converted),
                java.util.Map.of("models/raw", identity, "models/direct", identity, "builtin/default", identity));
            other.replaceScopes(Set.of("models"), List.of(), java.util.Map.of("models/other", identity));
            store.revoke(converted.location());
            store.replaceScopes(Set.of("models"), List.of(), java.util.Map.of());
            var rows = StorageIndex.require(cache.catalog().read((db, token) -> db.pageSources(store.key(), "", token)))
                .rows();
            assertEquals(List.of("builtin/default"),
                rows.stream().map(com.elfmcys.ysm.natives.storage.CacheStorageTypes.Source::source).toList());
            var otherRows = StorageIndex
                .require(cache.catalog().read((db, token) -> db.pageSources(other.key(), "", token))).rows();
            assertEquals(List.of("models/other"),
                otherRows.stream().map(com.elfmcys.ysm.natives.storage.CacheStorageTypes.Source::source).toList());
            var references =
                StorageIndex.require(cache.catalog().read((db, token) -> db.references(identity.containerId(), token)))
                    .rows().get(0);
            assertEquals(com.elfmcys.ysm.natives.storage.CacheStorageTypes.ReferenceState.REFERENCED,
                references.state());
            assertTrue(references.incompleteDomains() > 0, "a complete scope scan cannot prove root-wide coverage");
        }
    }

    @Test
    void lateOldInstanceFeedbackCannotRevokeReplacement() throws Exception {
        try (var cache = new AtomicSharedCache(temp.resolve("cache"))) {
            var scope = ConvertedScope.of(temp.resolve("data"), "v1");
            var store = new ConvertedSourceIndexStore(scope, cache);
            var first = store.publish(StorageContainerFixture.produce(scope, cache, "custom/model"));
            var fresh = store.publish(StorageContainerFixture.produce(scope, cache, "custom/model"));
            store.revoke(first.location());
            assertEquals(fresh, store.find("custom/model").orElseThrow());
            assertTrue(Files.exists(first.file()));
        }
    }

    @Test
    void exactInstancesReopenAndScanNeverRepublishesAnOldSnapshot() throws Exception {
        try (var work = new DatabaseWork()) {
            var cache =
                com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new AtomicSharedCache(temp.resolve("cache")));
            cache.databaseWork(work);
            var scope = ConvertedScope.of(temp.resolve("data"), "v1");
            var store = new ConvertedSourceIndexStore(scope, cache);
            var old = StorageContainerFixture.produce(scope, cache, "custom/model");
            store.publish(old);
            var reopened = new ConvertedSourceIndexStore(scope, cache).find("custom/model").orElseThrow();
            assertEquals(old.instance(), reopened.instance());
            assertEquals(old.file(), reopened.file());
            assertEquals(old.identity(), ConvertedContainerAdmission.findIdentity(cache, reopened, null).orElseThrow());
            store.revoke(old.location());
            store.replaceScopes(Set.of("custom"), List.of(old));
            assertTrue(store.find("custom/model").isEmpty());
            assertTrue(Files.exists(old.file()));
            var replacement = StorageContainerFixture.produce(scope, cache, "custom/model");
            assertEquals(old.identity(), replacement.identity());
            assertNotEquals(old.instance(), replacement.instance());
            store.publish(replacement);
            store.revoke(old.location());
            assertEquals(replacement.instance(), store.find("custom/model").orElseThrow().instance());
            assertEquals(cache.root(), store.root());
            assertFalse(Files.exists(cache.root().resolve("index.bin")));
        }
    }

    @Test
    void completeNamespacesRetireOnlyTheirObsoleteRelationsAndProfilesStayIsolated() throws Exception {
        try (var work = new DatabaseWork()) {
            var cache =
                com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new AtomicSharedCache(temp.resolve("cache")));
            cache.databaseWork(work);
            var scope = ConvertedScope.of(temp.resolve("data"), "v1");
            var store = new ConvertedSourceIndexStore(scope, cache);
            var custom = StorageContainerFixture.produce(scope, cache, "custom/model");
            var auth = StorageContainerFixture.produce(scope, cache, "auth/model");
            store.publish(custom);
            store.publish(auth);
            var other = new ConvertedSourceIndexStore(ConvertedScope.of(temp.resolve("other"), "v1"), cache);
            assertTrue(other.read().isEmpty());
            assertTrue(
                new ConvertedSourceIndexStore(ConvertedScope.of(temp.resolve("data"), "v2"), cache).read().isEmpty());
            store.replaceScopes(Set.of("custom"), List.of());
            assertTrue(store.find("custom/model").isEmpty());
            assertEquals(auth.instance(), store.find("auth/model").orElseThrow().instance());
            assertTrue(Files.exists(custom.file()));
        }
    }

    @Test
    void keysetPagesObserveEveryRelationBeyondTheRowAndByteBound() throws Exception {
        try (var work = new DatabaseWork()) {
            var cache =
                com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new AtomicSharedCache(temp.resolve("cache")));
            cache.databaseWork(work);
            var scope = ConvertedScope.of(temp.resolve("data"), "v1");
            var store = new ConvertedSourceIndexStore(scope, cache);
            var fixture = StorageContainerFixture.produce(scope, cache, "custom/fixture");
            var entries = new java.util.ArrayList<ConvertedSourceIndex>();
            for (var n = 0; n < 70; n++) {
                // Different relations may reference the same already verified immutable instance.
                var entry = new ConvertedSourceIndex(fixture.identity(), "custom/" + String.format("%03d", n), "v1",
                    fixture.location(), fixture.file(), fixture.observation(), fixture.diagnostics(),
                    fixture.metadataDigest());
                entries.add(entry);
            }
            store.publishAll(entries.subList(0, 64));
            store.publishAll(entries.subList(64, 70));
            var hits = store.findAll(List.of("custom/069", "custom/missing", "custom/000", "custom/063", "custom/064"));
            assertEquals(Set.of("custom/000", "custom/063", "custom/064", "custom/069"), hits.keySet());
            assertEquals(70, store.read().size());
            store.replaceScopes(Set.of("custom"), List.of());
            assertTrue(store.read().isEmpty());
        }
    }

    @Test
    void batchKeepsDiagnosticsWithTheirParentsAcrossStatementAndPageBoundaries() throws Exception {
        try (var cache = new AtomicSharedCache(temp.resolve("cache"))) {
            var store = new ConvertedSourceIndexStore(ConvertedScope.of(temp, "v1"), cache);
            var fixture = StorageContainerFixture.produce(store.scope(), cache, "models/fixture");
            var entries = new java.util.ArrayList<ConvertedSourceIndex>();
            for (int i = 0; i < 5; i++) {
                var path = "models/" + i;
                var diagnostics = new java.util.ArrayList<RawModelDiagnostic>();
                if (i != 2)
                    for (int ordinal = 0; ordinal < 67; ordinal++)
                        diagnostics.add(new RawModelDiagnostic(RawModelDiagnostic.Kind.INVALID_AUDIO,
                            path + "/" + ordinal, "d".repeat(8192)));
                entries.add(new ConvertedSourceIndex(fixture.identity(), path, fixture.cacheVersion(),
                    fixture.location(), fixture.file(), fixture.observation(), diagnostics, fixture.metadataDigest()));
            }
            store.publishAll(entries);
            var first =
                StorageIndex.require(cache.catalog().read((db, token) -> db.pageSources(store.key(), "", token)));
            assertEquals(1, first.rows().size());
            assertEquals(entries.get(0).diagnostics(), first.rows().get(0).diagnostics());
            var all = store.read();
            assertEquals(5, all.size());
            for (var entry : entries)
                assertEquals(entry, all.get(entry.rawRelativePath()));
        }
    }

    @Test
    void revokedProductionRejectsEverySliceWithoutRegisteringNewFiles() throws Exception {
        try (var cache = new AtomicSharedCache(temp.resolve("cache"))) {
            var store = new ConvertedSourceIndexStore(ConvertedScope.of(temp, "v1"), cache);
            var stale = store.publish(StorageContainerFixture.produce(store.scope(), cache, "models/revoked"));
            store.revoke(stale.location());
            var fresh = StorageContainerFixture.produce(store.scope(), cache, "models/new");
            var entries = new java.util.ArrayList<ConvertedSourceIndex>();
            for (int i = 0; i < 4; i++)
                entries.add(new ConvertedSourceIndex(fresh.identity(), "models/" + i, fresh.cacheVersion(),
                    fresh.location(), fresh.file(), fresh.observation(), fresh.diagnostics(), fresh.metadataDigest()));
            entries.add(stale);
            assertThrows(java.io.IOException.class, () -> store.publishAll(entries));
            assertTrue(store.read().isEmpty());
            assertFalse(
                StorageIndex.require(cache.catalog().read((db, token) -> db.ownsFile(fresh.location().fileId(), token)))
                    .rows().get(0));
            store.publishAll(entries.subList(0, 4));
            assertEquals(4, store.read().size());
            assertTrue(store.find("models/revoked").isEmpty());
        }
    }

    @Test
    void directSourceScanCrossesTheBatchBoundary() throws Exception {
        try (var cache = new AtomicSharedCache(temp.resolve("cache"))) {
            var store = new ConvertedSourceIndexStore(ConvertedScope.of(temp, "v1"), cache);
            var identity = StorageContainerFixture.produce(store.scope(), cache, "models/fixture").identity();
            var references = new LinkedHashMap<String, com.elfmcys.ysm.model.domain.ModelFileIdentity>();
            for (int i = 0; i <= 64; i++)
                references.put("models/" + String.format("%02d", i), identity);

            store.replaceScopes(Set.of("models"), List.of(), references);
            var first = StorageIndex
                .require(cache.catalog().read((db, token) -> db.pageSources(store.key(), "", token))).rows();
            assertEquals(64, first.size());
            var last = StorageIndex
                .require(cache.catalog().read((db, token) -> db.pageSources(store.key(), "models/63", token))).rows();
            assertEquals(List.of("models/64"),
                last.stream().map(com.elfmcys.ysm.natives.storage.CacheStorageTypes.Source::source).toList());
            assertEquals(identity, last.get(0).identity());
        }
    }

    @Test
    void malformedSourceCannotAbortReconciliationWithAnUncheckedExceptionOrRetireValidRows() throws Exception {
        try (var cache = new AtomicSharedCache(temp.resolve("cache"))) {
            var store = new ConvertedSourceIndexStore(ConvertedScope.of(temp, "v1"), cache);
            var valid = store.publish(StorageContainerFixture.produce(store.scope(), cache, "models/fixture"));
            try (
                var connection = java.sql.DriverManager
                    .getConnection("jdbc:sqlite:" + cache.layoutRoot().resolve(StorageFiles.CATALOG));
                var statement = connection.createStatement()) {
                statement.execute("INSERT INTO sources(scope,source,model,container) "
                    + "SELECT scope,'no-namespace',model,container FROM sources");
                assertThrows(java.io.IOException.class, () -> store.replaceScopes(Set.of("models"), List.of()));
                assertEquals(valid, store.find("models/fixture").orElseThrow());
                statement.execute("UPDATE objects SET cache_version='wrong'");
                assertThrows(java.io.IOException.class, () -> store.find("models/fixture"));
                assertThrows(java.io.IOException.class, store::read);
            }
        }
    }

    @Test
    void incompatibleDatabaseIsPreservedAndNeverReportedAsMissing() throws Exception {
        var root = Files.createDirectories(temp.resolve("cache"));
        var file = root.resolve("f").resolve(StorageFiles.CATALOG);
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[] {1, 2, 3});
        try (var work = new DatabaseWork()) {
            var cache = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new AtomicSharedCache(root));
            cache.databaseWork(work);
            var store = new ConvertedSourceIndexStore(ConvertedScope.of(temp.resolve("data"), "v1"), cache);
            assertThrows(java.io.IOException.class, store::read);
            assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(file));
        }
    }
}
