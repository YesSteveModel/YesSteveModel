package com.elfmcys.ysm.model.resource.client.asset;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.BakeProfile;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.model.resource.client.render.FlightTestLoads;
import com.elfmcys.ysm.model.resource.client.render.ModelRenderTargetCache;
import com.elfmcys.ysm.model.resource.client.render.ModelRenderTargetLoader;
import com.elfmcys.ysm.model.resource.client.render.RenderTargetKey;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.schema.model.ModelFileConstant;
import com.elfmcys.ysm.model.catalog.ClientCatalogScenarioHarness;
import com.elfmcys.ysm.model.catalog.content.CatalogContentBinding;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.resource.client.preview.ClientPreviewGenerator;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelContent;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelStore;
import com.elfmcys.ysm.model.resource.client.remote.RemoteUsageProbe;
import com.elfmcys.ysm.model.resource.server.ServerResourceRuntime;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.session.client.state.ActivationSnapshot;
import com.elfmcys.ysm.model.session.client.state.PublicationEntry;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelExporter;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.PreviewStore;
import com.elfmcys.ysm.model.storage.PreviewStorage;
import com.elfmcys.ysm.model.storage.TestCacheFiles;
import com.elfmcys.ysm.model.storage.TestPreviews;
import com.elfmcys.ysm.natives.storage.NativeArtifactIndex.ExactKind;
import com.elfmcys.ysm.network.forge.ClientPresentationTransportFixture;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import com.elfmcys.ysm.network.session.SessionMode;
import com.elfmcys.ysm.proto.mixel.manifest.info.PreviewSource;
import com.elfmcys.ysm.proto.network.PresentationDelivery;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class ClientRemotePreviewRepositoryTest {
    private static final byte[] BAD_MEDIA = {1, 2, 3};
    private static final byte[] STANDALONE_PNG = Base64.getDecoder()
        .decode("iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAYAAAD0In+KAAAADklEQVR4nGP4z8DwHwQBEPgD/U6VwW8AAAAASUVORK5CYII=");
    private static final long PRIOR_USAGE = 22;
    private static final long DISPLAY_USAGE = 125;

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
    @CsvSource({"HEALTHY, false", "HEALTHY, true", "COLD, false", "COLD, true", "TRUNCATED, false", "TRUNCATED, true",
        "MISSING_FILE, false", "MISSING_FILE, true"})
    void embeddedPreviewRequiresItsExactChunk(EmbeddedCache state, boolean standaloneAvailable) throws Exception {
        var usageRoot = temp.resolve("usage");
        Hash256 container;
        long expectedUsage = PRIOR_USAGE;
        try (var usage = new RemoteUsageProbe(usageRoot); var fixture = new Fixture(temp, ignored -> {
        }, usage)) {
            var request = fixture.request(true);
            var identity = request.content.representation().identity();
            container = identity.containerId();
            var chunk = request.content.modelFile().getFileView().getAssetView()
                .getChunkInfo(ModelFileConstant.THUMB_BUTTON_CHUNK_NAME);
            assertNotNull(chunk);
            usage.seed(container, PRIOR_USAGE);
            usage.setClock(DISPLAY_USAGE);
            if (standaloneAvailable)
                installStandalonePreview(request);
            if (state != EmbeddedCache.COLD) {
                var bytes = fixture.embedded.chunks().readStoredVerifiedBytes(chunk);
                fixture.store.publishChunk(chunk, bytes);
                usage.awaitWrites();
                var file = usage.committedChunkPath(chunk);
                assertArrayEquals(bytes, Files.readAllBytes(file));
                if (state == EmbeddedCache.TRUNCATED)
                    Files.write(file, new byte[] {1});
                if (state == EmbeddedCache.MISSING_FILE)
                    Files.delete(file);
            }
            try (var page = new RemotePreviewPage(fixture, request)) {
                page.advanceUntil(() -> request.transport.requests() != 0 || page.resolved());
                assertEquals(state == EmbeddedCache.COLD ? 1 : 0, request.transport.requests());
                assertFalse(page.image.absent());
                assertEquals(List.of(PRIOR_USAGE), usage.usage(container));
                switch (state) {
                    case HEALTHY -> {
                        page.assertDisplayed(1);
                        expectedUsage = DISPLAY_USAGE;
                    }
                    case COLD -> {
                        assertNull(page.image.failure());
                        assertTrue(page.image.loading());
                        page.assertUndelivered();
                    }
                    case TRUNCATED -> {
                        page.assertContentFailure();
                        page.assertUndelivered();
                    }
                    case MISSING_FILE -> {
                        assertInstanceOf(NoSuchFileException.class, page.image.failure());
                        assertFalse(page.image.loading());
                        page.assertUndelivered();
                    }
                }
                request.session.drainPreviewObservations();
                assertFalse(request.session.previewAbsent(identity));
                assertEquals(List.of(expectedUsage), usage.usage(container));
            }
        }
        assertEquals(List.of(expectedUsage), RemoteUsageProbe.reopenedUsage(usageRoot, container));
    }

    @ParameterizedTest
    @CsvSource({"false, MISS", "false, INVALID", "false, HIT", "true, MISS", "true, INVALID", "true, HIT"})
    void ordinaryPreviewClassifiesNetworkRepliesByTheirDeclaredSource(boolean embedded, PreviewReply reply)
        throws Exception {
        var usageRoot = temp.resolve("usage");
        Hash256 container;
        long expectedUsage = reply == PreviewReply.HIT ? DISPLAY_USAGE : PRIOR_USAGE;
        try (var usage = new RemoteUsageProbe(usageRoot); var fixture = new Fixture(temp, ignored -> {
        }, usage)) {
            var request = fixture.request(embedded);
            var identity = request.content.representation().identity();
            container = identity.containerId();
            usage.seed(container, PRIOR_USAGE);
            usage.setClock(DISPLAY_USAGE);
            var truncated = Arrays.copyOf(previewBytes(), 40);
            if (!embedded && reply == PreviewReply.INVALID) {
                var root = request.content.storageBinding().region().root();
                Files.write(TestCacheFiles.path(root, ExactKind.PREVIEW, container.toString(), true, truncated),
                    truncated);
            }
            try (var page = new RemotePreviewPage(fixture, request)) {
                page.advanceUntil(() -> request.transport.requests() != 0 || page.resolved());
                assertEquals(1, request.transport.requests());
                assertTrue(page.image.loading());
                assertFalse(page.resolved());
                var data = switch (reply) {
                    case MISS -> new byte[0];
                    case INVALID -> truncated;
                    case HIT -> embedded ? previewBytes() : STANDALONE_PNG.clone();
                };
                request.transport.preview(0, 0, true,
                    reply == PreviewReply.MISS ? PresentationDelivery.ABSENT : PresentationDelivery.DATA, data);
                page.advanceUntil(page::resolved);
                assertEquals(List.of(PRIOR_USAGE), usage.usage(container));
                var absent = !embedded && reply != PreviewReply.HIT;
                assertEquals(absent, page.image.absent());
                if (reply == PreviewReply.HIT) {
                    page.assertDisplayed(embedded ? 1 : 2);
                } else {
                    if (embedded && reply == PreviewReply.INVALID)
                        page.assertContentFailure();
                    else if (embedded)
                        assertNotNull(page.image.failure());
                    else
                        assertNull(page.image.failure());
                    page.assertUndelivered();
                }
                request.session.drainPreviewObservations();
                assertEquals(absent, request.session.previewAbsent(identity));
                assertEquals(List.of(expectedUsage), usage.usage(container));
            }
        }
        assertEquals(List.of(expectedUsage), RemoteUsageProbe.reopenedUsage(usageRoot, container));
    }

    @Test
    void standalonePreviewWithoutAnEmbeddedDeclarationCanBeDisplayedFromDisk() throws Exception {
        var usageRoot = temp.resolve("usage");
        Hash256 container;
        try (var usage = new RemoteUsageProbe(usageRoot); var fixture = new Fixture(temp, ignored -> {
        }, usage)) {
            var request = fixture.request(false);
            container = request.content.representation().containerId();
            usage.seed(container, PRIOR_USAGE);
            usage.setClock(DISPLAY_USAGE);
            installStandalonePreview(request);
            try (var page = new RemotePreviewPage(fixture, request)) {
                page.advanceUntil(() -> request.transport.requests() != 0 || page.resolved());
                assertEquals(0, request.transport.requests());
                assertEquals(List.of(PRIOR_USAGE), usage.usage(container));
                page.assertDisplayed(2);
                assertFalse(page.image.absent());
                assertEquals(List.of(DISPLAY_USAGE), usage.usage(container));
            }
        }
        assertEquals(List.of(DISPLAY_USAGE), RemoteUsageProbe.reopenedUsage(usageRoot, container));
    }

    @Test
    void onlyDisplayedRemoteImagesRecordUseAndAvailabilityOnlyRevokesMissingOutcomes() throws Exception {
        var usageRoot = temp.resolve("usage");
        Hash256 displayed;
        try (var usage = new RemoteUsageProbe(usageRoot); var fixture = new Fixture(temp, ignored -> {
        }, usage)) {
            displayed = null;
            for (var result : List.of("skip", "cancel", "absent", "invalid", "data")) {
                var request = fixture.request(false);
                var identity = request.content.representation().identity();
                var container = identity.containerId();
                var repository = fixture.repository(request, Function.identity(), Runnable::run);
                var residents = new ResidentImagesTest.Fixture();
                try (var page = new PageImages(new ClientAssetBatch(repository.openBatch()), residents.owner)) {
                    if (result.equals("skip")) {
                        page.advance(true, true);
                        assertEquals(0, request.transport.requests());
                        assertTrue(usage.usage(container).isEmpty());
                        continue;
                    }
                    var image = page.preview(request.content.modelId());
                    page.advance(true, true);
                    assertEquals(1, request.transport.requests());
                    request.session.invalidatePreview(identity);
                    if (result.equals("cancel")) {
                        page.close();
                    } else {
                        boolean absent = result.equals("absent");
                        request.transport.preview(0, 0, true,
                            absent ? PresentationDelivery.ABSENT : PresentationDelivery.DATA,
                            absent ? new byte[0] : result.equals("data") ? previewBytes() : BAD_MEDIA);
                        page.advance(false, false);
                    }
                    assertTrue(usage.usage(container).isEmpty());
                    if (result.equals("data")) {
                        displayed = container;
                        assertTrue(image.ready());
                        assertTrue(usage.usage(container).isEmpty());
                        assertNotNull(image.texture());
                        assertEquals(List.of(100L), usage.usage(container));
                        usage.setClock(150);
                        assertNotNull(image.texture());
                        assertEquals(List.of(100L), usage.usage(container));
                        image.close();
                        assertNull(image.texture());
                        image.reopen();
                        page.advance(false, false);
                        assertTrue(image.ready());
                        assertNotNull(image.texture());
                        assertEquals(List.of(150L), usage.usage(container));
                        usage.setClock(60);
                        image.close();
                        image.reopen();
                        page.advance(false, false);
                        assertNotNull(image.texture());
                        assertEquals(List.of(150L), usage.usage(container));
                    } else {
                        assertFalse(image.absent());
                        assertFalse(image.ready());
                        assertNull(image.failure());
                        assertNull(image.texture());
                        assertTrue(usage.usage(container).isEmpty());
                    }
                    assertEquals(1, request.transport.requests());
                }
            }
        }
        assertNotNull(displayed);
        assertEquals(List.of(150L), RemoteUsageProbe.reopenedUsage(usageRoot, displayed));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRepairNoticeInvalidatesAnUnavailableImageWhileItsMembersModelFlightCompletes(boolean badImage)
        throws Exception {
        if (ClientConfig.MODEL_RETENTION_COUNT == null)
            ClientConfig.init().setConfig(CommentedConfig.inMemory());
        var scheduler = new ClientResourceScheduler(2);
        try (var fixture = new Fixture(temp); var cache = new ModelRenderTargetCache(scheduler)) {
            var request = fixture.request(false);
            var content = request.content;
            var projection = fixture.catalogs.manager();
            var publication = projection.member(content.modelId());
            var profile = new BakeProfile("preview-notice");
            var model = new ResourceRequest(content.modelId(), "player", "", profile);
            var done = new CompletableFuture<ModelRenderTargetLoader.LoadResult>();
            var residents = new ResidentImagesTest.Fixture();
            var repository = fixture.repository(request, Function.identity(), Runnable::run);
            try (
                var lease = cache.getOrStartOffline(model, content, new RenderTargetKey("player", "", profile),
                    (work, complete) -> done.whenComplete(complete),
                    (identity, key, query) -> projection.snapshot().find(query.modelId()).orElseThrow()
                        .displayRepresentation().identity().equals(identity),
                    request.session, WorkPriority.BACKGROUND);
                var page = new PageImages(new ClientAssetBatch(repository.openBatch()), residents.owner)) {
                var image = page.preview(content.modelId());
                page.advance(true, true);
                assertInstanceOf(AcquireResult.Pending.class, lease.poll());
                var identity = content.representation().identity();
                request.session.invalidatePreview(identity);
                request.transport.preview(0, 0, true,
                    badImage ? PresentationDelivery.DATA : PresentationDelivery.ABSENT,
                    badImage ? BAD_MEDIA : new byte[0]);
                page.advance(false, false);
                assertFalse(image.absent());
                assertNull(image.failure());
                assertEquals(1, request.transport.requests());
                assertSame(publication, projection.member(content.modelId()));
                assertTrue(lease.isCurrent(model));
                assertInstanceOf(AcquireResult.Pending.class, lease.poll());
                done.complete(FlightTestLoads.candidate(content));
                cache.tick();
                assertEquals(content.modelId(),
                    assertInstanceOf(AcquireResult.Ready.class, lease.poll()).target().modelHash());
            }
        } finally {
            scheduler.shutdown();
            scheduler.awaitTermination();
        }
    }

    @Test
    void remoteManifestControlsBadMediaDespiteAnOppositeLocalRepresentation() throws Exception {
        try (var fixture = new Fixture(temp)) {
            assertEquals(fixture.standalone.representation().modelId(), fixture.embedded.representation().modelId());
            for (var embedded : List.of(false, true)) {
                var request = fixture.request(embedded);
                var exact = embedded ? fixture.standalone : fixture.embedded;
                var workers = new QueuedWorkers();
                var repository = fixture.repository(request, ignored -> exact, workers);
                try (var page = repository.openBatch()) {
                    var preview = page.imageRequest(request.content.modelId(), ModelAssetSelector.preview()).acquire();
                    var icon = page
                        .imageRequest(request.content.modelId(),
                            ModelAssetSelector.presentation(ModelAssetSelector.PresentationAsset.AUTHOR_AVATAR, 0))
                        .acquire();
                    workers.runNext();
                    page.submit();
                    page.advance();
                    request.transport.preview(0, 0, true, PresentationDelivery.DATA, BAD_MEDIA);
                    page.advance();
                    request.transport.icon(1, fixture.avatar(request));
                    page.advance();
                    while (!workers.tasks.isEmpty())
                        workers.runNext();
                    page.advance();
                    try (var image =
                        ((com.elfmcys.ysm.natives.image.ImageSource)((PreviewResult.Data)icon.poll()).image()).open();
                        var decoded = image.decodeToBuffer()) {
                        assertTrue(decoded.size() > 0);
                    }
                    if (embedded) {
                        var failure = assertThrows(CompletionException.class, preview::poll);
                        assertEquals(AssetLoadException.Reason.CONTENT,
                            assertInstanceOf(AssetLoadException.class, rootCause(failure)).reason());
                        request.session.drainPreviewObservations();
                        assertFalse(request.session.previewAbsent(request.content.representation().identity()));
                    } else {
                        assertInstanceOf(PreviewResult.Absent.class, preview.poll());
                        request.session.drainPreviewObservations();
                        assertTrue(request.session.previewAbsent(request.content.representation().identity()));
                    }
                    assertTrue(
                        fixture.previews.load(request.content.representation().identity().containerId()).isEmpty());
                    assertInstanceOf(ActivationSnapshot.Ready.class,
                        request.session.activationSnapshot().orElseThrow().entries().get(request.content.modelId()));
                }
                if (!embedded) {
                    try (var next = repository.openBatch()) {
                        var preview =
                            next.imageRequest(request.content.modelId(), ModelAssetSelector.preview()).acquire();
                        next.submit();
                        next.advance();
                        assertInstanceOf(PreviewResult.Absent.class, preview.poll());
                        assertEquals(1, request.transport.requests());
                    }
                }
            }
        }
    }

    @Test
    void standaloneAbsenceUsesTheRequestObservationAndOnlyTheSessionSuppressesItsNextRequest() throws Exception {
        try (var fixture = new Fixture(temp)) {
            var request = fixture.request(false);
            var identity = request.content.representation().identity();
            var repository = fixture.repository(request, Function.identity(), Runnable::run);
            try (var page = repository.openBatch()) {
                var preview = page.imageRequest(request.content.modelId(), ModelAssetSelector.preview()).acquire();
                page.submit();
                page.advance();
                assertEquals(1, request.transport.requests());
                request.transport.preview(0, 0, true, PresentationDelivery.ABSENT, new byte[0]);
                assertFalse(request.session.previewAbsent(identity));
                page.advance();
                assertInstanceOf(PreviewResult.Absent.class, preview.poll());
                assertFalse(request.session.previewAbsent(identity));
                request.session.drainPreviewObservations();
                assertTrue(request.session.previewAbsent(identity));
            }
            try (var page = repository.openBatch()) {
                var preview = page.imageRequest(request.content.modelId(), ModelAssetSelector.preview()).acquire();
                page.submit();
                page.advance();
                assertInstanceOf(PreviewResult.Absent.class, preview.poll());
                assertEquals(1, request.transport.requests());
            }
            request.session.invalidatePreview(identity);
            try (var page = repository.openBatch()) {
                var preview = page.imageRequest(request.content.modelId(), ModelAssetSelector.preview()).acquire();
                page.submit();
                page.advance();
                assertEquals(2, request.transport.requests());
                request.session.invalidatePreview(identity);
                request.transport.preview(0, 0, true, PresentationDelivery.ABSENT, new byte[0]);
                page.advance();
                assertSame(PreviewResult.Discarded.INSTANCE, preview.poll());
                request.session.drainPreviewObservations();
                assertFalse(request.session.previewAbsent(identity));
            }
        }
    }

    @Test
    void embeddedAbsentIsRejectedBeforeTheSessionRecordsAbsence() throws Exception {
        try (var fixture = new Fixture(temp)) {
            var request = fixture.request(true);
            try (var page = fixture.repository(request, ignored -> fixture.standalone, Runnable::run).openBatch()) {
                var preview = page.imageRequest(request.content.modelId(), ModelAssetSelector.preview()).acquire();
                page.submit();
                page.advance();
                request.transport.preview(0, 0, true, PresentationDelivery.ABSENT, new byte[0]);
                page.advance();
                assertThrows(CompletionException.class, preview::poll);
                request.session.drainPreviewObservations();
                assertFalse(request.session.previewAbsent(request.content.representation().identity()));
            }
        }
    }

    @Test
    void aTruncatedImageWithAReadableHeaderIsAbsentOnlyAfterFullDecoderRejection() throws Exception {
        try (var fixture = new Fixture(temp)) {
            var truncated = java.util.Arrays.copyOf(previewBytes(), 40);
            try (var image = com.elfmcys.ysm.natives.image.Image
                .probe(com.elfmcys.ysm.buffer.ArrayBuffer.borrow(truncated).shareNative())) {
                assertEquals(1, image.width());
                assertThrows(java.io.UnsupportedEncodingException.class, image::decodeToBuffer);
            }
            var request = fixture.request(false);
            try (var page = fixture.repository(request, Function.identity(), Runnable::run).openBatch()) {
                var preview = page.imageRequest(request.content.modelId(), ModelAssetSelector.preview()).acquire();
                page.submit();
                page.advance();
                request.transport.preview(0, 0, true, PresentationDelivery.DATA, truncated);
                page.advance();
                assertInstanceOf(PreviewResult.Absent.class, preview.poll());
                request.session.drainPreviewObservations();
                assertTrue(request.session.previewAbsent(request.content.representation().identity()));
                assertTrue(fixture.previews.load(request.content.representation().identity().containerId()).isEmpty());
            }
        }
    }

    @Test
    void notificationMemberReplacementAndCloseGateEachPendingResult() throws Exception {
        try (var fixture = new Fixture(temp)) {
            for (var event : List.of("notification", "member", "close")) {
                for (var afterDecode : List.of(false, true)) {
                    var request = fixture.request(false);
                    var workers = new QueuedWorkers();
                    var repository = fixture.repository(request, Function.identity(), workers);
                    try (var page = repository.openBatch()) {
                        var preview =
                            page.imageRequest(request.content.modelId(), ModelAssetSelector.preview()).acquire();
                        var blocker =
                            page.imageRequest(request.content.modelId(), ModelAssetSelector.preview()).acquire();
                        page.submit();
                        page.advance();
                        var original =
                            request.session.observePreview(request.content.representation().identity()).orElseThrow();
                        request.transport.preview(0, 0, true, PresentationDelivery.DATA, BAD_MEDIA);
                        page.advance();
                        request.transport.preview(1, 0, true, PresentationDelivery.DATA, previewBytes());
                        page.advance();
                        if (afterDecode) {
                            workers.runNext();
                            page.advance();
                            request.session.drainPreviewObservations();
                            assertTrue(request.session.previewAbsent(request.content.representation().identity()));
                            assertInstanceOf(PreviewResult.Absent.class, preview.poll());
                        }
                        switch (event) {
                            case "notification" ->
                                request.session.invalidatePreview(request.content.representation().identity());
                            case "member" -> {
                                request.session.publishPublication(
                                    new RemotePublicationSnapshot(List.of(), Set.of(), List.of(), Map.of()));
                                request.session.publishPublication(request.publication);
                            }
                            case "close" -> request.session.close();
                            default -> throw new AssertionError(event);
                        }
                        assertFalse(request.session.previewObservationCurrent(original));
                        while (!workers.tasks.isEmpty()) {
                            workers.runNext();
                            page.advance();
                        }
                        if (afterDecode)
                            assertInstanceOf(PreviewResult.Absent.class, preview.poll());
                        else
                            assertSame(PreviewResult.Discarded.INSTANCE, preview.poll(), event + " beforeDecode");
                        request.session.drainPreviewObservations();
                        assertFalse(request.session.previewAbsent(request.content.representation().identity()));
                        if (event.equals("notification"))
                            assertInstanceOf(PreviewResult.Data.class, blocker.poll());
                        else
                            assertSame(PreviewResult.Discarded.INSTANCE, blocker.poll());
                    }
                }
            }
        }
    }

    @Test
    void oneDecodedImageIsDeliveredWhileAnotherBatchMemberIsPending() throws Exception {
        try (var fixture = new Fixture(temp); var owner = new com.elfmcys.ysm.model.storage.PreviewPixels.Owner()) {
            var request = fixture.request(false);
            var decoding = new ArrayList<CompletableFuture<com.elfmcys.ysm.natives.image.ImageInput>>();
            var repository = new ClientAssetRepository(fixture.catalogs.manager(), request.transport::fetcher,
                Function.identity(), fixture.previews, Runnable::run,
                ignored -> CompletableFuture.failedFuture(new IOException("Unused local preview")),
                ignored -> CompletableFuture.completedFuture(Optional.empty()), () -> request.session,
                (content, bytes) -> {
                    var result = new CompletableFuture<com.elfmcys.ysm.natives.image.ImageInput>();
                    decoding.add(result);
                    return result;
                });
            try (var page = repository.openBatch()) {
                var first = page.imageRequest(request.content.modelId(), ModelAssetSelector.preview()).acquire();
                var second = page.imageRequest(request.content.modelId(), ModelAssetSelector.preview()).acquire();
                page.submit();
                page.advance();
                request.transport.preview(0, 0, true, PresentationDelivery.DATA, previewBytes());
                page.advance();
                request.transport.preview(1, 0, true, PresentationDelivery.DATA, previewBytes());
                page.advance();
                assertEquals(2, decoding.size());
                try (var pending = TestPreviews.pending()) {
                    decoding.get(0).complete(pending.verify(owner, true));
                    page.advance();
                    assertNotNull(first.poll(), "A completed image cannot wait for the rest of its pixel cohort");
                    assertNull(second.poll());
                    var accepted = (PreviewStore.EncodedPreview)((PreviewResult.Data)first.poll()).image();
                    try (var pixels = accepted.takePixels()) {
                        pixels.borrow(bytes -> assertEquals(4, bytes.remaining()));
                    }
                    decoding.get(1).complete(pending.verify(owner, true));
                    page.advance();
                    assertInstanceOf(PreviewResult.Data.class, second.poll());
                }
            }
        }
    }

    @Test
    void incompleteOrOverlappingTransportDoesNotBecomeMediaAbsence() throws Exception {
        try (var fixture = new Fixture(temp)) {
            var overlapping = fixture.request(false);
            var overlappingWorkers = new QueuedWorkers();
            try (var page = fixture.repository(overlapping, Function.identity(), overlappingWorkers).openBatch()) {
                var preview = page.imageRequest(overlapping.content.modelId(), ModelAssetSelector.preview()).acquire();
                page.submit();
                page.advance();
                overlapping.transport.preview(0, 0, false, PresentationDelivery.DATA, new byte[] {1, 2});
                page.advance();
                overlapping.transport.preview(0, 1, true, PresentationDelivery.DATA, new byte[] {3});
                page.advance();
                assertThrows(CompletionException.class, preview::poll);
                assertTrue(overlappingWorkers.tasks.isEmpty());
                assertFalse(overlapping.session.previewAbsent(overlapping.content.representation().identity()));
            }
            var request = fixture.request(false);
            var workers = new QueuedWorkers();
            try (var page = fixture.repository(request, Function.identity(), workers).openBatch()) {
                var preview = page.imageRequest(request.content.modelId(), ModelAssetSelector.preview()).acquire();
                page.submit();
                page.advance();
                request.transport.preview(0, 1, true, PresentationDelivery.DATA, BAD_MEDIA);
                page.advance();
                assertNull(preview.poll());
                assertTrue(workers.tasks.isEmpty());
                page.close();
                assertSame(PreviewResult.Discarded.INSTANCE, preview.poll());
                request.session.drainPreviewObservations();
                assertFalse(request.session.previewAbsent(request.content.representation().identity()));
            }
        }
    }

    @Test
    void pageCloseAndWorkerRejectionDoNotCreateAbsence() throws Exception {
        try (var fixture = new Fixture(temp)) {
            var request = fixture.request(false);
            var workers = new QueuedWorkers();
            try (var page = fixture.repository(request, Function.identity(), workers).openBatch()) {
                var preview = page.imageRequest(request.content.modelId(), ModelAssetSelector.preview()).acquire();
                page.submit();
                page.advance();
                request.transport.preview(0, 0, true, PresentationDelivery.DATA, BAD_MEDIA);
                page.advance();
                page.close();
                workers.runNext();
                page.advance();
                assertSame(PreviewResult.Discarded.INSTANCE, preview.poll());
                request.session.drainPreviewObservations();
                assertFalse(request.session.previewAbsent(request.content.representation().identity()));
            }
            var rejected = fixture.request(false);
            try (var page = fixture.repository(rejected, Function.identity(), command -> {
                throw new java.util.concurrent.RejectedExecutionException("Worker unavailable");
            }).openBatch()) {
                var preview = page.imageRequest(rejected.content.modelId(), ModelAssetSelector.preview()).acquire();
                page.submit();
                page.advance();
                rejected.transport.preview(0, 0, true, PresentationDelivery.DATA, BAD_MEDIA);
                page.advance();
                assertThrows(CompletionException.class, preview::poll);
                assertFalse(rejected.session.previewAbsent(rejected.content.representation().identity()));
            }
        }
    }

    @Test
    void remoteValidatedPersistenceInvalidatesServerBytesAndOptionalFailurePreservesThem() throws Exception {
        for (var persist : List.of(true, false)) {
            var owner = new AtomicReference<ServerResourceRuntime>();
            var storeRef = new AtomicReference<com.elfmcys.ysm.model.storage.PreviewStore>();
            var root = temp.resolve(Boolean.toString(persist));
            try (var fixture = new Fixture(root, id -> owner.get().invalidatePreview(storeRef.get(), id));
                var runtime = new ServerResourceRuntime(fixture.previews, failure -> fail(failure))) {
                storeRef.set(fixture.previews);
                owner.set(runtime);
                var request = fixture.request(false);
                var id = request.content.representation().containerId();
                var directory = Files.createDirectories(root.resolve("previews/previews"));
                var file = Files.write(directory.resolve(id + ".image"), BAD_MEDIA);
                var indexed = TestPreviews.index(root.resolve("previews"), id, file);
                try (var previous = acquire(runtime, request.content)) {
                    assertArrayEquals(BAD_MEDIA, copy(previous));
                    if (!persist) {
                        var staging = indexed.getParent().resolve("s");
                        Files.delete(staging);
                        Files.writeString(staging, "A file blocks optional persistence");
                    }
                    var expected = previewBytes();
                    try (var page = fixture.repository(request, Function.identity(), Runnable::run).openBatch()) {
                        var preview =
                            page.imageRequest(request.content.modelId(), ModelAssetSelector.preview()).acquire();
                        page.submit();
                        page.advance();
                        request.transport.preview(0, 0, true, PresentationDelivery.DATA, expected);
                        page.advance();
                        assertInstanceOf(PreviewResult.Data.class, preview.poll());
                    }
                    try (var current = acquire(runtime, request.content)) {
                        assertArrayEquals(persist ? expected : BAD_MEDIA, copy(current));
                        assertArrayEquals(BAD_MEDIA, copy(previous));
                    }
                }
            }
        }
    }

    private static ServerResourceRuntime.BytesLease acquire(ServerResourceRuntime runtime, ModelContent content)
        throws Exception {
        var result = runtime.acquirePreview(content);
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (result.state() == ServerResourceRuntime.State.PENDING && System.nanoTime() < deadline) {
            runtime.tick();
            Thread.onSpinWait();
        }
        assertEquals(ServerResourceRuntime.State.READY, result.state());
        return result;
    }

    private static byte[] previewBytes() throws IOException {
        try (var preview = TestPreviews.blank()) {
            return preview.bytes();
        }
    }

    private static void installStandalonePreview(Request request) throws IOException {
        try (var decoded = PreviewStore.decode(STANDALONE_PNG)) {
            request.content.storageBinding().previews().commit(request.content.representation().containerId(), decoded,
                AtomicSharedCache.AtomicReplacement::run);
        }
    }

    private static byte[] copy(ServerResourceRuntime.BytesLease lease) {
        var target = ByteBuffer.allocate(lease.size());
        lease.copyTo(0, target);
        return target.array();
    }

    private static Throwable rootCause(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) {
            failure = failure.getCause();
        }
        return failure;
    }

    private static final class QueuedWorkers implements Executor {
        private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();

        @Override
        public void execute(Runnable command) {
            tasks.add(command);
        }

        private void runNext() {
            tasks.remove().run();
        }
    }

    private record Request(RemoteModelContent content, ClientModelSession session,
        RemotePublicationSnapshot publication, ClientPresentationTransportFixture transport) {
    }

    private enum EmbeddedCache {
        HEALTHY, COLD, TRUNCATED, MISSING_FILE
    }

    private enum PreviewReply {
        MISS, INVALID, HIT
    }

    private static final class RemotePreviewPage implements AutoCloseable {
        private final ClientResourceScheduler scheduler = new ClientResourceScheduler(2);
        private final ResidentImagesTest.Fixture residents = new ResidentImagesTest.Fixture();
        private final ClientPreviewGenerator previews;
        private final PageImages page;
        private final PageImages.Image image;

        private RemotePreviewPage(Fixture fixture, Request request) {
            var storage = PreviewStorage.routed();
            previews = new ClientPreviewGenerator(null, storage, (ignored, lease) -> {
                throw new AssertionError("Ordinary remote preview cannot render a model");
            }, Runnable::run, scheduler);
            var repository = new ClientAssetRepository(fixture.catalogs.manager(), request.transport::fetcher,
                Function.identity(), storage, scheduler.backgroundExecutor(), previews::resolveLocal,
                previews::probeRemote, () -> request.session, previews::resolveRemoteReply);
            page = new PageImages(new ClientAssetBatch(repository.openBatch()), residents.owner);
            image = page.preview(request.content.modelId());
        }

        private boolean resolved() {
            return image.ready() || image.absent() || image.failure() != null;
        }

        private void advanceUntil(BooleanSupplier complete) {
            var timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            do {
                previews.tick();
                page.advance(true, true);
                if (complete.getAsBoolean())
                    return;
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            } while (System.nanoTime() < timeout);
            fail("Timed out waiting for the preview page");
        }

        private void assertDisplayed(int width) {
            assertTrue(image.ready());
            assertNull(image.failure());
            assertNotNull(image.texture());
            assertEquals(1, residents.host.uploads);
            assertEquals(width, residents.host.pixels.get(0).width());
        }

        private void assertUndelivered() {
            assertFalse(image.ready());
            assertNull(image.texture());
            assertEquals(0, residents.host.uploads);
        }

        private void assertContentFailure() {
            assertEquals(AssetLoadException.Reason.CONTENT,
                assertInstanceOf(AssetLoadException.class, image.failure()).reason());
            assertFalse(image.loading());
        }

        @Override
        public void close() throws InterruptedException {
            try (previews; page) {
                // Withdraw the page before stopping its worker owner.
            } finally {
                scheduler.shutdown();
                scheduler.awaitTermination();
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final ClientCatalogScenarioHarness catalogs;
        private final RemoteModelStore store;
        private final ManagedContainer standalone;
        private final ManagedContainer embedded;
        private final PreviewStore previews;
        private final List<RemoteModelContent> contents = new ArrayList<>();

        private Fixture(Path root) throws Exception {
            this(root, ignored -> {
            });
        }

        private Fixture(Path root, Consumer<Hash256> storedObserver) throws Exception {
            this(root, storedObserver, null);
        }

        private Fixture(Path root, Consumer<Hash256> storedObserver, RemoteUsageProbe usage) throws Exception {
            var location = new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("fixture"));
            standalone = ManagedContainer.openDirect(alex, location);
            assertEquals(PreviewSource.UNSPECIFIED, standalone.modelFile().getThumbnailPreviewSource());
            final Path exported;
            try (var preview = TestPreviews.blank()) {
                exported = ModelExporter.export(standalone, preview, root.resolve("embedded.mxc"), null);
            }
            embedded = ManagedContainer.openDirect(exported, location);
            catalogs = ClientCatalogScenarioHarness.open(root.resolve("catalog"), intrinsic, List.of());
            catalogs.beginRemote();
            store = usage == null ? new RemoteModelStore(root.resolve("remote")) : usage.openStore();
            previews = new PreviewStore(root.resolve("previews"), com.elfmcys.ysm.testutil.DerivedStorageTestScope
                .track(new com.elfmcys.ysm.model.storage.AtomicSharedCache(root.resolve("previews"))), storedObserver);
        }

        private Request request(boolean declaresEmbedded) throws Exception {
            var source = declaresEmbedded ? embedded : standalone;
            final RemoteModelContent content;
            {
                var prefix = source.representation().metadataPrefix().orElseThrow();
                content = store.commitMetadataPrefix(source.representation().identity(), prefix);
            }
            contents.add(content);
            var location = new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("remote/fixture"));
            var record = new CatalogRecord(location, new CatalogContentBinding(content.modelId(), content));
            var entry = new PublicationEntry(content.representation().identity(),
                new HierarchyPath("local:remote/fixture"), CatalogAccess.PUBLIC, true);
            var publication = new RemotePublicationSnapshot(List.of(entry), Set.of(), List.of(), Map.of());
            var activation = new ActivationSnapshot(publication,
                Map.of(content.modelId(), new ActivationSnapshot.Ready(entry, record)));
            var session = new ClientModelSession(SessionMode.AUTO, true, CatalogSnapshot::empty);
            session.onServerHello(ProtocolVersion.CURRENT, false);
            session.commitAcceptedSession();
            session.publishFull(publication);
            session.publishActivation(activation);
            catalogs.manager().adopt(session);
            return new Request(content, session, publication, new ClientPresentationTransportFixture());
        }

        private ClientAssetRepository repository(Request request, Function<ModelContent, ModelContent> exact,
            Executor workers) {
            return new ClientAssetRepository(catalogs.manager(), request.transport::fetcher, exact, previews, workers,
                ignored -> CompletableFuture.failedFuture(new IOException("Unused local preview")),
                ignored -> CompletableFuture.completedFuture(Optional.empty()), () -> request.session);
        }

        private byte[] avatar(Request request) throws IOException {
            var view = request.content.representation().view();
            var image = view.getManifest().info().metadataUnsafe().authors().get(0).avatarUnsafe();
            var chunk = view.getFileView().blobChunkInfo(image.blobId());
            var source = view.getThumbnailPreviewSource() == PreviewSource.UNSPECIFIED ? standalone : embedded;
            {
                var bytes = source.chunks().readStoredVerified(chunk, BufferType.ARRAY);
                try (var array = bytes.copyArray()) {
                    return java.util.Arrays.copyOfRange(array.array(), array.arrayOffset(),
                        array.arrayOffset() + array.size());

                }
            }
        }

        @Override
        public void close() {
            contents.forEach(content -> content.representation().close());
            store.close();
            catalogs.close();
            embedded.representation().close();
            standalone.representation().close();
        }
    }
}
