package com.elfmcys.ysm.model.resource.client.asset;

import com.elfmcys.ysm.model.catalog.ClientCatalogScenarioHarness;
import com.elfmcys.ysm.model.catalog.content.CatalogContentBinding;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.resource.client.asset.PreviewModelFixture.Sample;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelContent;
import com.elfmcys.ysm.model.resource.client.remote.RemoteUsageProbe;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.session.client.state.ActivationSnapshot;
import com.elfmcys.ysm.model.session.client.state.PublicationEntry;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.PreviewStore;
import com.elfmcys.ysm.model.storage.TestCacheFiles;
import com.elfmcys.ysm.natives.storage.NativeArtifactIndex.ExactKind;
import com.elfmcys.ysm.network.forge.ColdPreviewTransportFixture;
import com.elfmcys.ysm.testutil.DerivedStorageTestScope;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

final class ColdPreviewPageFixture {
    static final long PRIOR_USAGE = 22;
    static final long FIRST_DISPLAY = 125;
    private static final long REPEAT_DISPLAY = 250;
    private final Path temp;
    private final Path intrinsic;
    private final Path alex;

    ColdPreviewPageFixture(Path temp, Path intrinsic, Path alex) {
        this.temp = temp;
        this.intrinsic = intrinsic;
        this.alex = alex;
    }

    ModelFileIdentity withColdPage(Sample sample, long expectedUsage, ColdCheck check) throws Exception {
        var file = PreviewModelFixture.writeFrom(alex, temp.resolve("model.mxc"), sample);
        return withColdPage(file, expectedUsage, check);
    }

    ModelFileIdentity withColdPage(Path file, long expectedUsage, ColdCheck check) throws Exception {
        var source = ManagedContainer.openDirect(file, PreviewModelFixture.MODEL_LOCATION);
        var identity = source.representation().identity();
        var usageRoot = temp.resolve("usage");
        try (var sourceRepresentation = source.representation(); var usage = new RemoteUsageProbe(usageRoot);
            var store = usage.openStore();
            var catalogs = ClientCatalogScenarioHarness.open(temp.resolve("catalog"), intrinsic, List.of());
            var transport = new ColdPreviewTransportFixture()) {
            var remote = store.commitMetadataPrefix(identity, sourceRepresentation.metadataPrefix().orElseThrow());
            try (var representation = remote.representation()) {
                var serverRoot = temp.resolve("server-previews");
                var cache = DerivedStorageTestScope.track(new AtomicSharedCache(serverRoot));
                var scenario = new Scenario(source, remote, catalogs, transport, usage, serverRoot,
                    new PreviewStore(serverRoot, cache, ignored -> {
                    }), new AtomicReference<>());
                scenario.replaceSession();
                usage.seed(identity.containerId(), PRIOR_USAGE);
                usage.setClock(FIRST_DISPLAY);
                var page = new PreviewPageFixture(catalogs.manager(), scenario.session::get, identity.modelId(),
                    transport.fetcher());
                try (page) {
                    page.advanceUntil(true, false, () -> transport.requests() != 0 || page.resolved());
                    assertEquals(1, transport.requests(), "The exact source is missing on the client");
                    assertTrue(page.image.loading());
                    assertFalse(page.resolved());
                    check.accept(scenario, page);
                    assertEquals(1, transport.requests());
                    assertEquals(List.of(expectedUsage), usage.usage(identity.containerId()));
                } finally {
                    scenario.session.get().close();
                }
                page.assertReleased();
                usage.awaitWrites();
            }
        }
        assertEquals(List.of(expectedUsage), RemoteUsageProbe.reopenedUsage(usageRoot, identity.containerId()));
        return identity;
    }

    void withReopenedPage(ModelFileIdentity identity, ReopenedCheck check) throws Exception {
        try (var usage = new RemoteUsageProbe(temp.resolve("usage")); var store = usage.openStore();
            var catalogs = ClientCatalogScenarioHarness.open(temp.resolve("catalog-reopened"), intrinsic, List.of());
            var transport = new ColdPreviewTransportFixture()) {
            var remote = store.probeMetadata(identity).orElseThrow();
            try (var representation = remote.representation()) {
                var session = publishSession(catalogs, remote);
                var page =
                    new PreviewPageFixture(catalogs.manager(), () -> session, identity.modelId(), transport.fetcher());
                try (page) {
                    check.accept(remote, session, transport, page);
                    assertEquals(List.of(FIRST_DISPLAY), usage.usage(identity.containerId()));
                } finally {
                    session.close();
                }
                page.assertReleased();
            }
        }
    }

    static ClientModelSession publishSession(ClientCatalogScenarioHarness catalogs, RemoteModelContent remote) {
        var identity = remote.representation().identity();
        var location = PreviewModelFixture.MODEL_LOCATION;
        var record = new CatalogRecord(location, new CatalogContentBinding(identity.modelId(), remote));
        var entry = new PublicationEntry(identity, new HierarchyPath(location.value()), CatalogAccess.PUBLIC, true);
        var publication = new RemotePublicationSnapshot(List.of(entry), Set.of(), List.of(), Map.of());
        var session = catalogs.beginRemote();
        catalogs.publishSession(new ActivationSnapshot(publication,
            Map.of(identity.modelId(), new ActivationSnapshot.Ready(entry, record))));
        return session;
    }

    @FunctionalInterface
    interface ColdCheck {
        void accept(Scenario scenario, PreviewPageFixture page) throws Exception;
    }

    @FunctionalInterface
    interface ReopenedCheck {
        void accept(RemoteModelContent remote, ClientModelSession session, ColdPreviewTransportFixture transport,
            PreviewPageFixture page) throws Exception;
    }

    record Scenario(ManagedContainer source, RemoteModelContent remote, ClientCatalogScenarioHarness catalogs,
        ColdPreviewTransportFixture transport, RemoteUsageProbe usage, Path serverRoot, PreviewStore serverPreviews,
        AtomicReference<ClientModelSession> session) {

        void replaceSession() {
            var old = session.get();
            if (old != null)
                old.close();
            session.set(publishSession(catalogs, remote));
        }

        void removeMember() {
            var empty = new RemotePublicationSnapshot(List.of(), Set.of(), List.of(), Map.of());
            catalogs.publishSession(new ActivationSnapshot(empty, Map.of()));
            assertFalse(catalogs.manager().contains(remote.modelId()));
        }

        void assertObservation(boolean absent) {
            var current = session.get();
            current.drainPreviewObservations();
            assertEquals(absent, current.previewAbsent(remote.representation().identity()));
        }

        Path installIndependent(byte[] bytes) throws IOException {
            var identity = source.representation().identity();
            var path =
                TestCacheFiles.path(serverRoot, ExactKind.PREVIEW, identity.containerId().toString(), false, bytes);
            Files.write(path, bytes);
            return path;
        }

        void assertDisplay(PreviewPageFixture page, Sample sample) throws IOException {
            page.assertDisplayed(sample);
            assertFirstClaim(page);
        }

        void assertFirstClaim(PreviewPageFixture page) throws IOException {
            Hash256 container = remote.representation().containerId();
            assertEquals(List.of(PRIOR_USAGE), usage.usage(container));
            assertEquals(List.of(PRIOR_USAGE), RemoteUsageProbe.reopenedUsage(usageRoot(), container));
            var texture = page.image.texture();
            assertNotNull(texture);
            assertEquals(List.of(FIRST_DISPLAY), usage.usage(container));
            assertEquals(List.of(FIRST_DISPLAY), RemoteUsageProbe.reopenedUsage(usageRoot(), container));
            usage.setClock(REPEAT_DISPLAY);
            assertSame(texture, page.image.texture());
            assertEquals(List.of(FIRST_DISPLAY), usage.usage(container));
        }

        private Path usageRoot() {
            return serverRoot.resolveSibling("usage");
        }
    }

}
