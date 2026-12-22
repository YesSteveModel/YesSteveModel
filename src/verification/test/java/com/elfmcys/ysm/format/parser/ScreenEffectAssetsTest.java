package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.format.schema.model.ModelFileWriter;
import com.elfmcys.ysm.format.schema.model.effects.EffectPlan;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelExporter;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.storage.TestPreviews;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ShaderSnippetProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.TempResolution;
import com.elfmcys.ysm.proto.mixel.manifest.asset.CommonProto;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static com.elfmcys.ysm.natives.NativeShaderValidator.Variant.*;
import static com.elfmcys.ysm.proto.mixel.asset.model.data.TempResolution.*;
import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(NativeLibraryExtension.class)
class ScreenEffectAssetsTest {
    private static final String FILTER = "vec4 ysm_temp_pass(vec2 uv){return ysm_sample_scene(uv);}";
    private static final String SECOND = """
        vec4 ysm_temp_pass(vec2 uv){
            return ysm_sample_temp(uv + 1.0 / ysm_temp_size());
        }
        """;
    private static final String MIXED = """
        {"textures":{"flow":"skin.png"},"effects":[
          {"name":"shared","screen":{"temp":"a","resolution":"HALF","temp2":"a","composite":"both"}},
          {"name":"surface","geometry":{"bones":["body"],"route":"OVERLAY","fragment":"coat"}},
          {"name":"warp","distortion":{"bones":["body"],"flow_texture_key":"flow","effect_scale":0.2}},
          {"name":"old","screen":{"temp":"a","composite":"one"}},
          {"name":"none","screen":{"composite":"plain"}},
          {"name":"full","screen":{"temp":"a","resolution":"FULL","composite":"one"}},
          {"name":"half","screen":{"temp":"a","resolution":"HALF","composite":"one"}},
          {"name":"quarter","screen":{"temp":"a","resolution":"QUARTER","composite":"one"}},
          {"name":"small","screen":{"temp":"a","resolution":"QUARTER","temp2":"b","composite":"both"}},
          {"name":"down","screen":{"temp":"a","resolution":"HALF","temp2":"b","resolution2":"QUARTER",
            "composite":"both","uses_depth":true,"uses_player_mask":true,
            "parameters":[{"name":"amount","type":"FLOAT","default":1}]}},
          {"name":"up","screen":{"temp":"a","resolution":"QUARTER","temp2":"b","resolution2":"HALF",
            "composite":"both"}}]}
        """;

    @TempDir
    Path temp;
    private Path raw;

    @BeforeEach
    void fixture() throws IOException {
        raw = Files.createDirectory(temp.resolve("raw"));
        Files.writeString(raw.resolve("ysm.json"), """
            {"files":{"player":{"model":{"main":"body.json","arm":"body.json"},
                      "texture":["skin.png"],"effects":"effects.json"}}}
            """);
        Files.writeString(raw.resolve("body.json"), """
            {"minecraft:geometry":[{"bones":[{"name":"body","pivot":[0,0,0]}]}]}
            """);
        try (var preview = TestPreviews.blank()) {
            Files.write(raw.resolve("skin.png"), preview.bytes());
        }
        Files.writeString(raw.resolve("effects.json"), MIXED);
        Files.writeString(raw.resolve("a"), FILTER);
        Files.writeString(raw.resolve("b"), SECOND);
        Files.writeString(raw.resolve("coat"), "void ysm_fragment(out vec4 color){color=vec4(1);}");
        Files.writeString(raw.resolve("plain"), "vec4 ysm_composite(vec2 uv){return ysm_sample_scene(uv);}");
        Files.writeString(raw.resolve("one"), "vec4 ysm_composite(vec2 uv){return ysm_sample_temp(uv);}");
        Files.writeString(raw.resolve("both"),
            "vec4 ysm_composite(vec2 uv){return ysm_sample_temp(uv)+ysm_sample_temp2(uv);}");
    }

    private static ManagedContainer open(Path path) throws IOException {
        return ManagedContainer.openDirect(path, new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("fixture")));
    }

    private Path compile() {
        try (var directory = new Directory(raw)) {
            return ModelParser.parse(directory, temp, DefaultAnimationFilter.keepAll());
        }
    }

    @Test
    void capturedSecondSourceAndPassOrderSurviveStandaloneExport() throws Exception {
        final Path staged;
        try (var directory = new Directory(raw); var captured = ModelParser.capture(directory)) {
            Files.writeString(raw.resolve("b"), "broken");
            assertNotEquals(captured.modelId(), ModelParser.scanModelHash(directory));
            Files.delete(raw.resolve("b"));
            assertThrows(UncheckedIOException.class, () -> ModelParser.capture(directory));
            var result =
                ModelParser.compile(captured.data().asVirtualFileSystem(), temp, DefaultAnimationFilter.keepAll());
            assertEquals(captured.modelId(), result.modelHash());
            staged = result.stagedContainer();
        }
        Files.move(raw, temp.resolve("removed"));
        var output = temp.resolve("portable.ysm");
        var source = open(staged);
        try (var representation = source.representation(); var preview = TestPreviews.blank()) {
            checkMixed(source);
            ModelExporter.export(source, preview, output, null);
        }
        Files.delete(staged);
        var exported = open(output);
        try (var representation = exported.representation()) {
            checkMixed(exported);
        }
    }

    private static void checkMixed(ManagedContainer content) throws IOException {
        var target = content.modelFile().getPlayer();
        var model = target.readDefinitionWithBindPose(() -> false, content.chunks());
        var effects = model.definition().effectsUnsafe();
        assertEquals(List.of("a", "both", "coat", "one", "plain", "b"),
            effects.shaderSnippets().stream().map(ShaderSnippetProto::path).toList());
        var entries = model.effects().entries();
        assertEquals(11, entries.size());
        var shared = entries.get(0).definition().screen();
        assertEquals(0, shared.temp().orElseThrow());
        assertEquals(0, shared.temp2().orElseThrow());
        assertFalse(shared.hasResolution2());
        checkScreen(entries.get(0), "shared", "both", HALF, HALF);
        var passes = entries.get(0).passes();
        assertEquals("a", passes.get(1).fragmentPath());
        assertNotEquals(passes.get(0).prepared().program(TEMP).digest, passes.get(1).prepared().program(TEMP).digest);
        var geometry = entries.get(1).passes();
        assertEquals(1, geometry.size());
        assertEquals(DIRECT_OVERLAY, geometry.get(0).role());
        assertEquals("coat", geometry.get(0).fragmentPath());
        assertEquals("surface", geometry.get(0).effect());
        assertTrue(entries.get(2).passes().isEmpty());
        assertFalse(entries.get(3).definition().screen().hasResolution());
        checkScreen(entries.get(3), "old", "one", FULL);
        checkScreen(entries.get(4), "none", "plain");
        assertEquals(FULL, entries.get(5).definition().screen().resolution().orElseThrow());
        checkScreen(entries.get(5), "full", "one", FULL);
        checkScreen(entries.get(6), "half", "one", HALF);
        checkScreen(entries.get(7), "quarter", "one", QUARTER);
        checkScreen(entries.get(8), "small", "both", QUARTER, QUARTER);
        checkScreen(entries.get(9), "down", "both", HALF, QUARTER);
        checkScreen(entries.get(10), "up", "both", QUARTER, HALF);
        for (var pass : entries.get(9).passes()) {
            assertEquals(List.of(0), pass.prepared().offsets());
            assertEquals(16, pass.prepared().parameterBytes());
        }
        assertEquals("b", entries.get(10).passes().get(1).fragmentPath());
    }

    private static void checkScreen(EffectPlan.Entry entry, String name, String composite, TempResolution... outputs) {
        var passes = entry.passes();
        assertEquals(outputs.length + 1, passes.size(), name);
        for (int i = 0; i < passes.size(); i++) {
            var pass = passes.get(i);
            assertEquals(name, pass.effect());
            assertEquals(i, pass.visibleTemps());
            assertEquals(i < outputs.length ? TEMP : COMPOSITE, pass.role());
            assertEquals(i < outputs.length ? outputs[i] : FULL, pass.resolution());
            assertEquals(pass.role(), pass.prepared().program(pass.role()).variant);
        }
        if (outputs.length > 0)
            assertEquals("a", passes.get(0).fragmentPath());
        assertEquals(composite, passes.get(outputs.length).fragmentPath());
    }

    @Test
    void malformedSourceCannotBecomeAValidShorterChain() throws Exception {
        for (var fields : List.of("\"temp2\":\"a\"", "\"resolution\":\"HALF\"", "\"resolution2\":\"QUARTER\"",
            "\"temp\":\"a\",\"resolution2\":\"HALF\"", "\"temp\":\"a\",\"temp2\":\"a\"",
            "\"temp\":\"a\",\"temp2\":\"a\",\"resolution\":\"FULL\",\"resolution2\":\"HALF\"",
            "\"temp\":\"a\",\"temp2\":\"a\",\"resolution\":\"HALF\",\"resolution2\":\"FULL\"",
            "\"temp\":\"a\",\"temp2\":\"a\",\"resolution\":\"HALF\",\"resolution2\":\"EIGHTH\"",
            "\"temp\":\"a\",\"temp2\":\"a\",\"resolution\":\"HALF\",\"temp3\":\"a\"")) {
            Files.writeString(raw.resolve("effects.json"), """
                {"effects":[{"name":"bad","screen":{"composite":"plain",%s}}]}
                """.formatted(fields));
            assertThrows(UncheckedIOException.class, this::compile, fields);
        }
    }

    @Test
    void identicalBytesAtDifferentPathsCountButRepeatedReferencesDoNot() throws Exception {
        var effects = new ArrayList<String>();
        for (int i = 0; i < 32; i++) {
            Files.writeString(raw.resolve("temp" + i), FILTER);
            effects.add("""
                {"name":"e%1$d","screen":{"temp":"temp%1$d","temp2":"temp%1$d","resolution":"HALF","composite":"both"}}
                """.formatted(i));
        }
        Files.writeString(raw.resolve("effects.json"),
            "{\"effects\":[" + String.join(",", effects.subList(0, 31)) + "]}");
        var content = open(compile());
        try (var representation = content.representation()) {
            var model = content.modelFile().getPlayer().readDefinitionWithBindPose(() -> false, content.chunks());
            assertEquals(32, model.definition().effectsUnsafe().shaderSnippets().size());
            assertEquals("temp30", model.effects().entries().get(30).passes().get(1).fragmentPath());
        }
        Files.writeString(raw.resolve("effects.json"), "{\"effects\":[" + String.join(",", effects) + "]}");
        assertThrows(UncheckedIOException.class, this::compile);
    }

    @Test
    void independentInvalidDefinitionPassesMetadataButCannotReplaceAnExport() throws Exception {
        Files.writeString(raw.resolve("effects.json"), """
            {"effects":[{"name":"blur","screen":{"temp":"a","resolution":"HALF","temp2":"b","composite":"both"}}]}
            """);
        var source = open(compile());
        var output = temp.resolve("portable.ysm");
        try (var representation = source.representation(); var preview = TestPreviews.blank()) {
            ModelExporter.export(source, preview, output, null);
            var previous = Files.readAllBytes(output);
            var view = source.modelFile();
            var target = view.getPlayer();
            var model = target.readDefinition(() -> false, source.chunks());
            var effects = model.effectsUnsafe();
            var blur = effects.effects().get(0);
            var screen = blur.screen();
            var bad = temp.resolve("independent.mxc");
            for (var invalid : List.of(screen.withResolution2Value(3), screen.withResolutionValue(-1),
                screen.withResolution2(FULL), screen.withResolution(FULL), screen.toBuilder().clearResolution().build(),
                screen.toBuilder().clearTemp().clearResolution().build(),
                screen.toBuilder().clearTemp2().setResolution2(HALF).build(),
                screen.withTemp2(screen.composite().orElseThrow()), screen.withTemp2(-1),
                screen.toBuilder().clearComposite().build(), screen.withTemp(screen.temp2().orElseThrow()))) {
                // The first declaration keeps every snippet reachable and validates the later pass's source first.
                var changed = effects.toBuilder().addEffects(blur.withName("invalid").withScreen(invalid)).build();
                try (var writer = new ModelFileWriter(); var image = preview.open();
                    var file = Files.newByteChannel(bad, StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                    var skin = target.textureDescriptor("skin");
                    var uv = skin.uv().withFormat("PNG").withBlobId(writer.addImageBlob(image));
                    var descriptor = target.descriptor().toBuilder().putTextures("skin", skin.withUv(uv))
                        .setBlobId(writer.addProtoBlob(model.withEffects(changed), 0)).build();
                    writer.setManifest(view.getManifest().toBuilder().setCommonAssets(CommonProto.newBuilder().build())
                        .clearRenderTargets().addRenderTargets(descriptor).build());
                    writer.write(file);
                }
                var reopened = open(bad);
                try (var ignored = reopened.representation()) {
                    var player = reopened.modelFile().getPlayer();
                    var failure = assertThrows(IOException.class,
                        () -> player.readDefinitionWithBindPose(() -> false, reopened.chunks()));
                    assertTrue(failure.getMessage().contains("invalid"), failure::toString);
                    if (invalid.temp().equals(screen.temp2()))
                        assertTrue(failure.getMessage().contains("player/invalid TEMP1 FRAGMENT b:2"),
                            failure::toString);
                    var rejected = assertThrows(IOException.class, () -> ModelExporter.export(reopened, preview, output,
                        null, action -> fail("Invalid declaration reached commit")));
                    assertEquals(failure.getMessage(), rejected.getMessage());
                }
                assertArrayEquals(previous, Files.readAllBytes(output));
            }
        }
    }
}
