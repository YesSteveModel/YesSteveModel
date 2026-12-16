package com.elfmcys.ysm.natives.legacy;

import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneAnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.StateProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.data.UserFunctionProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.util.ProtoUtil;
import dev.semaweave.program.PortableProgramCodecs;
import dev.semaweave.program.ProgramNode;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegacyFormalModelMapperTest {
    @Test
    void mapsEveryLegacyOriginToAReleaseWithoutChangingExportProvenance() {
        var export = com.elfmcys.ysm.proto.mixel.manifest.info.ExportInfoProto.newBuilder().setTimestamp(123)
            .setExtra("original export").build();
        for (int originVer = 0; originVer <= 32; originVer++) {
            var source = com.elfmcys.ysm.proto.mixel.manifest.ManifestProto.newBuilder()
                .setCommonAssets(com.elfmcys.ysm.proto.mixel.manifest.asset.CommonProto.newBuilder().build())
                .setInfo(com.elfmcys.ysm.proto.mixel.manifest.info.InfoProto.newBuilder()
                    .setProperties(com.elfmcys.ysm.proto.mixel.manifest.info.PropertiesProto.newBuilder()
                        .setOriginVer(Integer.toString(originVer)).build())
                    .setSettings(com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto.newBuilder().build())
                    .setExport(export).build())
                .build();
            var result = new LegacyFormalModelMapper().manifest(source);
            assertEquals(com.elfmcys.ysm.format.schema.model.ModelOriginVersion.toModVersion(originVer),
                result.info().properties().originVer());
            assertFalse(result.info().properties().hasIndividualExtraPlayerUpdate());
            assertFalse(result.info().properties().hasIndividualShadowPlayerUpdate());
            assertEquals(export, result.info().exportUnsafe());
        }
    }

    @Test
    void lowersHistoricSourcesThroughTheFormalFrontend() throws Exception {
        var legacy = StringDataProto.newBuilder()
            .addUserFunctions(
                UserFunctionProto.newBuilder().setName("tick").setBody(sourceProgram("return q.life;")).build())
            .build();

        var result = new LegacyFormalModelMapper().strings(legacy);

        assertEquals("tick", result.userFunctions().get(0).name());
        assertTrue(result.userFunctions().get(0).body().hasBytecode());
        assertFalse(result.userFunctions().get(0).body().hasSource());
        assertTrue(result.userFunctions().get(0).body().bytecode().hasRemaining());
        assertTrue(result.userFunctions().get(0).body().source().isEmpty());
        var mapped = EncodedProgramMapper.fromProto(result.userFunctions().get(0).body());
        var direct = new MolangFrontend().compile("return q.life;", MolangFrontend.SourceMode.USER_FUNCTION,
            new MolangFrontend.SourceLocation("legacy/function/tick")).program();
        assertEquals(direct.formatId(), mapped.formatId());
        assertArrayEquals(direct.payload().toByteArray(), mapped.payload().toByteArray());
    }

    @Test
    void translatedHistoricFunctionsContributeToTheContainerDeclaration() throws Exception {
        var source = stringsWithBody(sourceProgram("return v.roaming.hat;"));
        var strings = new LegacyFormalModelMapper().strings(source);
        var definition = ModelDataProto.newBuilder().build();
        assertEquals(java.util.List.of("hat"),
            com.elfmcys.ysm.expression.inventory.RoamingFieldsClosure.selfMain("player", definition, strings, null));
    }

    @Test
    void currentSchemaCarriesHistoricSourceWithoutASecondMessageFamily() throws Exception {
        var source = StringDataProto.newBuilder()
            .addUserFunctions(UserFunctionProto.newBuilder().setName("tick").setBody(sourceProgram("q.life")).build())
            .build();

        var parsed = StringDataProto.parseFrom(ProtoUtil.serializeToArray(source));

        assertEquals("q.life", parsed.userFunctions().get(0).body().source());
        assertTrue(parsed.userFunctions().get(0).body().hasSource());
        assertFalse(parsed.userFunctions().get(0).body().hasBytecode());
        assertFalse(parsed.userFunctions().get(0).body().bytecode().hasRemaining());
    }

    @Test
    void recoversInvalidFunctionSourceAtTheBadStatement() throws Exception {
        var legacy = StringDataProto.newBuilder()
            .addUserFunctions(UserFunctionProto.newBuilder().setName("bad").setBody(sourceProgram("q.life+")).build())
            .build();

        var mapper = new LegacyFormalModelMapper();
        var result = mapper.strings(legacy);
        var mapped = EncodedProgramMapper.fromProto(result.userFunctions().get(0).body());
        assertInstanceOf(ProgramNode.Unset.class, PortableProgramCodecs.v1().decode(mapped).roots().get(0));
        assertEquals("legacy/function/bad", mapper.diagnostics().get(0).sourceFailure().location().value());
    }

    @Test
    void preservesBlankHistoricProgramsAsFrontendNoOps() {
        var legacy = StringDataProto.newBuilder()
            .addUserFunctions(UserFunctionProto.newBuilder().setName("noop").setBody(sourceProgram("  \n")).build())
            .build();

        var result = new LegacyFormalModelMapper().strings(legacy);

        assertTrue(result.userFunctions().get(0).body().bytecode().hasRemaining());
        assertTrue(result.userFunctions().get(0).body().source().isEmpty());
    }

    @Test
    void rejectsLegacyProgramsWithoutAnActiveSourcePayload() {
        var mapper = new LegacyFormalModelMapper();

        assertThrows(NativeLegacyProtocol.ProtocolException.class,
            () -> mapper.strings(stringsWithBody(ProgramProto.newBuilder().build())));
        assertThrows(NativeLegacyProtocol.ProtocolException.class, () -> mapper
            .strings(stringsWithBody(ProgramProto.newBuilder().setBytecode(java.nio.ByteBuffer.allocate(0)).build())));
    }

    @Test
    void reusesNumericFramesAndCompilesProgramsInMixedFrames() {
        var number = ExpressionValueProto.newBuilder().setNum(0).build();
        var program = ExpressionValueProto.newBuilder().setProgram(sourceProgram("q.life")).build();
        var numeric = BoneKeyFrameProto.newBuilder().addPre(number).addPost(number).build();
        var mixed = BoneKeyFrameProto.newBuilder().addPre(number).addPost(program).build();

        var result = new LegacyFormalModelMapper().model(withRotation(numeric, mixed), "legacy/target/player");
        var frames = result.animationFiles().get("main").animations().get(0).boneAnimations().get(0).rotation();

        assertSame(numeric, frames.get(0));
        assertEquals(number, frames.get(1).pre().get(0));
        assertTrue(frames.get(1).post().get(0).program().hasBytecode());
        assertTrue(mixed.post().get(0).program().hasSource());
    }

    @Test
    void reportsEmptyExpressionsAtTheirOriginalIndexAfterNumericFrames() {
        var number = ExpressionValueProto.newBuilder().setNum(1).build();
        var numeric = BoneKeyFrameProto.newBuilder().addPre(number).build();
        var invalid = BoneKeyFrameProto.newBuilder().addPre(number).addPre(ExpressionValueProto.newBuilder().build())
            .addPost(number).build();

        var failure = assertThrows(NativeLegacyProtocol.ProtocolException.class,
            () -> new LegacyFormalModelMapper().model(withRotation(numeric, invalid), "legacy/target/player"));

        assertEquals("Empty legacy expression at legacy/target/player/animation/main/idle/bone/head/0/rotation/1/pre/1",
            failure.getMessage());
    }

    private static ModelDataProto withRotation(BoneKeyFrameProto first, BoneKeyFrameProto second) {
        var bone = BoneAnimationProto.newBuilder().setBoneName("head").addRotation(first).addRotation(second).build();
        var animation = AnimationProto.newBuilder().setName("idle").addBoneAnimations(bone).build();
        var file = AnimationFileProto.newBuilder().addAnimations(animation).build();
        return ModelDataProto.newBuilder().putAnimationFiles("main", file).build();
    }

    @Test
    void preservesMissingBlendTransition() {
        var state = StateProto.newBuilder().setName("default").build();
        var controller = AnimationControllerProto.newBuilder().setName("controller").setDefaultState("default")
            .addStates(state).build();
        var file = AnimationControllerFileProto.newBuilder().addControllers(controller).build();
        var source = ModelDataProto.newBuilder().putAnimationControllers("main", file).build();

        var result = new LegacyFormalModelMapper().model(source, "legacy/target/player");

        assertFalse(
            result.animationControllers().get("main").controllers().get(0).states().get(0).hasBlendTransition());
    }

    @Test
    void preservesProjectedStateSoundsInWireOrder() throws Exception {
        var state = StateProto.newBuilder().setName("default").addSoundEffects("second").addSoundEffects("first")
            .addSoundEffects("second").build();
        var controller = AnimationControllerProto.newBuilder().setName("controller").setDefaultState("default")
            .addStates(state).build();
        var file = AnimationControllerFileProto.newBuilder().addControllers(controller).build();
        var source = ModelDataProto.newBuilder().putAnimationControllers("main", file).build();

        var parsed = ModelDataProto.parseFrom(ProtoUtil.serializeToArray(source));
        var result = new LegacyFormalModelMapper().model(parsed, "legacy/target/player");
        var sounds = new ArrayList<String>();
        result.animationControllers().get("main").controllers().get(0).states().get(0).soundEffects()
            .forEach(sounds::add);

        assertEquals(List.of("second", "first", "second"), sounds);
    }

    private static ProgramProto sourceProgram(String source) {
        return ProgramProto.newBuilder().setSource(source).build();
    }

    private static StringDataProto stringsWithBody(ProgramProto body) {
        return StringDataProto.newBuilder()
            .addUserFunctions(UserFunctionProto.newBuilder().setName("test").setBody(body).build()).build();
    }
}
