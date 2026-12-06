package com.elfmcys.ysm.model.resource.client.asset;

import com.elfmcys.ysm.client.gui.button.CatalogCardImages;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.ClientCatalogScenarioHarness;
import com.elfmcys.ysm.model.catalog.content.CatalogContentBinding;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelContent;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelStore;
import com.elfmcys.ysm.model.resource.client.remote.RemotePresentationFetcher;
import com.elfmcys.ysm.model.session.client.state.ActivationSnapshot;
import com.elfmcys.ysm.model.session.client.state.PublicationEntry;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelExporter;
import com.elfmcys.ysm.model.storage.TestPreviews;
import com.elfmcys.ysm.natives.image.ImageInput;
import com.elfmcys.ysm.proto.mixel.manifest.info.PreviewSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises the production card image policy and repository; the host consumes uploads without GL. */
class CatalogCardImagesTest {
    private static Path intrinsic;
    private static Path sourceModel;
    private static Path model;

    @TempDir
    Path temp;

    @BeforeAll
    static void prepareModels(@TempDir Path root) throws Exception {
        intrinsic = parse("/assets/ysm/builtin/default/ysm.json", root.resolve("default"), true);
        sourceModel = parse("/assets/ysm/builtin/wine_fox/22_elf/ysm.json", root.resolve("source"), false);
        var content = ManagedContainer.openDirect(sourceModel,
            new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("source")));
        try (var preview = TestPreviews.blank()) {
            model = ModelExporter.export(content, preview, root.resolve("model.mxc"), null);
        } finally {
            content.representation().close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"pending", "ready", "failed", "remote-missing", "resident"})
    void initialEagerNeverCreatesPreviewDemandOrConsumesAnExistingResult(String sourceState) throws Exception {
        try (var f = new Fixture(temp, sourceState.equals("remote-missing")); var decorations = f.page();
            var previews = f.page()) {
            if (sourceState.equals("ready") || sourceState.endsWith("resident"))
                f.completeLocal();
            else if (sourceState.equals("failed"))
                f.local.completeExceptionally(new IllegalStateException("unreadable preview"));
            else if (sourceState.equals("remote-missing"))
                f.probe.complete(Optional.empty());
            if (sourceState.endsWith("resident")) {
                try (var prior = f.page()) {
                    var slot = prior.preview(f.id);
                    prior.advance(true, false);
                    assertNotNull(slot.texture());
                }
            }
            var before = f.counts();
            var card = new CatalogCardImages(decorations, f.id, false, false, true);
            card.advancePolicy(true, null);
            decorations.advanceAcquisition(true, true);
            card.advancePolicy(true, previews);
            prepare(card);
            assertTrue(card.preparations().isEmpty(), "eager must not create even an unacquired preview slot");
            assertNull(card.preview());
            assertFalse(card.previewLoading());
            assertFalse(card.previewAbsent());
            assertNull(card.failure());
            assertArrayEquals(before, f.counts(), "request, acquisition, decode and host work must all stay unchanged");
        }
    }

    @Test
    void eagerSkipDoesNotBecomeAbsenceAndTheNextNonEagerAdvanceCreatesALegitimateRequest() throws Exception {
        try (var f = new Fixture(temp, true); var decorations = f.page(); var previews = f.page()) {
            var card = new CatalogCardImages(decorations, f.id, false, false, true);
            card.advancePolicy(true, null);
            assertFalse(card.previewAbsent());
            assertNull(card.failure());
            assertEquals(0, f.probes);
            card.advancePolicy(false, previews);
            previews.advanceAcquisition(true, false);
            assertEquals(1, f.probes);
            assertEquals(0, f.transfers);
            assertTrue(card.previewLoading());
            assertFalse(card.previewAbsent());
            assertNull(card.preview());
            card.advancePolicy(true, null);
            assertFalse(card.previewLoading());
            assertFalse(card.previewAbsent());
            assertTrue(card.preparations().isEmpty());
            assertFalse(f.probe.isCancelled());
        }
    }

    @Test
    void retiringThePreviewBatchDiscardsLateAbsenceWithoutTouchingDecorations() throws Exception {
        try (var f = new Fixture(temp, true); var decorations = f.page(); var previews = f.page()) {
            f.probe.complete(Optional.empty());
            var card = new CatalogCardImages(decorations, f.id, false, false, false);
            card.advancePolicy(false, previews);
            previews.advanceAcquisition(true, true);
            assertEquals(1, f.transfers);
            card.advancePolicy(true, null);
            previews.close();
            assertTrue(f.transfer.isCancelled());
            f.receiver.accept(f.members.get(0), RemotePresentationFetcher.Absent.INSTANCE);
            assertFalse(card.previewAbsent());
            assertFalse(card.previewLoading());
            assertNull(card.preview());
            assertNull(card.failure());
            assertEquals(0, f.images.decodes);
            decorations.advanceAcquisition(true, true);
        }
    }

    @Test
    void eagerSuppressesResidentPreviewWhileForegroundAndBackgroundRemainConsumable() throws Exception {
        try (var f = new Fixture(temp, false); var decorations = f.page(); var previews = f.page()) {
            f.completeLocal();
            var card = new CatalogCardImages(decorations, f.id, true, true, true);
            card.advancePolicy(true, null);
            decorations.advanceAcquisition(true, false);
            assertEquals(2, card.preparations().size());
            prepare(card);
            assertNotNull(card.background());
            assertNotNull(card.foreground());
            assertNull(card.preview());
            assertEquals(0, f.localRequests);
            assertEquals(2, f.images.decodes);
            assertEquals(2, f.images.host.constructions);
            var background = card.background().id();
            var foreground = card.foreground().id();
            card.advancePolicy(false, previews);
            previews.advanceAcquisition(true, false);
            prepare(card);
            assertNotNull(card.preview());
            var preview = card.preview().id();
            assertEquals(1, f.localRequests);
            var before = f.counts();
            card.advancePolicy(true, null);
            assertNull(card.preview());
            assertFalse(card.previewLoading());
            assertFalse(card.previewAbsent());
            assertEquals(2, card.preparations().size());
            assertEquals(background, card.background().id());
            assertEquals(foreground, card.foreground().id());
            card.advancePolicy(false, previews);
            previews.advanceAcquisition(false, false);
            prepare(card);
            assertEquals(preview, card.preview().id());
            assertArrayEquals(before, f.counts());
        }
    }

    @Test
    void pageCloseStillCancelsTheAcceptedPreviewAfterPolicyChanges() throws Exception {
        try (var f = new Fixture(temp, true); var decorations = f.page()) {
            var previews = f.page();
            f.probe.complete(Optional.empty());
            var card = new CatalogCardImages(decorations, f.id, false, false, false);
            card.advancePolicy(false, previews);
            previews.advanceAcquisition(true, true);
            card.advancePolicy(true, null);
            assertFalse(f.transfer.isCancelled());
            previews.close();
            assertTrue(f.transfer.isCancelled());
            assertNull(card.preview());
            assertFalse(card.previewAbsent());
            assertFalse(card.previewLoading());
        }
    }

    @Test
    void leavingOneLiveModelReleasesItsDecorationsWhileAnotherVisibleCardFinishesItsPreview() throws Exception {
        try (var f = new Fixture(temp, false); var decorations = f.page(); var previews = f.page()) {
            var first = new CatalogCardImages(decorations, f.id, true, true, true);
            var second = new CatalogCardImages(decorations, f.id, false, false, false);
            second.advancePolicy(false, previews);
            decorations.advance(true, true);
            previews.advance(true, true);
            assertNotNull(first.background());
            assertNotNull(first.foreground());
            assertTrue(second.previewLoading());
            assertFalse(f.local.isDone());

            first.displayModel(false);
            assertNull(first.background());
            assertNull(first.foreground());
            assertFalse(f.local.isCancelled());
            f.completeLocal();
            previews.advance(true, true);
            assertNotNull(second.preview());
            assertNull(first.background());

            first.displayModel(true);
            decorations.advance(false, false);
            assertNotNull(first.background());
            assertNotNull(first.foreground());
            assertNotNull(second.preview());
        }
    }

    private static void prepare(CatalogCardImages card) throws Exception {
        for (var image : card.preparations()) {
            var preparation = image.claimPreparation();
            if (preparation == null)
                continue;
            try (preparation) {
                image.publish(preparation.prepare());
            }
        }
    }

    private static Path parse(String resource, Path output, boolean builtin) throws Exception {
        var source = Path.of(CatalogCardImagesTest.class.getResource(resource).toURI()).getParent();
        Files.createDirectories(output);
        try (var vfs = new Directory(source)) {
            return builtin ? ModelParser.parseBuiltinDefault(vfs, output)
                : ModelParser.parse(vfs, output, DefaultAnimationFilter.keepAll());
        }
    }

    private static final class Fixture implements AutoCloseable {
        final ClientCatalogScenarioHarness catalogs;
        final RemoteModelStore store;
        final RemoteModelContent remote;
        final ModelId id;
        final ClientAssetRepository repository;
        final ResidentImagesTest.Fixture images = new ResidentImagesTest.Fixture();
        final CompletableFuture<ImageInput> local = new CompletableFuture<>();
        final CompletableFuture<Optional<ImageInput>> probe = new CompletableFuture<>();
        final CompletableFuture<Void> transfer = new CompletableFuture<>();
        List<RemotePresentationFetcher.Member> members;
        RemotePresentationFetcher.PresentationReceiver receiver;
        int exactRequests;
        int localRequests;
        int probes;
        int transfers;

        Fixture(Path root, boolean remoteSource) throws Exception {
            catalogs = ClientCatalogScenarioHarness.open(root.resolve("catalog"), intrinsic,
                remoteSource ? List.of() : List.of(model));
            store = new RemoteModelStore(root.resolve("remote"));
            var content = ManagedContainer.openDirect(remoteSource ? sourceModel : model,
                new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("source")));
            try {
                id = content.modelId();
                if (remoteSource)
                    assertEquals(PreviewSource.UNSPECIFIED, content.representation().view().getThumbnailPreviewSource(),
                        "remote absence requires a model with an independent preview");
                remote = remoteSource ? store.commitMetadataPrefix(content.representation().identity(),
                    content.representation().metadataPrefix().orElseThrow()) : null;
            } finally {
                content.representation().close();
            }
            var session = remoteSource ? catalogs.beginRemote() : null;
            if (remoteSource) {
                var record =
                    new CatalogRecord(new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("remote/model")),
                        new CatalogContentBinding(id, remote));
                var publication = new PublicationEntry(remote.representation().identity(), record.entry().path(),
                    CatalogAccess.PUBLIC, true);
                var snapshot = new RemotePublicationSnapshot(List.of(publication), Set.of(), List.of(), Map.of());
                catalogs.publishSession(
                    new ActivationSnapshot(snapshot, Map.of(id, new ActivationSnapshot.Ready(publication, record))));
            }
            assertTrue(catalogs.manager().contains(id));
            repository = new ClientAssetRepository(catalogs.manager(), () -> (requested, publisher) -> {
                transfers++;
                members = List.copyOf(requested);
                receiver = publisher;
                return transfer;
            }, contentSource -> {
                exactRequests++;
                return contentSource;
            }, null, Runnable::run, contentSource -> {
                localRequests++;
                return local;
            }, contentSource -> {
                probes++;
                return probe;
            }, () -> session);
        }

        void completeLocal() throws Exception {
            ModelContent content = catalogs.manager().snapshot().find(id).orElseThrow().content();
            local.complete(content.modelFile().thumbnailSource(() -> false, content.chunks()));
        }

        PageImages page() {
            return new PageImages(new ClientAssetBatch(repository.openBatch()), images.owner);
        }

        int[] counts() {
            return new int[] {exactRequests, localRequests, probes, transfers, images.decodes,
                images.host.constructions, images.host.registrations, images.host.uploads};
        }

        @Override
        public void close() {
            if (remote != null)
                remote.representation().close();
            store.close();
            catalogs.close();
            images.host.tick();
            images.host.tick();
        }
    }
}
