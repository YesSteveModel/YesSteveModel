package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.client.entity.PlayerAnimationHostFixture;
import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.data.UserFunctionProto;
import com.elfmcys.ysm.testutil.DerivedStorageTestScope;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import net.minecraft.client.player.AbstractClientPlayer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith({NativeLibraryExtension.class, DerivedStorageTestScope.class})
@EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
class AnimationTimelineIntegrationTest {
    @TempDir
    Path root;

    @Test
    void multiplePassesShareOneCompletedSampleAndRetirementDrainsTheBorrow() throws Exception {
        RenderTargetPreparationFixture.initializeHost();
        var purpose = ModelResourcePurpose.FULL;
        try (var fixture = new RenderTargetPreparationFixture(root); var lease = fixture.acquire("main", purpose)) {
            fixture.ready(lease);
            var request = new ResourceRequest(fixture.content.modelId(), "player", "main", fixture.loader.bakeProfile(),
                fixture.loader.expressionBinding(true, AbstractClientPlayer.class), purpose);
            PlayerAnimationHostFixture.verifyRenderPasses(request, lease, fixture.content);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void tickZeroAndThrottledPassesPreserveMainAdmission(boolean mutableFirst) throws Exception {
        RenderTargetPreparationFixture.initializeHost();
        var purpose = ModelResourcePurpose.FULL;
        try (var fixture = new RenderTargetPreparationFixture(root); var lease = fixture.acquire("main", purpose)) {
            fixture.ready(lease);
            var request = new ResourceRequest(fixture.content.modelId(), "player", "main", fixture.loader.bakeProfile(),
                fixture.loader.expressionBinding(true, AbstractClientPlayer.class), purpose);
            PlayerAnimationHostFixture.verifyAdmission(request, lease, fixture.content, mutableFirst);
        }
    }

    @Test
    void ordinaryPassesUpdateScriptsAndFullInstallRestartsModelAge() throws Exception {
        RenderTargetPreparationFixture.initializeHost();
        var strings = StringDataProto.newBuilder().addUserFunctions(function("@player_init", "r.init=r.init+1;"))
            .addUserFunctions(
                function("@player_update", "r.updates=r.updates*10+(args[0]?1:2);r.age=q.life_time;fn.play_tick();"))
            .addUserFunctions(function("play_tick", "ysm.play_sound(0,'tick');")).build();
        try (var fixture = new RenderTargetPreparationFixture(root)) {
            var geometry = RenderTargetPreparationFixture
                .encode(RenderTargetPreparationFixture.geometry(RenderTargetPreparationFixture.BODY));
            var source = fixture.write("timeline",
                ModelDataProto.newBuilder().putGeoModels("main", geometry).putGeoModels("arm", geometry).build(),
                List.of("age", "init", "updates"), strings);
            var purpose = ModelResourcePurpose.FULL;
            var profile = fixture.loader.bakeProfile();
            var binding = fixture.loader.expressionBinding(true, AbstractClientPlayer.class);
            var main = new ResourceRequest(source.modelId(), "player", "main", profile, binding, purpose);
            var blue = new ResourceRequest(source.modelId(), "player", "blue", profile, binding, purpose);
            try (var first = fixture.acquire(source, "main", purpose, profile);
                var compatible = fixture.acquire(source, "blue", purpose, profile);
                var replacement = fixture.acquire(source, "main", purpose, profile)) {
                assertTrue(fixture.ready(first).isStateCompatible(fixture.ready(compatible)));
                fixture.ready(replacement);
                PlayerAnimationHostFixture.verifyOrdinaryTimeline(main, first, blue, compatible, replacement, source);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = ModelResourcePurpose.class, names = {"FULL", "GUI"})
    void playerUpdateReadsPitchAndSprintFromTheHostRound(ModelResourcePurpose purpose) throws Exception {
        RenderTargetPreparationFixture.initializeHost();
        var strings = StringDataProto.newBuilder()
            .addUserFunctions(function("@player_update", "r.pitch=ysm.head_pitch; r.running=ctrl.run?1:0;")).build();
        try (var fixture = new RenderTargetPreparationFixture(root)) {
            var geometry = RenderTargetPreparationFixture
                .encode(RenderTargetPreparationFixture.geometry(RenderTargetPreparationFixture.BODY));
            var source = fixture.write("subject-sample",
                ModelDataProto.newBuilder().putGeoModels("main", geometry).putGeoModels("arm", geometry).build(),
                List.of("pitch", "running"), strings);
            var profile = fixture.loader.bakeProfile();
            var binding = purpose.isGui() ? fixture.loader.linkInterpreterBinding(true, AbstractClientPlayer.class)
                : fixture.loader.expressionBinding(true, AbstractClientPlayer.class);
            var request = new ResourceRequest(source.modelId(), "player", "main", profile, binding, purpose);
            try (var lease = fixture.acquire(source, "main", purpose, profile)) {
                fixture.ready(lease);
                PlayerAnimationHostFixture.verifySubjectSample(request, lease, source);
            }
        }
    }

    private static UserFunctionProto function(String name, String source) throws Exception {
        var program = new MolangFrontend().compile(source, MolangFrontend.SourceMode.EXPRESSION,
            new MolangFrontend.SourceLocation("timeline/" + name)).program();
        return UserFunctionProto.newBuilder().setName(name).setBody(EncodedProgramMapper.toProto(program)).build();
    }
}
