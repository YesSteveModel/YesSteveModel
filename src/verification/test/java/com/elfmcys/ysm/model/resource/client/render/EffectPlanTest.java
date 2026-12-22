package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.format.schema.model.effects.EffectPlan;
import com.elfmcys.ysm.model.domain.PublicFailure;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.CustomGeometrySpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.CustomScreenSpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectBoneGroupProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectColorSpace;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectDefinitionProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectFilter;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectRoute;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectTextureProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectWrap;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ShaderEntry;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ShaderSnippetProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.TempResolution;
import com.elfmcys.ysm.proto.mixel.common.ImageProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.ModelSettingsProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.ModelStatsProto;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import static org.junit.jupiter.api.Assertions.*;
import static com.elfmcys.ysm.model.resource.client.render.RenderTargetPreparationFixture.*;

@ExtendWith(NativeLibraryExtension.class)
class EffectPlanTest {
    private static final String FRAGMENT = "void ysm_fragment(out vec4 a){a=vec4(1);}";
    private static final RenderTargetProto PLAYER =
        RenderTargetProto.newBuilder().setTargetId("player").setKind(RenderTargetKind.PLAYER).setBlobId(1)
            .setSettings(ModelSettingsProto.newBuilder().setHeightScale(1).setWidthScale(1).build())
            .setStats(ModelStatsProto.newBuilder().setBones(1).build())
            .putEffectTextures("noise",
                ImageProto.newBuilder().setBlobId(2).setFormat("PNG").setWidth(1).setHeight(1).setFrameCount(1).build())
            .build();

    private static ShaderSnippetProto snippet(ShaderEntry entry, String path, String source) {
        return ShaderSnippetProto.newBuilder().setEntry(entry).setPath(path)
            .setSource(ByteBuffer.wrap(source.getBytes(StandardCharsets.UTF_8))).build();
    }

    private static ModelDataProto data(EffectsModelProto.Builder effects) throws Exception {
        return ModelDataProto.newBuilder().putGeoModels("main", encode(geometry(BODY))).setEffects(effects.build())
            .build();
    }

    private static CustomGeometrySpecProto.Builder geometryPass(int index) {
        return CustomGeometrySpecProto.newBuilder().addBones("body").setRoute(EffectRoute.OVERLAY).setFragment(index)
            .setUsesDepth(false).setUsesSceneColor(false);
    }

    private static EffectDefinitionProto effect(String name, CustomGeometrySpecProto.Builder pass) {
        return EffectDefinitionProto.newBuilder().setName(name).setGeometry(pass.build()).build();
    }

    private static void reject(EffectsModelProto.Builder effects, String reason) throws Exception {
        var input = data(effects);
        var failure = assertThrows(IOException.class, () -> EffectPlan.validate(PLAYER, input));
        assertTrue((failure.getMessage() + " " + PublicFailure.summary(failure)).contains(reason), failure::toString);
    }

    @Test
    void repeatedSourceIsCheckedInTheCurrentPass() throws Exception {
        var depth = snippet(ShaderEntry.FRAGMENT, "fx/depth.glsl",
            "// 1\nvoid ysm_fragment(out vec4 a){a=vec4(ysm_sample_depth(vec2(0)));}");
        var model = EffectsModelProto.newBuilder().addShaderSnippets(depth, depth.withPath("fx/second.glsl"))
            .addEffects(effect("first", geometryPass(0).setUsesDepth(true)),
                effect("second", geometryPass(1).setUsesDepth(true)));
        var passes = EffectPlan.prepare(PLAYER, data(model)).entries();
        assertSame(passes.get(0).passes().get(0).prepared(), passes.get(1).passes().get(0).prepared());
        assertEquals("fx/second.glsl", passes.get(1).passes().get(0).fragmentPath());
        reject(model.addEffects(effect("third", geometryPass(1))),
            "player/third DIRECT_OVERLAY FRAGMENT fx/second.glsl:2");

        var slot = EffectTextureProto.newBuilder().setKey("noise").setSlot(0).setWrap(EffectWrap.CLAMP)
            .setFilter(EffectFilter.NEAREST).setColorSpace(EffectColorSpace.DATA).build();
        var vertex = snippet(ShaderEntry.VERTEX, "fx/vertex.glsl",
            "vec3 ysm_vertex_offset(vec3 p,vec3 c,vec3 n,vec2 uv){return ysm_sample_tex0(uv).xyz;}");
        var textures =
            EffectsModelProto.newBuilder().addShaderSnippets(vertex, snippet(ShaderEntry.FRAGMENT, "fx/a", FRAGMENT))
                .addEffects(effect("data", geometryPass(1).setVertex(0).addTextures(slot)));
        EffectPlan.validate(PLAYER, data(textures));
        reject(
            textures.addEffects(
                effect("color", geometryPass(1).setVertex(0).addTextures(slot.withColorSpace(EffectColorSpace.COLOR)))),
            "player/color DIRECT_OVERLAY VERTEX fx/vertex.glsl:1");
    }

    @Test
    void temporaryInputIsOnlyForTheFollowingPlayerComposite() throws Exception {
        var temp = snippet(ShaderEntry.TEMP, "temp", "vec4 ysm_temp_pass(vec2 uv){return vec4(uv,0,1);}");
        var composite =
            snippet(ShaderEntry.COMPOSITE, "composite", "vec4 ysm_composite(vec2 uv){return ysm_sample_temp(uv);}");
        var screen = CustomScreenSpecProto.newBuilder().setTemp(0).setComposite(1).setResolution(TempResolution.HALF)
            .setUsesDepth(false).setUsesPlayerMask(false).build();
        var effects = EffectsModelProto.newBuilder().addShaderSnippets(temp, composite)
            .addEffects(EffectDefinitionProto.newBuilder().setName("screen").setScreen(screen).build());
        var input = data(effects);
        assertEquals(2, EffectPlan.prepare(PLAYER, input).entries().get(0).passes().size());
        assertThrows(IOException.class, () -> EffectPlan.validate(PLAYER.withKind(RenderTargetKind.PROJECTILE), input));
        reject(effects.clearShaderSnippets().addShaderSnippets(
            snippet(ShaderEntry.TEMP, "temp", "vec4 ysm_temp_pass(vec2 uv){return ysm_sample_temp(uv);}"), composite),
            "player/screen TEMP");
    }

    @Test
    void quotasAreInclusiveAndDoNotCountReferences() throws Exception {
        var effects = EffectsModelProto.newBuilder();
        for (int i = 0; i < 32; i++) {
            var source = i == 0 ? FRAGMENT + " ".repeat(65536 - FRAGMENT.length()) : FRAGMENT;
            effects.addShaderSnippets(snippet(ShaderEntry.FRAGMENT, "s" + i, source))
                .addEffects(effect("effect" + i, geometryPass(i)));
        }
        EffectPlan.validate(PLAYER, data(effects.addEffects(effect("again", geometryPass(0)))));
        reject(effects.addShaderSnippets(snippet(ShaderEntry.FRAGMENT, "over", FRAGMENT)), "More than 32");
        var bad = EffectsModelProto.newBuilder().addEffects(effect("first", geometryPass(0)));
        var valid = snippet(ShaderEntry.FRAGMENT, "valid", FRAGMENT);
        reject(bad.addShaderSnippets(valid.withSource(ByteBuffer.allocate(65537))), "64 KiB");
        reject(bad.clearShaderSnippets().addShaderSnippets(valid.withPath("../escape")), "Invalid effects");
        reject(bad.clearShaderSnippets().addShaderSnippets(valid.withSource(ByteBuffer.wrap(new byte[] {-1}))),
            "Invalid effects");
        reject(bad.clearShaderSnippets().addShaderSnippets(valid.withEntry(ShaderEntry.TEMP)), "Wrong shader");
        reject(bad.clearShaderSnippets().addShaderSnippets(valid).clearEffects()
            .addEffects(effect("first", geometryPass(0).clearRoute())), "Invalid geometry route");
    }

    @Test
    void groupsAreSharedEvenWithoutPhysicsOrGeometryPasses() throws Exception {
        var group = EffectBoneGroupProto.newBuilder().setBone("body").setGroupId(1).build();
        var effects = EffectsModelProto.newBuilder().addHideBaseBones("body");
        assertEquals(0, EffectPlan.prepare(PLAYER, data(effects)).bones().get(0).groupId());
        assertEquals(1, EffectPlan.prepare(PLAYER, data(effects.addBoneGroups(group))).bones().get(0).groupId());
        reject(effects.addBoneGroups(group.withGroupId(2)), "conflicting group");
        reject(effects.clearBoneGroups().addBoneGroups(group.withGroupId(0)), "conflicting group");
        reject(effects.clearBoneGroups().addBoneGroups(group.withBone("armOnly")), "Unknown main bone");
    }
}
