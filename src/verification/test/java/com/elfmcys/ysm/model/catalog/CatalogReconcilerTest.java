package com.elfmcys.ysm.model.catalog;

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
        Files.createDirectories(raw.resolve("sounds"));
        Files.write(raw.resolve("sounds/unknown.mp3"), new byte[] {1, 2, 3});

        var candidate = scan(root);

        assertEquals(0, candidate.snapshot().report().errorCount());
        assertEquals(1, candidate.snapshot().report().warningCount());
        assertEquals(1, candidate.snapshot().report().warnings().size());
        assertEquals(ModelScanWarning.Kind.UNKNOWN_AUDIO, candidate.snapshot().report().warnings().get(0).kind());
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
                .map(event -> event.getMessage().getFormattedMessage())
                .filter(line -> line.contains("molang-parse")).toList();
            assertEquals(10, parseFailures.size());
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
            assertEquals(warning.source(), candidate.snapshot().byModelId().get(warning.modelId()).location().entry());
            assertTrue(warning.syntaxDetails().stream()
                .allMatch(detail -> detail.segmentIndex() == 0 && !detail.reason().isBlank()));
        }
        var rawWarning =
            warnings.stream().filter(value -> value.source().equals("raw-model")).findFirst().orElseThrow();
        assertEquals(4, rawWarning.occurrences());
        assertEquals(
            Set.of(
                new ModelScanWarning.SyntaxDetail(
                    "animations%2Fmain.animation.json/animation/alpha/bone/nest%2Fbone%2Froot/position/0/pre/0", 0, 6,
                    "expected expression"),
                new ModelScanWarning.SyntaxDetail(
                    "animations%2Fmain.animation.json/animation/alpha%2Fbone%2Fnest/bone/root/position/0/pre/0", 0, 6,
                    "expected expression"),
                new ModelScanWarning.SyntaxDetail("functions%2Fbroken.molang", 0, 4, "expected expression"),
                new ModelScanWarning.SyntaxDetail("functions%2Fbroken.molang", 0, 10, "expected expression")),
            Set.copyOf(rawWarning.syntaxDetails()));
        var legacyWarning =
            warnings.stream().filter(value -> value.source().equals("legacy.ysm")).findFirst().orElseThrow();
        assertEquals(6, legacyWarning.occurrences());
        assertEquals(6,
            legacyWarning.syntaxDetails().stream().map(ModelScanWarning.SyntaxDetail::field).distinct().count());
        assertTrue(legacyWarning.syntaxDetails().stream()
            .allMatch(detail -> detail.field().contains("bad") && detail.sourceOffset() == 13
                || detail.field().contains("quoted_note") && detail.sourceOffset() == 21));

        var warm = scan(root);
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
