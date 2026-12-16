package com.elfmcys.ysm.model.resource.client.asset;

import com.elfmcys.ysm.AssetPaths;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.container.AssetContainerView.ChunkInfo;
import com.elfmcys.ysm.model.catalog.ClientCatalogScenarioHarness;
import com.elfmcys.ysm.model.catalog.ReloadableModelCatalog;
import com.elfmcys.ysm.model.catalog.builtin.BuiltinModelCatalog;
import com.elfmcys.ysm.model.catalog.builtin.BuiltinModelIndex;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.source.ModelCatalogSources;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.resource.client.asset.PreviewModelFixture.Sample;
import com.elfmcys.ysm.model.resource.client.preview.PreviewGenerationProbe;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelContent;
import com.elfmcys.ysm.model.resource.client.remote.RemoteUsageProbe;
import com.elfmcys.ysm.model.session.client.ClientCatalogProjection;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.ContentStorageBinding;
import com.elfmcys.ysm.model.storage.ModelStorageInfra;
import com.elfmcys.ysm.model.storage.PreviewStore;
import com.elfmcys.ysm.model.storage.TestCacheFiles;
import com.elfmcys.ysm.natives.storage.NativeArtifactIndex.ExactKind;
import com.elfmcys.ysm.proto.mixel.manifest.info.PreviewSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static com.elfmcys.ysm.model.resource.client.asset.PreviewModelFixture.MODEL_LOCATION;
import static com.elfmcys.ysm.model.resource.client.asset.PreviewModelFixture.previewChunk;
import static org.junit.jupiter.api.Assertions.*;

class ClientSmallPreviewPageTest {
    private static final long PRIOR_USAGE = 22;
    private static final long FIRST_DISPLAY = 125;
    private static final long REPEAT_DISPLAY = 250;
    private static final byte[] BAD_MEDIA = Arrays.copyOf(Sample.STANDALONE.storedBytes(), 40);
    private static final String DEFAULT_MODEL = "/assets/ysm/builtin/default/ysm.json";

    private static Path alex;
    private static Path intrinsic;

    @BeforeAll
    static void prepareModels(@TempDir Path fixtureRoot) throws Exception {
        alex = PreviewModelFixture.parseAlex(fixtureRoot.resolve("alex"));
        intrinsic = PreviewModelFixture.parseDefault(fixtureRoot.resolve("default"));
    }

    @TempDir
    Path temp;

    @ParameterizedTest
    @EnumSource(value = Sample.class, names = "STANDALONE", mode = EnumSource.Mode.EXCLUDE)
    void completeLocalModelChecksNamedMediaWhenItsPageReadsIt(Sample sample) throws Exception {
        withLocalPage(sample, null, (content, file, page) -> {
            assertStoredNamedChunk(sample, content);
            if (!sample.isBoundary())
                installStandalone(content.storageBinding(), content.representation().containerId());
            page.awaitWithoutTransport();
            page.assertNamedResult(sample);
            if (sample.hasPixels()) {
                assertNotNull(page.image.texture());
                if (sample.isBoundary())
                    page.assertReloads(sample);
            }
        });
    }

    @Test
    void localPagePreservesPayloadDamageAfterAdmission() throws Exception {
        withLocalPage(Sample.SMALL_RGBA, null, (content, file, page) -> {
            var chunk = assertStoredNamedChunk(Sample.SMALL_RGBA, content);
            var size = Files.size(file);
            try (var channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
                assertEquals(1, channel.write(ByteBuffer.wrap(new byte[] {0}), chunk.offset()));
            }
            assertEquals(size, Files.size(file));
            page.awaitWithoutTransport();
            page.assertContentFailure();
        });
    }

    @Test
    void localPagePreservesAccessFailureAfterAdmission() throws Exception {
        withLocalPage(Sample.SMALL_RGBA, null, (content, file, page) -> {
            assertStoredNamedChunk(Sample.SMALL_RGBA, content);
            Files.move(file, temp.resolve("moved-model.mxc"));
            page.awaitWithoutTransport();
            var failure = assertInstanceOf(AssetLoadException.class, page.image.failure());
            assertEquals(AssetLoadException.Reason.ACCESS, failure.reason());
            assertInstanceOf(NoSuchFileException.class, failure.getCause());
            page.assertUndelivered();
        });
    }

    @Test
    void localRawModelWithoutNamedPreviewDisplaysItsIndependentImage() throws Exception {
        withLocalPage(Sample.STANDALONE, null, (content, file, page) -> {
            assertNoNamedPreview(content);
            installStandalone(content.storageBinding(), content.representation().containerId());
            page.awaitWithoutTransport();
            page.assertDisplayed(Sample.STANDALONE);
            assertNotNull(page.image.texture());
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void localRawModelCanEnterGenerationWhenIndependentImageIsMissingOrBroken(boolean corrupt) throws Exception {
        var generation = new PreviewGenerationProbe();
        withLocalPage(Sample.STANDALONE, generation, (content, file, page) -> {
            assertNoNamedPreview(content);
            var broken = corrupt
                ? writeBrokenStandalone(content.storageBinding(), content.representation().containerId(), false) : null;
            page.awaitWithoutTransport();
            generation.assertRequested(content, page.image.failure());
            page.assertUndelivered();
            if (broken != null)
                assertArrayEquals(BAD_MEDIA, Files.readAllBytes(broken));
        });
    }

    @ParameterizedTest
    @EnumSource(value = Sample.class, names = "STANDALONE", mode = EnumSource.Mode.EXCLUDE)
    void warmPageChecksNamedMediaFromTheCommittedExactChunk(Sample sample) throws Exception {
        withWarmPage(sample, sample.hasPixels() ? FIRST_DISPLAY : PRIOR_USAGE, (remote, page) -> {
            if (!sample.isBoundary())
                installStandalone(remote.content().storageBinding(), remote.identity().containerId());
            page.advanceUntil(false, page::resolved);
            page.assertNamedResult(sample);
            if (sample.hasPixels()) {
                assertFirstRemoteClaim(remote, page);
                if (sample.isBoundary()) {
                    page.assertReloads(sample);
                    assertNotNull(page.image.texture());
                }
            }
            remote.session().drainPreviewObservations();
            assertFalse(remote.session().previewAbsent(remote.identity()));
        });
    }

    @ParameterizedTest
    @CsvSource({"TRUNCATED, false", "TRUNCATED, true", "MOVED, false", "MOVED, true"})
    void warmPagePreservesTheCauseOfCommittedChunkReadFailure(DiskDamage damage, boolean standalone) throws Exception {
        var sample = Sample.SMALL_RGBA;
        withWarmPage(sample, PRIOR_USAGE, (remote, page) -> {
            if (standalone)
                installStandalone(remote.content().storageBinding(), remote.identity().containerId());
            var file = remote.chunkFile();
            switch (damage) {
                case TRUNCATED -> Files.write(file, new byte[] {1});
                case MOVED -> Files.move(file, temp.resolve("moved-preview-chunk"));
            }
            assertEquals(file, remote.usage().committedChunkPath(previewChunk(remote.source())));
            page.awaitWithoutTransport();
            switch (damage) {
                case TRUNCATED -> page.assertContentFailure();
                case MOVED -> {
                    assertInstanceOf(NoSuchFileException.class, page.image.failure());
                    page.assertUndelivered();
                }
            }
            remote.session().drainPreviewObservations();
            assertFalse(remote.session().previewAbsent(remote.identity()));
        });
    }

    @Test
    void warmPageWithoutNamedPreviewDisplaysItsIndependentImage() throws Exception {
        withWarmPage(Sample.STANDALONE, FIRST_DISPLAY, (remote, page) -> {
            installStandalone(remote.content().storageBinding(), remote.identity().containerId());
            page.awaitWithoutTransport();
            page.assertDisplayed(Sample.STANDALONE);
            assertFirstRemoteClaim(remote, page);
            remote.session().drainPreviewObservations();
            assertFalse(remote.session().previewAbsent(remote.identity()));
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void warmPageKeepsBrokenIndependentCacheAndOnlyRequestsWithCurrentOnlineEligibility(boolean observedAbsent)
        throws Exception {
        withWarmPage(Sample.STANDALONE, PRIOR_USAGE, (remote, page) -> {
            var identity = remote.identity();
            var broken = writeBrokenStandalone(remote.content().storageBinding(), identity.containerId(), true);
            if (observedAbsent) {
                remote.session().submitPreviewAbsent(remote.session().observePreview(identity).orElseThrow());
                remote.session().drainPreviewObservations();
            }

            page.advanceUntil(false, () -> page.remoteProbeFinished);
            assertTrue(page.image.loading());
            assertEquals(0, page.transport.requests());
            page.assertUndelivered();
            assertUnchangedRemoteObservation(remote, observedAbsent, broken);

            page.advanceUntil(true, () -> page.transport.requests() != 0 || page.resolved());
            assertEquals(observedAbsent ? 0 : 1, page.transport.requests());
            assertEquals(observedAbsent, page.image.absent());
            assertEquals(!observedAbsent, page.image.loading());
            assertNull(page.image.failure());
            page.assertUndelivered();
            assertUnchangedRemoteObservation(remote, observedAbsent, broken);
        });
    }

    private void withLocalPage(Sample sample, PreviewGenerationProbe generation, LocalCheck check) throws Exception {
        var builtin = PreviewModelFixture.resource(DEFAULT_MODEL).getParent().getParent();
        var paths = AssetPaths.localOnly(temp, temp.resolve("config"), builtin);
        var models = Files.createDirectories(paths.modelsRoot());
        var model = models.resolve(sample == Sample.STANDALONE ? "preview" : "preview.mxc");
        if (sample == Sample.STANDALONE)
            PreviewModelFixture.copyRawSource(model);
        else
            PreviewModelFixture.writeFrom(alex, model, sample);

        var packaged = BuiltinModelIndex.read(PreviewModelFixture.resource("/assets/ysm/builtin-index.json"));
        var defaultPath = CatalogLocation.BUILTIN_DEFAULT.path();
        var contract = BuiltinModelIndex.of(Map.of(defaultPath, packaged.require(defaultPath)));
        Hash256 container;
        try (var storage = ModelStorageInfra.open(paths);
            var builtins = BuiltinModelCatalog.open(contract, builtin, ContentStorageBinding.builtin(storage.local()));
            var catalog = new ReloadableModelCatalog(storage, ModelCatalogSources.reloadableSources(paths), builtins);
            var projection = new ClientCatalogProjection(catalog)) {
            catalog.activate();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (catalog.busy() && System.nanoTime() < deadline) {
                catalog.tick();
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
            assertFalse(catalog.busy(), "Local catalog did not finish activation");
            projection.adoptLocalPublication();
            var snapshot = catalog.current();
            var location = new CatalogLocation(MODEL_LOCATION.root(), model.getFileName().toString());
            var id = snapshot.byLocation().get(location);
            assertNotNull(id, () -> "Local model admission missing for " + location + ": " + snapshot.report());
            var content = assertInstanceOf(ManagedContainer.class, snapshot.byModelId().get(id).binding().content());
            assertTrue(projection.contains(id));
            container = content.representation().containerId();
            var page = new PreviewPageFixture(projection, null, id, generation);
            try (page) {
                check.run(content, model, page);
                assertEquals(0, page.transport.requests());
            }
            page.assertReleased();
            storage.tick(TimeUnit.SECONDS.toNanos(1));
            var usage = storage.remote().cache().remoteIndex().execute((db, token) -> db.readUsage(container, token));
            assertTrue(usage.succeeded(), usage::toString);
            assertEquals(List.of(), usage.rows());
        }
        assertEquals(List.of(), RemoteUsageProbe.reopenedUsage(temp, container));
    }

    private void withWarmPage(Sample sample, long expectedUsage, RemoteCheck check) throws Exception {
        var model = PreviewModelFixture.writeFrom(alex, temp.resolve("preview.mxc"), sample);
        var source = ManagedContainer.openDirect(model, MODEL_LOCATION);
        var usageRoot = temp.resolve("usage");
        var identity = source.representation().identity();
        var container = identity.containerId();
        try (var sourceRepresentation = source.representation()) {
            ChunkInfo chunk = sample == Sample.STANDALONE ? null : assertStoredNamedChunk(sample, source);
            try (var usage = new RemoteUsageProbe(usageRoot); var store = usage.openStore(); var written = store
                .commitMetadataPrefix(identity, sourceRepresentation.metadataPrefix().orElseThrow()).representation()) {
                if (chunk != null) {
                    store.publishChunk(chunk, sample.storedBytes());
                    usage.awaitWrites();
                }
                usage.seed(container, PRIOR_USAGE);
            }

            try (var usage = new RemoteUsageProbe(usageRoot); var store = usage.openStore();
                var catalogs = ClientCatalogScenarioHarness.open(temp.resolve("catalog"), intrinsic, List.of())) {
                var content = store.probeMetadata(identity).orElseThrow();
                try (var remoteRepresentation = content.representation()) {
                    Path chunkFile = null;
                    if (chunk == null) {
                        assertNoNamedPreview(source);
                        assertEquals(PreviewSource.UNSPECIFIED, content.modelFile().getThumbnailPreviewSource());
                    } else {
                        chunkFile = usage.committedChunkPath(chunk);
                        assertArrayEquals(sample.storedBytes(), Files.readAllBytes(chunkFile));
                    }
                    assertEquals(List.of(PRIOR_USAGE), usage.usage(container));
                    usage.setClock(FIRST_DISPLAY);
                    var session = ColdPreviewPageFixture.publishSession(catalogs, content);
                    var page = new PreviewPageFixture(catalogs.manager(), session, content.modelId(), null);
                    try (page) {
                        check.run(new RemotePageContext(source, content, session, usage, usageRoot, chunkFile), page);
                        session.drainPreviewObservations();
                        assertEquals(List.of(expectedUsage), usage.usage(container));
                    } finally {
                        session.close();
                    }
                    page.assertReleased();
                }
            }
        }
        assertEquals(List.of(expectedUsage), RemoteUsageProbe.reopenedUsage(usageRoot, container));
    }

    private static void assertFirstRemoteClaim(RemotePageContext remote, PreviewPageFixture page) throws IOException {
        var container = remote.identity().containerId();
        assertEquals(0, page.transport.requests());
        assertEquals(List.of(PRIOR_USAGE), remote.usage().usage(container));
        assertEquals(List.of(PRIOR_USAGE), RemoteUsageProbe.reopenedUsage(remote.usageRoot(), container));
        var first = page.image.texture();
        assertNotNull(first);
        assertEquals(List.of(FIRST_DISPLAY), remote.usage().usage(container));
        assertEquals(List.of(FIRST_DISPLAY), RemoteUsageProbe.reopenedUsage(remote.usageRoot(), container));
        remote.usage().setClock(REPEAT_DISPLAY);
        assertSame(first, page.image.texture());
        assertEquals(List.of(FIRST_DISPLAY), remote.usage().usage(container));
    }

    private static void assertUnchangedRemoteObservation(RemotePageContext remote, boolean observedAbsent, Path broken)
        throws IOException {
        var identity = remote.identity();
        remote.session().drainPreviewObservations();
        assertEquals(observedAbsent, remote.session().previewAbsent(identity));
        assertEquals(List.of(PRIOR_USAGE), remote.usage().usage(identity.containerId()));
        assertArrayEquals(BAD_MEDIA, Files.readAllBytes(broken));
    }

    private static ChunkInfo assertStoredNamedChunk(Sample sample, ManagedContainer content) throws IOException {
        var chunk = previewChunk(content);
        assertNotNull(chunk);
        assertEquals(PreviewSource.RAW, content.modelFile().getThumbnailPreviewSource());
        assertEquals(sample.width() << 16 | sample.height(), chunk.decodeSize());
        assertEquals(sample.encoding(), chunk.encoding());
        assertArrayEquals(sample.storedBytes(), content.chunks().readStoredVerifiedBytes(chunk));
        return chunk;
    }

    private static void assertNoNamedPreview(ManagedContainer content) {
        assertEquals(PreviewSource.UNSPECIFIED, content.modelFile().getThumbnailPreviewSource());
        assertNull(previewChunk(content));
    }

    private static void installStandalone(ContentStorageBinding binding, Hash256 container) throws IOException {
        try (var preview = PreviewStore.decode(Sample.STANDALONE.storedBytes())) {
            binding.previews().commit(container, preview, AtomicSharedCache.AtomicReplacement::run);
        }
    }

    private static Path writeBrokenStandalone(ContentStorageBinding binding, Hash256 container, boolean remote)
        throws IOException {
        var file =
            TestCacheFiles.path(binding.region().root(), ExactKind.PREVIEW, container.toString(), remote, BAD_MEDIA);
        Files.write(file, BAD_MEDIA);
        return file;
    }

    @FunctionalInterface
    private interface LocalCheck {
        void run(ManagedContainer content, Path sourceFile, PreviewPageFixture page) throws Exception;
    }

    @FunctionalInterface
    private interface RemoteCheck {
        void run(RemotePageContext context, PreviewPageFixture page) throws Exception;
    }

    private record RemotePageContext(ManagedContainer source, RemoteModelContent content, ClientModelSession session,
        RemoteUsageProbe usage, Path usageRoot, Path chunkFile) {
        private ModelFileIdentity identity() {
            return content.representation().identity();
        }
    }

    private enum DiskDamage {
        TRUNCATED, MOVED
    }
}
