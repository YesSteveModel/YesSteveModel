package com.elfmcys.ysm.model.catalog;

import com.elfmcys.ysm.command.sub.ModelCommand;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import com.elfmcys.ysm.format.container.AssetContainerConstant;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.schema.model.ModelFileIdentityReader;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogCandidate;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexEntry;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexSnapshot;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.catalog.source.ModelCatalogSource;
import com.elfmcys.ysm.model.catalog.source.ModelSourceResolver;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.domain.ModelScanWarning;
import com.elfmcys.ysm.model.storage.ConvertedObjectStore;
import com.elfmcys.ysm.model.storage.ConvertedSourceIndexStore;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelExporter;
import com.elfmcys.ysm.model.storage.TestPreviews;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CatalogReconcilerTest {
    @TempDir
    static Path fixtureTemp;

    @TempDir
    Path temp;

    private static Path defaultFixture;
    private static Path candidateFixture;
    private static Path candidateWithoutPreviewFixture;

    @BeforeAll
    static void createFixture() throws Exception {
        var defaultManifest = CatalogReconcilerTest.class.getResource("/assets/ysm/builtin/default/ysm.json");
        var defaultSource = Path.of(Objects.requireNonNull(defaultManifest).toURI()).getParent();
        try (var vfs = new Directory(defaultSource)) {
            defaultFixture =
                ModelParser.parseBuiltinDefault(vfs, Files.createDirectories(fixtureTemp.resolve("default")));
        }
        var candidateManifest = CatalogReconcilerTest.class.getResource("/assets/ysm/builtin/misc/1_alex/ysm.json");
        var candidateSource = Path.of(Objects.requireNonNull(candidateManifest).toURI()).getParent();
        try (var vfs = new Directory(candidateSource)) {
            var parsed = ModelParser.parse(vfs, Files.createDirectories(fixtureTemp.resolve("candidate")),
                DefaultAnimationFilter.keepAll());
            candidateWithoutPreviewFixture = parsed;
            var location = new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("candidate"));
            var source = ManagedContainer.openDirect(parsed, location);
            try {
                candidateFixture = ModelExporter.export(source, TestPreviews.blank(),
                    fixtureTemp.resolve("candidate-with-preview.mxc"), null);
            } finally {
                source.representation().close();
            }
        }
    }

    @Test
    void firstFullyValidCandidateWinsForTheSameModelId() throws Exception {
        var root = Files.createDirectories(temp.resolve("custom"));
        Files.copy(candidateFixture, root.resolve("a.mxc"));
        Files.copy(candidateFixture, root.resolve("b.mxc"));

        var candidate = scan(root);
        var modelId = identity(candidateFixture).modelId();

        assertEquals(1, candidate.index().entries().size());
        assertEquals(1, candidate.snapshot().byModelId().size());
        assertTrue(
            Set.of("a.mxc", "b.mxc").contains(candidate.snapshot().byModelId().get(modelId).location().path().value()));
        assertEquals(1, candidate.snapshot().report().errorCount());
    }

    @Test
    void invalidCandidateIsOmittedAndLaterValidCandidateWins() throws Exception {
        var root = Files.createDirectories(temp.resolve("fallback"));
        var broken = Files.copy(candidateFixture, root.resolve("a.mxc"));
        var bytes = Files.readAllBytes(broken);
        var preamble = com.elfmcys.ysm.format.container.AssetContainerReader.readPreamble(bytes);
        bytes[preamble.getChunkInfo(com.elfmcys.ysm.format.schema.model.ModelFileConstant.MANIFEST_CHUNK_NAME)
            .offset()] ^= 1;
        Files.write(broken, bytes);
        Files.copy(candidateFixture, root.resolve("b.mxc"));

        var candidate = scan(root);
        var identity = identity(candidateFixture);

        assertEquals(1, candidate.index().findCandidates(identity).size());
        assertEquals("b.mxc", candidate.snapshot().byModelId().get(identity.modelId()).location().path().value());
        assertEquals(1, candidate.snapshot().report().errorCount());
    }

    @Test
    void corruptEmbeddedPreviewIsRejectedOnlyWhenConsumed() throws Exception {
        var root = Files.createDirectories(temp.resolve("preview-later"));
        var broken = Files.copy(candidateFixture, root.resolve("a.mxc"));
        var bytes = Files.readAllBytes(broken);
        var preamble = com.elfmcys.ysm.format.container.AssetContainerReader.readPreamble(bytes);
        var preview =
            preamble.getChunkInfo(com.elfmcys.ysm.format.schema.model.ModelFileConstant.THUMB_BUTTON_CHUNK_NAME);
        bytes[preview.offset()] ^= 1;
        Files.write(broken, bytes);

        var candidate = scan(root);
        var expected = identity(candidateFixture);
        assertEquals(1, candidate.index().findCandidates(expected).size());
        assertEquals(0, candidate.snapshot().report().errorCount());
        var content = ManagedContainer.openIndexed(candidate.index().findCandidates(expected).get(0));
        try (var representation = content.representation()) {
            org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                () -> content.chunks().readStoredVerified(preview, com.elfmcys.ysm.buffer.BufferType.ARRAY));
            assertEquals(expected, representation.identity());
        }
    }

    @Test
    void invalidModelIsOmittedWithoutDiscardingTheCandidate() throws Exception {
        var root = Files.createDirectories(temp.resolve("invalid"));
        Files.write(root.resolve("broken.mxc"), AssetContainerConstant.HEAD);

        var candidate = scan(root);

        assertTrue(candidate.index().entries().isEmpty());
        assertEquals(0, candidate.snapshot().byModelId().size());
        assertEquals(1, candidate.snapshot().report().errorCount());
    }

    @Test
    void rawUnknownAudioWarningSurvivesSuccessfulPublication() throws Exception {
        var root = Files.createDirectories(temp.resolve("raw-warning"));
        var manifest = CatalogReconcilerTest.class.getResource("/assets/ysm/builtin/misc/1_alex/ysm.json");
        var source = Path.of(Objects.requireNonNull(manifest).toURI()).getParent();
        var raw = root.resolve("raw-model");
        copyTree(source, raw);
        Files.createDirectories(raw.resolve("sounds/nested"));
        Files.write(raw.resolve("sounds/nested/unknown.MP3"), new byte[] {1, 2, 3});

        final CatalogCandidate candidate;
        try (var capture = new TraceTestScope()) {
            candidate = scan(root);
            assertTrue(capture.events().stream()
                .noneMatch(event -> event.getMessage().getFormattedMessage().contains("sounds/nested/unknown.MP3")));
            var feedback = new java.util.ArrayList<String>();
            ModelCommand.reportReload(
                new ReloadResult(ReloadStatus.COMMITTED, 1, 0, "", candidate.snapshot().report().warnings()),
                "/ysmclient model errors", message -> feedback.add(message.getString()));
            assertEquals(1, feedback.size());
            assertTrue(feedback.get(0).endsWith("/ysmclient model errors"));
            assertFalse(feedback.get(0).contains("unknown.MP3"));
            ModelCommand.reportErrors("Server", candidate.snapshot().report(), feedback::add);
            assertTrue(feedback.stream().anyMatch(line -> line.contains("local:raw-model")
                && line.contains("sounds/nested/unknown.MP3") && line.contains("unsupported audio")));
            assertTrue(capture.events().stream().filter(event -> event.getLevel() == Level.WARN)
                .map(event -> event.getMessage().getFormattedMessage())
                .anyMatch(line -> line.contains("local:raw-model") && line.contains("sounds/nested/unknown.MP3")));
        }

        assertEquals(0, candidate.snapshot().report().errorCount());
        assertEquals(1, candidate.snapshot().report().warningCount());
        assertEquals(1, candidate.snapshot().report().warnings().size());
        var warning = candidate.snapshot().report().warnings().get(0);
        assertEquals(ModelScanWarning.Kind.UNKNOWN_AUDIO, warning.kind());
        assertEquals("local:raw-model", warning.source());
        assertEquals("sounds/nested/unknown.MP3", warning.details().get(0).field());
        assertEquals(candidate.snapshot().report().warnings(), scan(root).snapshot().report().warnings());
    }

    @Test
    void successfulRawAndLegacyPublicationRetainsAllMolangSyntaxLocations() throws Exception {
        var root = Files.createDirectories(temp.resolve("molang-warning"));
        var manifest = getClass().getResource("/assets/ysm/builtin/misc/1_alex/ysm.json");
        var raw = root.resolve("raw-model");
        copyTree(Path.of(Objects.requireNonNull(manifest).toURI()).getParent(), raw);
        var functions = Files.createDirectories(raw.resolve("functions"));
        Files.writeString(functions.resolve("broken.molang"), "v.a=; v.b=; return 1;");
        Files.writeString(raw.resolve("animations/main.animation.json"), """
            {"animations":{
              "alpha":{"bones":{"nest/bone/root":{"position":["v.bad=;",0,0]}}},
              "alpha/bone/nest":{"bones":{"root":{"position":["v.bad=;",0,0]}}}
            }}
            """);
        try (var fixture = getClass().getResourceAsStream("/molang-instruction-fixtures/v32-origin33-multi.ysm")) {
            Files.copy(Objects.requireNonNull(fixture), root.resolve("legacy.ysm"));
        }

        var trace = RuntimeTrace.client();
        var animation = trace.setting(TraceCategory.ANIMATION);
        trace.set(TraceCategory.ANIMATION, true);
        final CatalogCandidate candidate;
        try (var capture = new TraceTestScope()) {
            candidate = scan(root);
            var parseFailures = capture.events().stream().filter(event -> event.getLevel() == Level.ERROR)
                .map(event -> event.getMessage().getFormattedMessage()).filter(line -> line.contains("molang-parse"))
                .toList();
            assertEquals(10, parseFailures.size());
            assertTrue(capture.events().stream().noneMatch(event -> event.getLevel() == Level.WARN
                && event.getMessage().getFormattedMessage().contains("Molang syntax error")));
            assertTrue(parseFailures.stream().anyMatch(line -> line.contains("local:raw-model")
                && line.contains("animations/main.animation.json#animation/alpha")));
            assertTrue(parseFailures.stream()
                .allMatch(line -> line.contains("segment=0") && line.contains("offset=") && line.contains("detail=")));
        } finally {
            trace.set(TraceCategory.ANIMATION, animation);
        }
        var report = candidate.snapshot().report();
        assertEquals(0, report.errorCount());
        assertEquals(2, candidate.index().entries().size());
        var warnings = report.warnings().stream()
            .filter(value -> value.kind() == ModelScanWarning.Kind.MOLANG_SYNTAX_DEGRADED).toList();
        assertEquals(2, warnings.size());
        for (var warning : warnings) {
            assertTrue(candidate.snapshot().byModelId().containsKey(warning.modelId()));
            assertEquals(warning.source(), candidate.snapshot().byModelId().get(warning.modelId()).location().value());
            assertTrue(warning.details().stream()
                .allMatch(detail -> detail.segmentIndex() == 0 && !detail.reason().isBlank()));
        }
        var rawWarning =
            warnings.stream().filter(value -> value.source().equals("local:raw-model")).findFirst().orElseThrow();
        assertEquals(4, rawWarning.occurrences());
        assertEquals(
            Set.of(
                new ModelScanWarning.Detail(
                    "animations/main.animation.json#animation/alpha/bone/nest%2Fbone%2Froot/position/0/pre/0", 0, 6,
                    "expected expression"),
                new ModelScanWarning.Detail(
                    "animations/main.animation.json#animation/alpha%2Fbone%2Fnest/bone/root/position/0/pre/0", 0, 6,
                    "expected expression"),
                new ModelScanWarning.Detail("functions/broken.molang", 0, 4, "expected expression"),
                new ModelScanWarning.Detail("functions/broken.molang", 0, 10, "expected expression")),
            Set.copyOf(rawWarning.details()));
        var legacyWarning =
            warnings.stream().filter(value -> value.source().equals("local:legacy.ysm")).findFirst().orElseThrow();
        assertEquals(6, legacyWarning.occurrences());
        assertEquals(6, legacyWarning.details().stream().map(ModelScanWarning.Detail::field).distinct().count());
        assertTrue(legacyWarning.details().stream()
            .allMatch(detail -> detail.field().contains("bad") && detail.sourceOffset() == 13
                || detail.field().contains("quoted_note") && detail.sourceOffset() == 21));

        trace.set(TraceCategory.ANIMATION, false);
        final CatalogCandidate warm;
        try (var capture = new TraceTestScope()) {
            warm = scan(root);
            var feedback = new java.util.ArrayList<String>();
            ModelCommand.reportReload(
                new ReloadResult(ReloadStatus.COMMITTED, 2, 0, "", warm.snapshot().report().warnings()),
                "/ysm model errors", message -> feedback.add(message.getString()));
            assertEquals(1, feedback.size());
            assertTrue(feedback.get(0).endsWith("0 warning(s)."));
            ModelCommand.reportErrors("Server", warm.snapshot().report(), feedback::add);
            assertTrue(feedback.stream().noneMatch(line -> line.contains("broken.molang")));
            assertTrue(capture.events().stream().map(event -> event.getMessage().getFormattedMessage())
                .noneMatch(line -> line.contains("broken.molang") || line.contains("molang-parse")
                    || line.contains("expected expression")));
        } finally {
            trace.set(TraceCategory.ANIMATION, animation);
        }
        assertEquals(candidate.index().entries().stream().map(CatalogIndexEntry::backingFile).toList(),
            warm.index().entries().stream().map(CatalogIndexEntry::backingFile).toList());
        assertEquals(report.warnings(), warm.snapshot().report().warnings());
    }

    @Test
    void rawInvalidSupportedAudioFailsTheSource() throws Exception {
        var root = Files.createDirectories(temp.resolve("raw-invalid-audio"));
        var manifest = CatalogReconcilerTest.class.getResource("/assets/ysm/builtin/wine_fox/14_momo/ysm.json");
        var source = Path.of(Objects.requireNonNull(manifest).toURI()).getParent();
        var raw = root.resolve("raw-model");
        copyTree(source, raw);
        var sound = raw.resolve("sounds/fly_on.ogg");
        var bytes = Files.readAllBytes(sound);
        bytes[bytes.length - 1] ^= 1;
        Files.write(sound, bytes);

        var candidate = scan(root);

        assertTrue(candidate.index().entries().isEmpty());
        assertEquals(1, candidate.snapshot().report().errorCount());
        assertEquals(0, candidate.snapshot().report().warningCount());
        var error = candidate.snapshot().report().errors().get(0);
        assertEquals("local:raw-model", error.source());
        assertEquals("Content validation failed", error.message());
        assertTrue(error.detail().contains("sounds/fly_on.ogg"), error::detail);
    }

    @Test
    void malformedRawAnimationIsLoggedWithCatalogPathAndMember() throws Exception {
        var root = Files.createDirectories(temp.resolve("malformed"));
        var manifest = getClass().getResource("/assets/ysm/builtin/misc/1_alex/ysm.json");
        var raw = root.resolve("test-model");
        copyTree(Path.of(Objects.requireNonNull(manifest).toURI()).getParent(), raw);
        Files.writeString(raw.resolve("animations/main.animation.json"), """
            {"animations":{"jump":{"timeline":{"bad_time":"v.value=1;"}}}}
            """);
        try (var capture = new TraceTestScope()) {
            var report = scan(root).snapshot().report();
            var error = report.errors().get(0);
            assertEquals("Content validation failed", error.message());
            assertEquals("animations/main.animation.json", error.member());
            assertTrue(error.detail().contains("animations/main.animation.json"));
            assertTrue(capture.events().stream()
                .noneMatch(event -> event.getMessage().getFormattedMessage().contains("timeline.bad_time")));
            var feedback = new java.util.ArrayList<String>();
            ModelCommand.reportErrors("Server", report, feedback::add);
            assertTrue(feedback.stream().anyMatch(
                line -> line.contains("local:test-model") && line.contains("animations/main.animation.json")));
            assertTrue(feedback.stream().noneMatch(
                line -> line.contains("Exception") || line.contains("bad_time") || line.contains(temp.toString())));
            assertTrue(capture.events().stream().filter(event -> event.getLevel() == Level.ERROR)
                .map(event -> event.getMessage().getFormattedMessage())
                .anyMatch(line -> line.contains("local:test-model") && line.contains("animations/main.animation.json")
                    && line.contains("jump") && line.contains("timeline.bad_time")));
        }
    }

    @Test
    void rawWithoutPreviewPublishesAsAnInternalContainer() throws Exception {
        var root = Files.createDirectories(temp.resolve("missing-raw-preview"));
        var manifest = CatalogReconcilerTest.class.getResource("/assets/ysm/builtin/misc/1_alex/ysm.json");
        copyTree(Path.of(Objects.requireNonNull(manifest).toURI()).getParent(), root.resolve("raw-model"));

        var candidate = scan(root);

        assertEquals(0, candidate.snapshot().report().errorCount());
        assertEquals(1, candidate.index().entries().size());
        var entry = candidate.index().entries().get(0);
        var published = candidate.snapshot().byModelId().get(entry.identity().modelId());
        assertEquals("raw-model", published.location().entry());
        assertEquals(com.elfmcys.ysm.proto.mixel.manifest.info.PreviewSource.UNSPECIFIED,
            published.binding().content().modelFile().getThumbnailPreviewSource());
    }

    @Test
    void directContainerWithoutEmbeddedPreviewIsRejected() throws Exception {
        var root = Files.createDirectories(temp.resolve("missing-preview"));
        Files.copy(candidateWithoutPreviewFixture, root.resolve("missing.mxc"));

        var candidate = scan(root);

        assertTrue(candidate.index().entries().isEmpty());
        assertEquals(0, candidate.snapshot().byModelId().size());
        assertEquals(1, candidate.snapshot().report().errorCount());
    }

    private static void copyTree(Path source, Path target) throws Exception {
        try (var files = Files.walk(source)) {
            for (var path : files.toList()) {
                var destination = target.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(destination);
                } else {
                    Files.copy(path, destination);
                }
            }
        }
    }

    private CatalogCandidate scan(Path root) throws Exception {
        var reconciler = reconciler(root);
        try (var catalog = new ReloadableModelCatalog(reconciler, reconciler.materializeBuiltins())) {
            catalog.activate();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (catalog.busy() && System.nanoTime() < deadline) {
                catalog.tick();
                Thread.sleep(2);
            }
            assertTrue(!catalog.busy(), "Timed out awaiting catalog publication");
            var result = catalog.currentCandidate();
            assertEquals(identity(defaultFixture).modelId(),
                result.snapshot().intrinsicDefault().binding().content().modelId());
            return result;
        }
    }

    private CatalogReconciler reconciler(Path root) throws Exception {
        var cacheRoot = temp.resolve("cache");
        var cache = com.elfmcys.ysm.testutil.DerivedStorageTestScope
            .track(new com.elfmcys.ysm.model.storage.AtomicSharedCache(cacheRoot));
        var scope = com.elfmcys.ysm.model.storage.ConvertedScope.of(temp, "test-version");
        var resolver = new ModelSourceResolver(new RawModelImporter(DefaultAnimationFilter.keepAll()),
            new ConvertedSourceIndexStore(scope, cache), new ConvertedObjectStore(cache));
        var intrinsicDefault =
            openIndexed(defaultFixture, new CatalogLocation(CatalogRootKind.BUILTIN, new ModelPath("default")));
        return new CatalogReconciler(List.of(new ModelCatalogSource(CatalogRootKind.MODELS, root, false)), resolver,
            Set.of(intrinsicDefault.modelId()), intrinsicDefault, CatalogIndexSnapshot.empty());
    }

    private static ManagedContainer openIndexed(Path file, CatalogLocation location) throws Exception {
        var identity = identity(file);
        return ManagedContainer.openIndexed(new CatalogIndexEntry(identity, location, file));
    }

    private static ModelFileIdentity identity(Path file) throws Exception {
        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            return ModelFileIdentityReader.read(channel);
        }
    }
}
