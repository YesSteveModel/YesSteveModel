package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.expression.inventory.RoamingFieldsClosure;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.StateProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.data.UserFunctionProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.ConfigFormsProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.ExtraAnimationButtonProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DefaultAnimationRuntimeTest {
    private final MolangFrontend frontend = new MolangFrontend();

    @Test
    void publishesOnlyActuallyBorrowedAnimationAndFirstCallableAlias() throws Exception {
        var animation = AnimationProto.newBuilder().setName("animation.test")
            .setBlendWeight(ExpressionValueProto.newBuilder().setProgram(program("v.roaming.animation")).build())
            .build();
        var controller = AnimationControllerProto.newBuilder().setName("controller.test").setDefaultState("default")
            .addStates(StateProto.newBuilder().setName("default").addOnEntry(program("v.roaming.controller")).build())
            .build();
        var definition = ModelDataProto.newBuilder()
            .putAnimationFiles("main", AnimationFileProto.newBuilder().addAnimations(animation).build())
            .putAnimationControllers("main",
                AnimationControllerFileProto.newBuilder().addControllers(controller).build())
            .build();
        var functions = StringDataProto.newBuilder().addUserFunctions(function("test@player_update", "first"))
            .addUserFunctions(function("test@sync", "second"))
            .addUserFunctions(function("@player_update", "event_only")).build();
        var form = ConfigFormsProto.newBuilder().setType("range").setReadProgram(program("v.roaming.form"))
            .setWriteProgram(program("v.roaming.form=t.value")).build();
        var settings = SettingsProto.newBuilder()
            .addExtraAnimationButtons(ExtraAnimationButtonProto.newBuilder().setId("test").addConfigForms(form).build())
            .build();

        var declared = RoamingFieldsClosure.selfMain("player", definition, functions, settings);
        assertEquals(List.of("animation", "controller", "event_only", "first", "form", "second"), declared);
        var runtime = new DefaultAnimationRuntime();
        runtime.publishSources(Map.of("player/main", new DefaultAnimationRuntime.Source(new Hash256(new byte[32]),
            "player", ExpressionSet.MAIN, definition, functions)), declared);
        assertEquals(List.of("animation", "first"), runtime.defaultBorrowedPlayerMain());
        var borrowed = runtime.borrowedSource("player/main");
        assertEquals(List.of(borrowed.namespace() + "test%40player_update"),
            borrowed.functions().userFunctions().stream().map(UserFunctionProto::name).toList());
        assertEquals(declared, runtime.defaultSelfPlayerMain());
    }

    private UserFunctionProto function(String name, String field) throws Exception {
        return UserFunctionProto.newBuilder().setName(name).setBody(program("return v.roaming." + field + ";")).build();
    }

    private ProgramProto program(String source) throws Exception {
        return EncodedProgramMapper.toProto(frontend
            .compile(source, MolangFrontend.SourceMode.EXPRESSION, new MolangFrontend.SourceLocation("test/program"))
            .program());
    }
}
