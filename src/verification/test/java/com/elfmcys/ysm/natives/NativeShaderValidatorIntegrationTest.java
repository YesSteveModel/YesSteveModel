package com.elfmcys.ysm.natives;

import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.IntStream;

import static com.elfmcys.ysm.natives.NativeShaderValidator.*;
import static com.elfmcys.ysm.natives.NativeShaderValidator.Variant.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class NativeShaderValidatorIntegrationTest {
    private static final String DUAL = """
        #ifdef LOCAL
        #error vertex macro leak
        #endif
        void ysm_fragment(out vec4 c, out vec3 e) {
            float x = 1;
            c = vec4(v_worldNormal, x);
            e = vec3(float(packUnorm2x16(v_uv)));
        }
        """;

    private static Snippet snippet(String path, String code) {
        return new Snippet(path, code.getBytes(StandardCharsets.UTF_8));
    }

    private static Request request(Variant pass, String body) {
        return new Request("player", "test", pass, Inputs.EMPTY, null, snippet("test.glsl", body));
    }

    @Test
    void bothEndpointsValidateAndOnlyClientRetainsReachablePrograms() {
        var reference = request(WBOIT_3ATT, DUAL);
        var equivalent = new Request("player", "other", WBOIT_3ATT, Inputs.EMPTY, null, snippet("other.frag", DUAL));
        var closure = List.of(reference, equivalent, request(DIRECT_DUAL, DUAL));
        validateOnly(closure);
        var result = prepare(closure);
        assertSame(result.get(0), result.get(1));
        var weighted = result.get(0);
        assertEquals(4, weighted.programs().size());
        assertEquals(4, weighted.programs().stream().map(p -> p.digest).distinct().count());
        for (var program : weighted.programs()) {
            var sources = program.assembleVariant();
            assertEquals(program.vertexBytes, sources.vertex().length);
            assertEquals(program.fragmentBytes, sources.fragment().length);
            assertTrue(new String(sources.fragment(), StandardCharsets.UTF_8).contains("#line 1 2\n"));
            assertTrue(new String(sources.fragment(), StandardCharsets.UTF_8).contains("ysm_fragment"));
            assertTrue(new String(sources.vertex(), StandardCharsets.UTF_8).startsWith("#version 410 core"));
            assertEquals(new Block("YsmFrameBlock", 0, 640), program.blocks.get(0));
        }
        for (var pass : List.of(DIRECT_OVERLAY, DIRECT_DUAL))
            assertEquals(result.get(2).program(pass).digest, weighted.program(pass).digest);
        assertThrows(IllegalArgumentException.class, () -> weighted.program(DIRECT_EMISSION));
    }

    @Test
    void changesInStagePermissionsAndReferencesAreIndependent() {
        var vertex = snippet("test.vert", """
            #define LOCAL ysm_sample_tex0
            vec3 ysm_vertex_offset(const vec3 p, vec3 c, vec3 n, vec2 uv) {
                return LOCAL(uv).xyz;
            }
            """);
        var params = List.of(new Parameter(Type.VEC3, "tint"), new Parameter(Type.BOOL, "flag"));
        var data = new Inputs(false, false, false, 0, List.of(Texture.DATA), params);
        var color = new Inputs(false, false, false, 0, List.of(Texture.COLOR), params);
        var good = new Request("target", "data", DIRECT_DUAL, data, vertex, snippet("test.frag", DUAL));
        var bad = new Request("target", "color", DIRECT_DUAL, color, vertex, good.fragment());
        var result = prepare(List.of(good)).get(0);
        assertEquals(List.of(0, 12), result.offsets());
        assertEquals(16, result.parameterBytes());
        assertTrue(new String(result.program(DIRECT_DUAL).assembleVariant().vertex(), StandardCharsets.UTF_8)
            .contains("#line 1 1\n"));
        var error = assertThrows(Rejected.class, () -> validateOnly(List.of(good, bad)));
        assertSame(bad, error.request);
        assertEquals(Stage.VERTEX, error.stage);
        assertEquals(3, error.line);
        assertTrue(error.getMessage().contains("test.vert:3"));
    }

    @Test
    void rejectsIllegalBytesDirectivesEntryAndUnusedOperations() {
        var invalid = new Request("player", "broken", DIRECT_OVERLAY, Inputs.EMPTY, null,
            new Snippet("bad.frag", new byte[] {(byte)0xff}));
        assertThrows(Rejected.class, () -> validateOnly(List.of(invalid)));
        for (String prefix : List.of("#if 0\n#version 410\n#endif\n", "#pragma foo\n", "#line 1\n",
            "#extension all : warn\n", "#define ysm_fragment f\n", "uniform vec3 x;\n", "in vec3 x;\n",
            "layout(location = 3) out vec4 x;\n", "void unused(){v_worldNormal.x++;}\n",
            "void unused(){gl_FragDepth=0.5;}\n", "void unused(){ysm_sample_player_mask(v_uv);}\n",
            "void unused(){ysm_out_overlay=vec4(0);}\n", "void unused(){gl_Position=vec4(0);}\n"))
            assertThrows(Rejected.class, () -> validateOnly(List.of(request(WBOIT_3ATT, prefix + DUAL))), prefix);
        for (String body : List.of("vec4 ysm_composite(vec2 uv){return ysm_sample_temp(uv);}",
            "vec4 ysm_composite(vec2 uv){return vec4(ysm_sample_depth(uv));}",
            "#define DROP discard\nvoid hidden(){DROP;}\nvec4 ysm_composite(vec2 uv){return vec4(1);}",
            "vec4 ysm_composite(vec2 uv){return vec3(0);}"))
            assertThrows(Rejected.class, () -> prepare(List.of(request(COMPOSITE, body))), body);
        var line = assertThrows(Rejected.class, () -> prepare(
            List.of(request(DIRECT_DUAL, "#define BAD unknown\n\nvoid ysm_fragment(out vec4 c,out vec3 e){c=BAD;}"))));
        assertEquals(3, line.line);
        assertEquals(Stage.FRAGMENT, line.stage);
        assertThrows(Rejected.class,
            () -> validateOnly(List.of(request(WBOIT_3ATT, "void ysm_fragment(out vec4 c){c=vec4(1);}"))));
    }

    private static Request screen(Variant role, int visible, boolean depth, boolean mask, String source) {
        var inputs = new Inputs(true, depth, mask, visible, java.util.Collections.nCopies(4, Texture.DATA),
            List.of(new Parameter(Type.VEC3, "tint"), new Parameter(Type.FLOAT, "weight")));
        return new Request("player", "layer", role, inputs, null, snippet("layer.glsl", source));
    }

    @Test
    void visiblePrefixSeparatesValidationAndProgramsEvenForIdenticalSnippets() {
        var temp = "vec4 ysm_temp_pass(vec2 uv){return ysm_sample_scene(uv);}";
        var end = "vec4 ysm_composite(vec2 uv){return ysm_sample_scene(uv);}";
        var requests = List.of(screen(TEMP, 0, true, true, temp), screen(TEMP, 1, true, true, temp),
            screen(COMPOSITE, 0, true, true, end), screen(COMPOSITE, 1, true, true, end),
            screen(COMPOSITE, 2, true, true, end), screen(COMPOSITE, 2, false, true, end),
            screen(COMPOSITE, 2, true, false, end));
        validateOnly(requests);
        var plans = prepare(requests);
        var digests = new java.util.HashSet<String>();
        int[] expectedUnits = {-1, -1, -1, -1, 8, 2, 3};
        for (int i = 0; i < requests.size(); i++) {
            var request = requests.get(i);
            var prepared = plans.get(i);
            assertEquals(List.of(0, 12), prepared.offsets());
            var program = prepared.program(request.maximal());
            assertTrue(digests.add(program.digest));
            assertEquals(expectedUnits[i], program.temp2Unit);
            assertEquals(i == 4 ? 9 : 8, program.requiredTextureUnits);
            assertEquals(program.samplers.size(), program.samplers.stream().map(Sampler::unit).distinct().count());
            var sources = program.assembleVariant();
            assertEquals(program.vertexBytes, sources.vertex().length);
            assertEquals(program.fragmentBytes, sources.fragment().length);
            var text = new String(sources.fragment(), StandardCharsets.UTF_8);
            assertTrue(text.contains("ysm_scene_size"));
            assertEquals(request.inputs().visibleTemps() >= 1, text.contains("ysm_temp_size"));
            assertEquals(request.inputs().visibleTemps() == 2, text.contains("ysm_temp2_size"));
        }
    }

    @Test
    void earlierPermissionCannotBeBorrowedFromAValidatedReference() {
        String readsFirst = """
            #define SAMPLE ysm_sample_temp
            vec4 ysm_temp_pass(vec2 uv){ return SAMPLE(uv); }
            """;
        var good = screen(TEMP, 1, false, false, readsFirst);
        validateOnly(List.of(good));
        for (var bad : List.of(screen(TEMP, 0, false, false, readsFirst),
            screen(TEMP, 1, false, false,
                "vec4 ysm_temp_pass(vec2 u){if(false) return ysm_sample_temp2(u);return vec4(0);}"),
            screen(TEMP, 1, true, true,
                "vec2 unused(){return ysm_temp2_size();}vec4 ysm_temp_pass(vec2 u){return vec4(1);}"),
            screen(COMPOSITE, 1, false, false, "vec4 ysm_composite(vec2 u){return vec4(ysm_temp2_size(),0,0);}"),
            screen(COMPOSITE, 2, false, true, "vec4 ysm_composite(vec2 u){return vec4(ysm_sample_depth(u));}"),
            screen(COMPOSITE, 2, true, true, "vec4 ysm_composite(vec2 u){return vec4(ysm_camera_fade(1,2));}"))) {
            var batch = List.of(good, bad);
            for (Rejected error : List.of(assertThrows(Rejected.class, () -> validateOnly(batch)),
                assertThrows(Rejected.class, () -> prepare(batch)))) {
                assertSame(bad, error.request);
                assertEquals(Stage.FRAGMENT, error.stage);
                assertTrue(error.getMessage()
                    .contains(bad.maximal() == TEMP ? "TEMP" + (bad.inputs().visibleTemps() + 1) : "COMPOSITE"));
            }
        }
    }

    @Test
    void std140LimitIsIndependentOfDeviceAndProgramsHaveColdBindings() {
        for (int n : List.of(64, 65)) {
            var params = IntStream.range(0, n).mapToObj(i -> new Parameter(Type.VEC4, "p" + i)).toList();
            var inputs = new Inputs(false, false, true, 1, List.of(), params);
            var ref = new Request("player", "screen", COMPOSITE, inputs, null,
                snippet("pass.glsl", "vec4 ysm_composite(const in vec2 uv){return ysm_sample_temp(uv) * p0;}"));
            if (n == 65) {
                assertThrows(Rejected.class, () -> validateOnly(List.of(ref)));
                continue;
            }
            var prepared = prepare(List.of(ref)).get(0);
            assertEquals(1024, prepared.parameterBytes());
            var program = prepared.program(COMPOSITE);
            assertTrue(program.samplers.contains(new Sampler("ysm_priv_maskTex", 3, true)));
            assertTrue(
                new String(program.assembleVariant().fragment(), StandardCharsets.UTF_8).contains("ysm_sample_temp"));
        }
        for (var variant : Variant.values())
            if (variant.compareTo(COMPOSITE) > 0) {
                var descriptor = builtin(variant);
                assertTrue(descriptor.preparationBytes() <= BUILTIN_PREPARATION_BYTES);
                var stages = descriptor.assembleVariant();
                assertTrue(new String(stages.fragment(), StandardCharsets.UTF_8).contains("void main("));
            }
        var resolve = builtin(BLOOM_RESOLVE);
        assertTrue(resolve.uniforms.contains(new Uniform("ysm_priv_oitRect", UniformType.IVEC4)));
    }
}
