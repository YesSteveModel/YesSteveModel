package com.elfmcys.ysm.model.service;

import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.CatalogReconciler;
import com.elfmcys.ysm.model.catalog.CatalogReloadFixture;
import com.elfmcys.ysm.model.catalog.RawModelImporter;
import com.elfmcys.ysm.model.catalog.ReloadResult;
import com.elfmcys.ysm.model.catalog.ReloadStatus;
import com.elfmcys.ysm.model.catalog.ReloadableModelCatalog;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexSnapshot;
import com.elfmcys.ysm.model.catalog.source.ModelCatalogSource;
import com.elfmcys.ysm.model.catalog.source.ModelSourceResolver;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.resource.server.ServerResourceRuntime;
import com.elfmcys.ysm.model.storage.ConvertedObjectStore;
import com.elfmcys.ysm.model.storage.ConvertedSourceIndexStore;
import com.elfmcys.ysm.model.storage.PreviewStore;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ServerModelServiceReloadTest {
    @TempDir
    static Path fixtureTemp;

    @TempDir
    Path temp;

    private static byte[] defaultContainer;

    @BeforeAll
    static void createDefaultFixture() throws Exception {
        var manifest = ServerModelServiceReloadTest.class.getResource("/assets/ysm/builtin/default/ysm.json");
        var source = Path.of(Objects.requireNonNull(manifest).toURI()).getParent();
        try (var directory = new Directory(source)) {
            var parsed =
                ModelParser.parseBuiltinDefault(directory, Files.createDirectories(fixtureTemp.resolve("model")));
            defaultContainer = Files.readAllBytes(parsed);
        }
    }

    @Test
    void committedReloadRefreshesExternallyReplacedPreviewWithUnchangedCatalog() throws Exception {
        try (var fixture = open()) {
            var before = fixture.catalog.current().byModelId();
            var initial = new byte[] {1, 2, 3};
            var replacement = new byte[] {4, 5};
            fixture.replacePreview(initial);
            try (var previous = fixture.acquire()) {
                fixture.replacePreview(replacement);
                try (var retained = fixture.acquire()) {
                    assertArrayEquals(initial, copy(retained));
                }

                var reply = fixture.reload.start();
                assertEquals(ReloadStatus.BUSY, fixture.reload.start().getNow(null).status());
                fixture.finishScan();
                assertFalse(reply.isDone());
                try (var retained = fixture.acquire()) {
                    assertArrayEquals(initial, copy(retained));
                }
                assertEquals(ReloadStatus.BUSY, fixture.reload.start().getNow(null).status());
                fixture.reload.tick();
                var result = reply.getNow(null);

                assertEquals(ReloadStatus.COMMITTED, result.status());
                assertEquals(0, result.errorCount());
                assertEquals(before, fixture.catalog.current().byModelId());
                try (var refreshed = fixture.acquire()) {
                    assertArrayEquals(replacement, copy(refreshed));
                }
                assertArrayEquals(initial, copy(previous));
            }
        }
    }

    @Test
    void failedReloadPreservesRetainedPreviewAndCanRetry() throws Exception {
        try (var fixture = open()) {
            var before = fixture.catalog.current().byModelId();
            var initial = new byte[] {6, 7, 8};
            var replacement = new byte[] {9, 10};
            fixture.replacePreview(initial);
            try (var previous = fixture.acquire()) {
                fixture.replacePreview(replacement);
                fixture.rejectCoordinators.set(true);

                var failed = fixture.completeReload();

                assertEquals(ReloadStatus.FAILED, failed.status());
                assertEquals("Content validation failed", failed.message());
                assertEquals(before, fixture.catalog.current().byModelId());
                try (var retained = fixture.acquire()) {
                    assertArrayEquals(initial, copy(retained));
                }
                assertArrayEquals(initial, copy(previous));

                fixture.rejectCoordinators.set(false);
                assertEquals(ReloadStatus.COMMITTED, fixture.completeReload().status());
                try (var refreshed = fixture.acquire()) {
                    assertArrayEquals(replacement, copy(refreshed));
                }
                assertArrayEquals(initial, copy(previous));
            }
        }
    }

    @Test
    void closingTheIssuingServerEndsItsReplyWithoutAdoptionByTheNextServer() throws Exception {
        try (var fixture = open()) {
            var initial = new byte[] {11, 12};
            var replacement = new byte[] {13};
            fixture.replacePreview(initial);
            try (var previous = fixture.acquire()) {
                fixture.replacePreview(replacement);
                var oldReply = fixture.reload.start();
                fixture.reload.close();
                assertEquals(ReloadStatus.FAILED, oldReply.getNow(null).status());

                var reopened = new ServerCatalogReload(fixture.catalog, fixture.runtime);
                assertEquals(ReloadStatus.BUSY, reopened.start().getNow(null).status());
                fixture.finishScan();
                reopened.tick();
                try (var retained = fixture.acquire()) {
                    assertArrayEquals(initial, copy(retained));
                }

                var newReply = reopened.start();
                fixture.finishScan();
                reopened.tick();
                assertEquals(ReloadStatus.COMMITTED, newReply.getNow(null).status());
                try (var refreshed = fixture.acquire()) {
                    assertArrayEquals(replacement, copy(refreshed));
                }
                assertEquals(ReloadStatus.FAILED, oldReply.getNow(null).status());
                assertArrayEquals(initial, copy(previous));
            }
        }
    }

    private Fixture open() throws Exception {
        var cacheRoot = temp.resolve("cache");
        var cache = com.elfmcys.ysm.testutil.DerivedStorageTestScope
            .track(new com.elfmcys.ysm.model.storage.AtomicSharedCache(cacheRoot));
        var scope = com.elfmcys.ysm.model.storage.ConvertedScope.of(temp, "server-reload-test");
        var root = Files.createDirectories(temp.resolve("models"));
        var intrinsicDefault = ManagedContainer.openResidentDefault(defaultContainer,
            new CatalogLocation(CatalogRootKind.BUILTIN, new ModelPath("default")));
        var resolver = new ModelSourceResolver(new RawModelImporter(DefaultAnimationFilter.keepAll()),
            new ConvertedSourceIndexStore(scope, cache), new ConvertedObjectStore(cache));
        var reconciler = new CatalogReconciler(List.of(new ModelCatalogSource(CatalogRootKind.MODELS, root, false)),
            resolver, Set.of(intrinsicDefault.modelId()), intrinsicDefault, CatalogIndexSnapshot.empty());
        var rejectCoordinators = new AtomicBoolean();
        ThreadFactory threads = body -> {
            if (rejectCoordinators.get())
                throw new IllegalStateException("Coordinator creation rejected");
            return new Thread(body);
        };
        var catalog =
            com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(CatalogReloadFixture.open(reconciler, threads));
        var runtime = com.elfmcys.ysm.testutil.DerivedStorageTestScope
            .track(new ServerResourceRuntime(new PreviewStore(cacheRoot, cache), failure -> {
                throw new AssertionError(failure);
            }));
        var fixture = new Fixture(catalog, runtime, new ServerCatalogReload(catalog, runtime), rejectCoordinators,
            intrinsicDefault, intrinsicDefault.representation().containerId(), cacheRoot);
        catalog.activate();
        await(() -> {
            catalog.tick();
            return !catalog.busy();
        });
        assertEquals(0, catalog.current().byModelId().size());
        assertEquals(intrinsicDefault.modelId(), catalog.current().intrinsicDefault().binding().modelId());
        return fixture;
    }

    private static byte[] copy(ServerResourceRuntime.BytesLease lease) {
        var target = ByteBuffer.allocate(lease.size());
        lease.copyTo(0, target);
        return target.array();
    }

    private static void await(BooleanSupplier condition) throws Exception {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline)
            Thread.sleep(1);
        assertTrue(condition.getAsBoolean(), "Owner work did not complete");
    }

    private record Fixture(ReloadableModelCatalog catalog, ServerResourceRuntime runtime, ServerCatalogReload reload,
        AtomicBoolean rejectCoordinators, ManagedContainer defaultContent, Hash256 containerId,
        Path cacheRoot) implements AutoCloseable {
        private void replacePreview(byte[] bytes) throws Exception {
            var root = Files.createDirectories(cacheRoot.resolve("previews"));
            var staged = Files.write(root.resolve("external.image"), bytes);
            Files.move(staged, root.resolve(containerId + ".image"), StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
            com.elfmcys.ysm.model.storage.TestPreviews.index(cacheRoot, containerId,
                root.resolve(containerId + ".image"));
        }

        private ServerResourceRuntime.BytesLease acquire() throws Exception {
            var result = runtime.acquirePreview(defaultContent);
            await(() -> {
                runtime.tick();
                return result.state() != ServerResourceRuntime.State.PENDING;
            });
            assertEquals(ServerResourceRuntime.State.READY, result.state());
            return result;
        }

        private void finishScan() throws Exception {
            await(() -> {
                catalog.tick();
                return !catalog.busy();
            });
        }

        private ReloadResult completeReload() throws Exception {
            var result = reload.start();
            finishScan();
            reload.tick();
            return result.getNow(null);
        }

        @Override
        public void close() {
            reload.close();
            runtime.close();
            catalog.close();
        }
    }
}
