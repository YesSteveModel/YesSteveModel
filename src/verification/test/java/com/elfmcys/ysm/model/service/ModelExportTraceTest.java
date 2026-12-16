package com.elfmcys.ysm.model.service;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelWorkSummary;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.PreviewStore;
import com.elfmcys.ysm.model.storage.TestCacheFiles;
import com.elfmcys.ysm.model.storage.TestPreviews;
import com.elfmcys.ysm.natives.storage.NativeArtifactIndex.ExactKind;
import com.elfmcys.ysm.proto.mixel.manifest.info.PreviewSource;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class ModelExportTraceTest {
    @TempDir
    Path root;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void exportRetainsPreviewFaultsAcrossFailureAndRecovery(boolean tracing) throws Exception {
        var raw = ExportTestFixture.parse(root.resolve("raw"));
        var sources = new ArrayList<ManagedContainer>();
        var cachePath = root.resolve("cache");
        try (var cache = new AtomicSharedCache(cachePath); var image = TestPreviews.blank();
            var logs = new TraceTestScope()) {
            var store = new PreviewStore(cachePath, cache);
            var embedded = model(raw, sources, "embedded", PreviewSource.RAW);
            var missing = model(raw, sources, "missing", PreviewSource.UNSPECIFIED);
            var valid = model(raw, sources, "valid", PreviewSource.UNSPECIFIED);
            var corrupt = model(raw, sources, "corrupt", PreviewSource.UNSPECIFIED);
            var unreadable = model(raw, sources, "unreadable", PreviewSource.UNSPECIFIED);
            var empty = model(raw, sources, "empty", PreviewSource.UNSPECIFIED);
            for (var input : List.of(valid, corrupt, unreadable, empty))
                store.accept(input.representation().containerId(), image);
            Files.write(cacheFile(cachePath, corrupt), new byte[] {1, 2, 3});
            Files.delete(cacheFile(cachePath, unreadable));
            Files.write(cacheFile(cachePath, empty), new byte[0]);
            try (var file = FileChannel.open(embedded.file(), StandardOpenOption.WRITE)) {
                var chunk = embedded.modelFile().thumbnailChunk();
                assertEquals(1, file.write(ByteBuffer.wrap(new byte[] {0}), chunk.offset()));
            }

            var generated = new ArrayList<String>();
            var summaries = new ArrayList<ModelWorkSummary>();
            var server = logs.startServer();
            server.set(TraceCategory.RESOURCE, tracing);
            var catalog = ExportTestFixture.catalog(sources);
            try (var environment = new ModelExportService.Environment(this, () -> true, () -> catalog, request -> {
                var output = root.resolve("exports").resolve(request.path().replace("local:", ""));
                ModelExportService.PreparedExport prepared = null;
                try (var ignored = StorageTrace.use(server.context())) {
                    prepared = ModelExportService.prepare(request, store, output);
                    if (prepared.completed() == null) {
                        generated.add(request.path());
                        return CompletableFuture.completedFuture(ModelExportService.finish(prepared, image));
                    }
                    return CompletableFuture.completedFuture(prepared.completed());
                } catch (Exception failure) {
                    return CompletableFuture.failedFuture(failure);
                } finally {
                    if (prepared != null)
                        prepared.closeOwned(null);
                }
            })) {
                assertThrows(CompletionException.class, () -> environment.export("embedded", null).join());
                assertTrue(environment.exportAll(null, ignored -> {
                }, summaries::add));
                for (int tick = 0; tick <= sources.size(); tick++)
                    environment.tick();
                var summary = summaries.get(0);
                assertEquals(5, summary.success());
                assertEquals(1, summary.failed());
                assertEquals(4, generated.size());
                assertFalse(generated.contains(valid.location().value()));
                for (var source : List.of(missing, valid, corrupt, unreadable, empty)) {
                    var output = root.resolve("exports").resolve(source.location().entry());
                    try (var actual = ManagedContainer.verifyFile(output)) {
                        assertEquals(source.modelId(), actual.modelId());
                        assertNotNull(actual.view().thumbnailChunk());
                    }
                }
            }
            logs.flush();
            var ids = sources.stream().map(source -> source.representation().containerId().toString()).toList();
            var errors = logs.events().stream().filter(event -> event.getLevel() == Level.ERROR)
                .map(event -> event.getMessage().getFormattedMessage())
                .filter(message -> message.startsWith("[RESOURCE]"))
                .filter(message -> ids.stream().anyMatch(message::contains)).toList();
            if (!tracing) {
                assertTrue(errors.isEmpty(), errors.toString());
                return;
            }
            assertEquals(5, errors.size(), errors.toString());
            assertTrue(
                errors.stream().allMatch(
                    message -> message.startsWith("[RESOURCE] origin=server ") && message.contains(" result=failed ")),
                errors.toString());
            assertFaults(errors, embedded, "export_embedded_preview", 2);
            assertFaults(errors, corrupt, "preview_cache_read", 1);
            assertFaults(errors, unreadable, "preview_cache_read", 1);
            assertFaults(errors, empty, "preview_cache_read", 1);
        } finally {
            sources.forEach(source -> source.representation().close());
        }
    }

    private ManagedContainer model(Path raw, List<ManagedContainer> sources, String path, PreviewSource preview)
        throws Exception {
        var source = ExportTestFixture.create(raw, root.resolve("sources/" + path + ".mxc"), path, sources.size() + 1,
            preview, CatalogRootKind.MODELS);
        sources.add(source);
        return source;
    }

    private static Path cacheFile(Path root, ManagedContainer source) throws Exception {
        return TestCacheFiles.path(root, ExactKind.PREVIEW, source.representation().containerId().toString(), false);
    }

    private static void assertFaults(List<String> errors, ManagedContainer source, String operation, long count) {
        var id = source.representation().containerId().toString();
        assertEquals(count,
            errors.stream().filter(message -> message.contains(operation) && message.contains(id)).count(),
            errors.toString());
    }
}
