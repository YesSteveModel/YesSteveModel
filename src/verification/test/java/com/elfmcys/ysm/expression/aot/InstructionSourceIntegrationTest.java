package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.HostAvailability;
import com.elfmcys.ysm.expression.host.InvocationInputs;
import com.elfmcys.ysm.expression.host.TestComponentHolders;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.format.legacy.LegacyContainerHeader;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.RawCompileResult;
import com.elfmcys.ysm.format.parser.RawModelDiagnostic;
import com.elfmcys.ysm.format.schema.file.FileChunkDataSource;
import com.elfmcys.ysm.format.schema.model.ModelFileView;
import com.elfmcys.ysm.model.catalog.RawModelImporter;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.render.AnimationInputStore;
import com.elfmcys.ysm.model.resource.client.render.AnimationProtoMapper;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.ConvertedObjectStore;
import com.elfmcys.ysm.natives.legacy.LegacyModelImportException;
import com.elfmcys.ysm.natives.legacy.LegacyModelImporter;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.testutil.LegacyRawBundleFixture;
import com.elfmcys.ysm.util.ProtoUtil;
import com.elfmcys.ysm.util.StringPool;
import com.google.gson.Gson;
import dev.semaweave.program.PortableProgramCodecs;
import dev.semaweave.program.ProgramNode;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.imageio.ImageIO;
import net.minecraft.world.entity.Entity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.*;

class InstructionSourceIntegrationTest {
    private static final String ANIMATION = "animation.fixture.";
    private static final String CONTROLLER = "controller.animation.fixture";
    private static final String QUOTED_NOTE = "'note: ysm.bone_rot('LeftM1').x';";
    private static final String BROKEN_PREFIX = "'a' + ; v.x=1; 'tail';";
    private static final String QUOTED_WRITE = "'intro'; v.x=1; 'end';";
    private static final MolangFrontend.SourceLocation ORACLE = new MolangFrontend.SourceLocation("fixture/oracle");

    @ParameterizedTest
    @CsvSource({"0,,2.7.0", "0,false,3.0.0-rc.1", "0,true,2.7.0", "0,false,invalid", "0,false,", "1,,2.7.0",
        "1,false,3.0.0-rc.1", "1,true,2.7.0", "2,,2.7.0", "2,false,3.0.0-rc.1", "2,true,2.7.0"})
    void editableSourcesUseTheirManifestAndApplyTheMergeSwitchOnce(int envelope, Boolean merge, String origin,
        @TempDir Path root) throws Exception {
        var input = writeRawFixture(root, envelope, merge, origin);
        var importer = new RawModelImporter(DefaultAnimationFilter.keepAll());
        try (var shared = new AtomicSharedCache(root.resolve("cache")); var captured = importer.capture(input)) {
            var artifacts = new ExpressionArtifactStore(root.resolve("cache"), shared);
            var result = importer.convert(captured, root.resolve("converted"));
            var effective = origin == null ? "3.0.0" : origin;
            var historical = "2.7.0".equals(effective);
            var merged = Boolean.TRUE.equals(merge);
            assertEquals(effective, captured.originVer());
            var scenarios = List.of(new Expected("boundary", "v.x??0", merged ? -1 : 1, historical && !merged ? 2 : 1),
                new Expected("returning", "v.x??0", historical && !merged ? 2 : 0, historical && !merged ? 2 : 1),
                new Expected("bad", "v.x??0", historical ? 0 : 2, 1),
                new Expected("branch", "v.x??0", historical && !merged ? 2 : 0, historical && !merged ? 3 : 1),
                new Expected("sum", "v.x??7", merged ? 3 : 7, historical && !merged ? 2 : 1),
                new Expected("chain", "v.a*100+v.b*10+v.c", 555, 1), new Expected("empty", "v.x??0", 0, 0),
                new Expected("quoted_note", "v.x??0", 0, 1), new Expected("quoted_write", "v.x??0", 1, 1),
                new Expected("broken_prefix", "v.x??0", historical ? 0 : 1, 1));
            assertEquals((merged ? 3 : historical ? 6 : 4) * 3, result.diagnostics().size());
            assertEquals(3, result.diagnostics().stream()
                .filter(warning -> warning.sourceFailure().location().value().contains("bad")).count());
            try (var direct = new ConvertedObjectStore(shared).stage();
                var vfs = envelope == 0 ? new com.elfmcys.ysm.format.vfs.Directory(input)
                    : com.elfmcys.ysm.natives.NativeArchive.open(input.toString())) {
                var converted = importer.convert(vfs, direct);
                assertEquals(result.modelHash(), converted.modelHash());
                assertEquals(result.diagnostics(), converted.diagnostics());
            }
            var inputs = new AnimationInputStore(root.resolve("cache"), shared);
            var factory = factory(artifacts, inputs);
            assertExecution(result, effective, scenarios, factory, ModelResourcePurpose.GUI,
                ExpressionArtifactStore.Source.COLD);
        }
    }

    @Test
    void modernRawRecoveryExecutesOnlyTheSurvivingStatements(@TempDir Path root) throws Exception {
        var scripts = new LinkedHashMap<String, List<String>>();
        scripts.put("taken", List.of("1 ? {", "v.before=1", "return v.bad=;", "v.after=2", "}"));
        scripts.put("untaken", List.of("0 ? {", "v.before=1", "return v.bad=;", "v.after=2", "}"));
        scripts.put("unclosed", List.of("1 ? { v.before=1;", "v.after=2;"));
        scripts.put("missing_separator", List.of("v.before=1 v.bad=2; v.after=3;"));
        scripts.put("quote_split", List.of("v.bad = '", "v.after=2;"));
        scripts.put("quote_same", List.of("v.bad = ';\nv.after=2;"));
        scripts.put("comment_split", List.of("'intro'; v.before=1; 'end'; // v.bad=7;", "v.after=2;"));
        var source = writeRawFixture(root, 0, false, "3.0.0", scripts);
        var importer = new RawModelImporter(DefaultAnimationFilter.keepAll());
        try (var captured = importer.capture(source); var shared = new AtomicSharedCache(root.resolve("cache"))) {
            var result = importer.convert(captured, root.resolve("converted"));
            assertEquals(18, result.diagnostics().size());
            var observation = "(v.before??0)*100+(v.bad??0)*10+(v.after??0)";
            var scenarios = List.of(new Expected("taken", observation, 102, 1),
                new Expected("untaken", observation, 0, 1), new Expected("unclosed", observation, 2, 1),
                new Expected("missing_separator", observation, 3, 1), new Expected("quote_split", observation, 2, 1),
                new Expected("quote_same", observation, 0, 1), new Expected("comment_split", observation, 102, 1));
            var cache = root.resolve("cache");
            assertExecution(result, "3.0.0", scenarios,
                factory(new ExpressionArtifactStore(cache, shared), new AnimationInputStore(cache, shared)),
                ModelResourcePurpose.GUI, ExpressionArtifactStore.Source.COLD);
        }
    }

    @ParameterizedTest
    @CsvSource({"v31-origin32-multi,true,false", "v32-origin32-single,true,true", "v32-origin32-multi,true,false",
        "v32-origin33-single,false,true", "v32-origin33-multi,false,false"})
    void legacyJniUsesTheStoredBoundaries(String source, boolean historical, boolean single, @TempDir Path root)
        throws Exception {
        var result = importLegacy(source, root);
        var scenarios = List.of(new Expected("boundary", "v.x??0", single ? -1 : 1, historical && !single ? 2 : 1),
            new Expected("returning", "v.x??0", historical && !single ? 2 : 0, historical && !single ? 2 : 1),
            new Expected("bad", "v.x??0", historical ? 0 : 2, 1),
            new Expected("round_trip", "(v.text=='模型'?10:0)+(v.count??0)", 12, historical ? 4 : 1),
            new Expected("empty", "v.x??0", 0, 0), new Expected("quoted_note", "v.x??0", 0, 1),
            new Expected("quoted_write", "v.x??0", 1, 1));
        assertEquals(6, result.diagnostics().size());
        for (var diagnostic : result.diagnostics()) {
            assertEquals(RawModelDiagnostic.Kind.MOLANG_SYNTAX_DEGRADED, diagnostic.kind());
            var nestedQuote = diagnostic.sourceFailure().location().value().contains("quoted_note");
            assertTrue(nestedQuote || diagnostic.sourceFailure().location().value().contains("bad"));
            assertEquals(0, diagnostic.sourceFailure().segmentIndex());
            assertEquals(nestedQuote ? QUOTED_NOTE.indexOf("LeftM1") : 13, diagnostic.sourceFailure().sourceOffset());
        }
        var cache = root.resolve("cache");
        try (var shared = new AtomicSharedCache(cache)) {
            var artifacts = new ExpressionArtifactStore(cache, shared);
            var inputs = new AnimationInputStore(cache, shared);
            var factory = factory(artifacts, inputs);
            var origin = historical ? "2.7.0" : "3.0.0";
            assertExecution(result, origin, scenarios, factory, ModelResourcePurpose.GUI,
                ExpressionArtifactStore.Source.COLD);
            if (source.equals("v32-origin32-multi")) {
                assertExecution(result, origin, scenarios, factory, ModelResourcePurpose.FULL,
                    ExpressionArtifactStore.Source.COLD);
                artifacts.awaitPersistence();
                inputs.awaitPersistence();
                artifacts.clearMemory();
                inputs.clearMemory();
                assertExecution(result, origin, scenarios, factory, ModelResourcePurpose.FULL,
                    ExpressionArtifactStore.Source.DISK);
                inputs.clearMemory();
                assertExecution(result, origin, scenarios, factory, ModelResourcePurpose.GUI,
                    ExpressionArtifactStore.Source.DISK);
            }
        }
    }

    @Test
    void explicitLegacyOutputFailureKeepsExistingOutputAndSource(@TempDir Path root) throws Exception {
        var previous = importLegacy("v32-origin32-multi", root);
        var output = previous.stagedContainer().getParent();
        var source = Files.writeString(root.resolve("invalid.ysm"), "invalid legacy input");
        assertThrows(LegacyModelImportException.class, () -> new LegacyModelImporter().stage(source, output));

        try (var files = Files.list(output)) {
            assertEquals(List.of(previous.stagedContainer()), files.toList());
        }
        try (var channel = FileChannel.open(previous.stagedContainer())) {
            assertEquals(previous.modelHash(), new ModelFileView(channel).getModelHash());
        }
        assertEquals("invalid legacy input", Files.readString(source));
    }

    @Test
    void preservesTheHistoricalZeroFallbackAndTheNewUnsetInTheReopenedPrograms(@TempDir Path root) throws Exception {
        for (var historical : new boolean[] {true, false}) {
            var caseRoot = Files.createDirectory(root.resolve(Boolean.toString(historical)));
            var result = importLegacy(historical ? "v32-origin32-multi" : "v32-origin33-multi", caseRoot);
            var source = new FileChunkDataSource(result.stagedContainer());
            try (var channel = FileChannel.open(result.stagedContainer());
                var shared = new AtomicSharedCache(caseRoot.resolve("cache"))) {
                var model = new ModelFileView(channel);
                var target = model.getPlayer();
                var definition = target.readDefinition(() -> false, source);
                var timeline = definition.animationFiles().get("main").animations().stream()
                    .filter(anim -> anim.name().equals(ANIMATION + "bad")).findFirst().orElseThrow()
                    .instructionKeyframes().get(0).programs();
                var state = definition.animationControllers().get("fixture").controllers().get(0).states().stream()
                    .filter(value -> value.name().equals("bad")).findFirst().orElseThrow();
                for (var field : List.of(timeline, state.onEntry(), state.onExit())) {
                    var roots = PortableProgramCodecs.v1().decode(EncodedProgramMapper.fromProto(field.get(0))).roots();
                    if (historical) {
                        assertEquals(List.of(new ProgramNode.F32(0)), roots);
                    } else {
                        assertEquals(3, roots.size());
                        assertInstanceOf(ProgramNode.Unset.class, roots.get(1));
                    }
                }
                var roundTrip = ANIMATION + "round_trip";
                var clip = definition.animationFiles().get("main").animations().stream()
                    .filter(anim -> anim.name().equals(roundTrip)).findFirst().orElseThrow();
                var inputs = new AnimationInputStore(caseRoot.resolve("cache"), shared);
                var request = AnimationInputStore.prepare(model.getFileView().getAssetView().getContainerId(),
                    target.id(), ExpressionSet.MAIN, definition);
                assertEquals(AnimationInputStore.Source.COLD, inputs.acquire(request).source());
                inputs.awaitPersistence();
                inputs.clearMemory();
                var reopened = inputs.acquire(request);
                assertEquals(AnimationInputStore.Source.DISK, reopened.source());
                var baked = reopened.animations().source().load("main", roundTrip);
                assertEquals(clip.instructionKeyframes().get(0).programs(),
                    baked.instructionKeyframes().get(0).programs());
            }
        }
    }

    @Test
    void builtinBuildRetainsBothWarningPhasesAndRejectsDamagedInputs(@TempDir Path root) throws Exception {
        var builtin = Files.createDirectory(root.resolve("builtin"));
        var raw = Files.move(
            writeRawFixture(root, 0, false, "3.0.0",
                Map.of("syntax", List.of("v.x=1; v.bad=; v.x=2;"), "static", List.of("v.x=1; break; v.x=2;"),
                    "quoted_note", List.of(QUOTED_NOTE), "quoted_write", List.of(QUOTED_WRITE))),
            builtin.resolve("default"));
        var library = Objects.requireNonNull(System.getenv("YSM_NATIVE_PATH"));
        var contract = root.resolve("contract.json").toString();
        var index = root.resolve("index.json").toString();
        var receipt = root.resolve("receipt.json");
        var history = Files.writeString(root.resolve("history.json"), "{\"animations\":[]}").toString();
        var work = root.resolve("work").toString();
        com.elfmcys.ysm.tool.BuiltinModelIndexTool
            .main(new String[] {"generate-default-contract", library, raw.toString(), contract, work});
        com.elfmcys.ysm.tool.BuiltinModelIndexTool
            .main(new String[] {"generate-index", library, builtin.toString(), index, work, contract, history});
        String[] verify = {"verify", library, builtin.toString(), receipt.toString(), work, index, contract};
        com.elfmcys.ysm.tool.BuiltinModelIndexTool.main(verify);
        var report = com.google.gson.JsonParser.parseString(Files.readString(receipt)).getAsJsonObject();
        var syntax = report.getAsJsonArray("conversionWarnings");
        var semantic = report.getAsJsonArray("statementWarnings");
        assertEquals(6, syntax.size(), syntax.toString());
        assertEquals(5, semantic.size(), semantic.toString());
        var uniqueLocations = new java.util.HashSet<String>();
        for (var entry : syntax) {
            var warning = entry.getAsString();
            var expectedOffset = warning.contains("quoted_note") ? QUOTED_NOTE.indexOf("LeftM1") : 13;
            assertTrue(warning.startsWith("default/") && warning.contains("segment=0")
                && warning.contains("offset=" + expectedOffset) && warning.contains("reason="), warning);
        }
        for (var entry : semantic) {
            var warning = entry.getAsString();
            assertTrue(warning.startsWith("default/player/") && warning.contains("static")
                && warning.contains("node=r1 reason=INVALID_CONTROL"), warning);
            assertTrue(uniqueLocations.add(warning), warning);
        }
        var animation = raw.resolve("animation.json");
        var before = Files.readString(animation);
        var changed = before.replace("v.x", "v.changed");
        assertNotEquals(before, changed);
        Files.writeString(animation, changed);
        var mismatch =
            assertThrows(java.io.IOException.class, () -> com.elfmcys.ysm.tool.BuiltinModelIndexTool.main(verify));
        assertTrue(mismatch.getMessage().contains("hash mismatch"), mismatch::getMessage);
        assertFalse(Files.exists(receipt));
        Files.writeString(animation, "{");
        assertThrows(java.io.IOException.class, () -> com.elfmcys.ysm.tool.BuiltinModelIndexTool.main(verify));
        assertFalse(Files.exists(receipt));
    }

    private static RawCompileResult importLegacy(String name, Path root) throws Exception {
        var input = root.resolve(name + ".ysm");
        try (var fixture = InstructionSourceIntegrationTest.class
            .getResourceAsStream("/molang-instruction-fixtures/" + name + ".ysm")) {
            Files.copy(Objects.requireNonNull(fixture), input);
        }
        assertEquals(LegacyContainerHeader.Version.V3_ENCRYPTED, LegacyContainerHeader.probe(input));
        return new LegacyModelImporter().stage(input, root.resolve("converted"));
    }

    private static void assertExecution(RawCompileResult result, String origin, List<Expected> scenarios,
        RenderTargetExpressionModuleFactory factory, ModelResourcePurpose purpose,
        ExpressionArtifactStore.Source cacheSource) throws Exception {
        var source = new FileChunkDataSource(result.stagedContainer());
        try (var channel = FileChannel.open(result.stagedContainer())) {
            var model = new ModelFileView(channel);
            assertEquals(origin, model.getManifest().info().properties().originVer());
            var target = model.getPlayer();
            var definition = target.readDefinition(() -> false, source);
            var tests = AnimationFileProto.newBuilder();
            for (var expected : scenarios) {
                tests.addAnimations(AnimationProto.newBuilder().setName("observe_" + expected.name())
                    .setBlendWeight(ExpressionValueProto.newBuilder().setProgram(probe(expected.observation())).build())
                    .build());
            }
            var inputs = definition.toBuilder().putAnimationFiles("observations", tests.build()).build();
            var settings = model.getMetadata().getSettings();
            var binding = factory.expressionBinding();
            if (purpose.isGui())
                binding = factory.linkInterpreterBinding(binding);
            try (var store = factory.createStore(() -> false, model.getFileView().getAssetView().getContainerId(),
                target.id(), ExpressionSet.MAIN, binding, inputs, model.getCommon().readStringData(() -> false, source),
                settings, ProtoUtil.serializeToArray(settings), purpose, model.getMetadata().expressionOptions());
                var preparation = store.prepare()) {
                assertEquals(cacheSource, store.diagnostics().source());
                var controllers = AnimationProtoMapper.controllerFile(definition.animationControllers().get("fixture"),
                    "fixture", preparation.programBinder());
                preparation.initialize(preparation.animations(List.of("main", "observations")), null,
                    Map.of("fixture", controllers), Map.of(), Map.of());
                var states = controllers.animationControllers().get(CONTROLLER).states();
                for (var expected : scenarios) {
                    var clip = store.get(ANIMATION + expected.name());
                    assertEquals(expected.units() == 0 ? 0 : 1, clip.customInstructionKeyframes.size());
                    var timeline = clip.customInstructionKeyframes.isEmpty() ? List.<VoidProgram>of()
                        : List.of(clip.customInstructionKeyframes.get(0).getEventData());
                    var state = states.get(StringPool.computeIfAbsent(expected.name()));
                    var observed = store.get("observe_" + expected.name()).blendWeight;
                    for (var field : List.of(timeline, state.onEntry(), state.onExit())) {
                        assertEquals(expected.units(), field.size(), expected.name());
                        try (var runtime = new EntityExpressionRuntime()) {
                            runtime.replace(store, TestComponentHolders.linkageScope());
                            var value = runtime.update(
                                new EntityExpressionRuntime.InvocationInputs(new InvocationInputs<Entity>() {}),
                                evaluation -> {
                                    field.forEach(evaluation::execute);
                                    var observedValue = evaluation.evaluate(observed);
                                    assertTrue(evaluation.failure().isEmpty());
                                    return observedValue;
                                });
                            assertEquals(expected.value(), value, expected.name());
                        }
                    }
                }
            }
        }
    }

    private static ProgramProto probe(String source) throws Exception {
        return EncodedProgramMapper
            .toProto(new MolangFrontend().compile(source, MolangFrontend.SourceMode.EXPRESSION, ORACLE).program());
    }

    private static RenderTargetExpressionModuleFactory factory(ExpressionArtifactStore artifacts,
        AnimationInputStore inputs) {
        return new RenderTargetExpressionModuleFactory(artifacts, inputs, ExpressionHost.create(HostAvailability.all()),
            new ExpressionEngineMetrics());
    }

    private static Path writeRawFixture(Path root, int envelope, Boolean merge, String origin) throws Exception {
        var scripts = new LinkedHashMap<String, List<String>>();
        scripts.put("boundary", List.of("v.x = 1", "-2;"));
        scripts.put("returning", List.of("return 1;", "v.x=2;"));
        scripts.put("bad", List.of("v.x=1; v.bad=; v.x=2;"));
        scripts.put("branch", List.of("0 ? {", "v.x=2;", "}"));
        scripts.put("sum", List.of("v.x = 1 +", "2;"));
        scripts.put("chain", List.of("v.c=4; v.a = v.b = (v.c = v.c + 1);"));
        scripts.put("empty", List.of());
        scripts.put("quoted_note", List.of(QUOTED_NOTE));
        scripts.put("broken_prefix", List.of(BROKEN_PREFIX));
        scripts.put("quoted_write", List.of(QUOTED_WRITE));
        return writeRawFixture(root, envelope, merge, origin, scripts);
    }

    private static Path writeRawFixture(Path root, int envelope, Boolean merge, String origin,
        Map<String, List<String>> scripts) throws Exception {
        var animations = new LinkedHashMap<String, Object>();
        var states = new LinkedHashMap<String, Object>();
        scripts.forEach((name, lines) -> {
            animations.put(ANIMATION + name, Map.of("timeline", Map.of("0", lines)));
            states.put(name, Map.of("on_entry", lines, "on_exit", lines));
        });
        var properties = new LinkedHashMap<String, Object>();
        if (origin != null)
            properties.put("origin_ver", origin);
        if (merge != null)
            properties.put("merge_multiline_expr", merge);

        var gson = new Gson();
        var members = new LinkedHashMap<String, byte[]>();
        var manifest = Map.of("properties", properties, "files",
            Map.of("player",
                Map.of("model", Map.of("main", "model.json", "arm", "model.json"), "texture", List.of("skin.png"),
                    "animation", Map.of("main", "animation.json"), "animation_controllers", List.of("fixture.json"))));
        members.put("ysm.json", utf8(gson.toJson(manifest)));
        members.put("model.json", utf8("{\"minecraft:geometry\":[{\"bones\":[]}]}"));
        members.put("animation.json", utf8(gson.toJson(Map.of("animations", animations))));
        members.put("fixture.json", utf8(gson.toJson(Map.of("animation_controllers",
            Map.of(CONTROLLER, Map.of("initial_state", states.keySet().iterator().next(), "states", states))))));
        var png = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB), "PNG", png));
        members.put("skin.png", png.toByteArray());

        if (envelope == 0) {
            var directory = Files.createDirectory(root.resolve("raw"));
            for (var member : members.entrySet()) {
                Files.write(directory.resolve(member.getKey()), member.getValue());
            }
            return directory;
        }
        var archive = Files.write(root.resolve("raw.ysm"), LegacyRawBundleFixture.write(envelope, members));
        assertEquals(envelope == 1 ? LegacyContainerHeader.Version.V1_RAW : LegacyContainerHeader.Version.V2_RAW,
            LegacyContainerHeader.probe(archive));
        return archive;
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private record Expected(String name, String observation, float value, int units) {
    }
}
