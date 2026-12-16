package com.elfmcys.ysm.natives.legacy;

import com.elfmcys.ysm.format.schema.model.ModelOriginVersion;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.inventory.ProgramSourcePath;
import com.elfmcys.ysm.format.parser.FrontendPrograms;
import com.elfmcys.ysm.format.parser.RawModelDiagnostic;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationReferenceProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneAnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.StateProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.TransitionProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.proto.mixel.manifest.ManifestProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.ConfigFormsProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** Compiles source-bearing Programs returned by the legacy importer before publication. */
final class LegacyFormalModelMapper {
    private final MolangFrontend frontend;
    private final List<RawModelDiagnostic> diagnostics = new ArrayList<>();
    private boolean historicalInstructions;

    LegacyFormalModelMapper() {
        this(new MolangFrontend());
    }

    LegacyFormalModelMapper(MolangFrontend frontend) {
        this.frontend = frontend;
    }

    ManifestProto manifest(ManifestProto source) {
        var info = source.info();
        var properties = info.properties();
        final String originVer;
        try {
            originVer = ModelOriginVersion.toModVersion(Integer.parseInt(properties.originVer()));
        } catch (IllegalArgumentException failure) {
            throw new NativeLegacyProtocol.ProtocolException("Invalid origin level in legacy projection", failure);
        }
        historicalInstructions = ModelOriginVersion.hasMajorVersionBelow3(originVer);
        return source.toBuilder().setInfo(info.toBuilder().setSettings(settings(info.settings()))
            .setProperties(properties.toBuilder().setOriginVer(originVer).build()).build()).build();
    }

    List<RawModelDiagnostic> diagnostics() {
        return List.copyOf(diagnostics);
    }

    StringDataProto strings(StringDataProto source) {
        var result = source.toBuilder().clearUserFunctions();
        for (var function : source.userFunctions()) {
            result.addUserFunctions(
                function.toBuilder().setBody(compile(function.body(), MolangFrontend.SourceMode.USER_FUNCTION,
                    "legacy/" + ProgramSourcePath.function(function.name()))).build());
        }
        return result.build();
    }

    ModelDataProto model(ModelDataProto source, String location) {
        var result = source.toBuilder().clearAnimationFiles().clearAnimationControllers();
        for (var value : source.animationFiles().object2ObjectEntrySet()) {
            result.putAnimationFiles(value.getKey(),
                animationFile(value.getValue(), location + '/' + ProgramSourcePath.animationFile("", value.getKey())));
        }
        for (var value : source.animationControllers().object2ObjectEntrySet()) {
            result.putAnimationControllers(value.getKey(),
                controllerFile(value.getValue(), location + '/' + ProgramSourcePath.controllerFile(value.getKey())));
        }
        return result.build();
    }

    private SettingsProto settings(SettingsProto source) {
        var result = source.toBuilder().clearExtraAnimationButtons();
        var buttonIndex = 0;
        for (var button : source.extraAnimationButtons()) {
            var target = button.toBuilder().clearConfigForms();
            var formIndex = 0;
            for (var form : button.configForms()) {
                target.addConfigForms(config(form, "legacy/settings/button/" + buttonIndex + '/'
                    + ProgramSourcePath.configForm(button.id(), formIndex++)));
            }
            result.addExtraAnimationButtons(target.build());
            buttonIndex++;
        }
        return result.build();
    }

    private ConfigFormsProto config(ConfigFormsProto source, String location) {
        var result = source.toBuilder()
            .setReadProgram(compile(source.readProgram(), MolangFrontend.SourceMode.EXPRESSION, location + "/read"))
            .setWriteProgram(
                compile(source.writeProgram(), MolangFrontend.SourceMode.CONFIG_WRITE, location + "/write"))
            .clearLabels();
        var index = 0;
        for (var label : source.labels()) {
            result.addLabels(
                label.toBuilder().setActionProgram(compile(label.actionProgram(), MolangFrontend.SourceMode.INSTRUCTION,
                    ProgramSourcePath.configLabel(location, label.name(), index++))).build());
        }
        return result.build();
    }

    private AnimationFileProto animationFile(AnimationFileProto source, String location) {
        var result = source.toBuilder().clearAnimations();
        for (var animation : source.animations()) {
            result.addAnimations(animation(animation, ProgramSourcePath.animation(location, animation.name())));
        }
        return result.build();
    }

    private AnimationProto animation(AnimationProto source, String location) {
        var result = source.toBuilder().clearBoneAnimations().clearInstructionKeyframes();
        if (source.hasBlendWeight()) {
            result.setBlendWeight(expression(source.blendWeightUnsafe(), location + "/blend-weight"));
        }
        var boneIndex = 0;
        for (var bone : source.boneAnimations()) {
            result.addBoneAnimations(bone(bone, ProgramSourcePath.bone(location, bone.boneName()) + '/' + boneIndex++));
        }
        var frameIndex = 0;
        for (var frame : source.instructionKeyframes()) {
            result.addInstructionKeyframes(frame.toBuilder().clearPrograms()
                .addAllPrograms(instructions(frame.programs(), location + "/timeline/" + frameIndex++)).build());
        }
        return result.build();
    }

    private BoneAnimationProto bone(BoneAnimationProto source, String location) {
        var result = source.toBuilder().clearRotation().clearPosition().clearScale();
        frames(source.rotation(), result::addRotation, location + "/rotation");
        frames(source.position(), result::addPosition, location + "/position");
        frames(source.scale(), result::addScale, location + "/scale");
        return result.build();
    }

    private static boolean allNumeric(List<ExpressionValueProto> values) {
        for (int i = 0; i < values.size(); i++) {
            if (!values.get(i).hasNum()) {
                return false;
            }
        }
        return true;
    }

    private void frames(List<BoneKeyFrameProto> source, Consumer<BoneKeyFrameProto> target, String location) {
        for (int frameIndex = 0; frameIndex < source.size(); frameIndex++) {
            var frame = source.get(frameIndex);
            // Numeric frames are already immutable and need neither compilation nor diagnostic paths.
            if (allNumeric(frame.pre()) && allNumeric(frame.post())) {
                target.accept(frame);
                continue;
            }
            var result = frame.toBuilder().clearPre().clearPost();
            var valueIndex = 0;
            for (var value : frame.pre()) {
                result.addPre(expression(value, location + '/' + frameIndex + "/pre/" + valueIndex++));
            }
            valueIndex = 0;
            for (var value : frame.post()) {
                result.addPost(expression(value, location + '/' + frameIndex + "/post/" + valueIndex++));
            }
            target.accept(result.build());
        }
    }

    private ExpressionValueProto expression(ExpressionValueProto source, String location) {
        if (source.hasNum()) {
            return source;
        }
        if (source.hasProgram()) {
            return source.toBuilder()
                .setProgram(compile(source.program(), MolangFrontend.SourceMode.EXPRESSION, location)).build();
        }
        throw new NativeLegacyProtocol.ProtocolException("Empty legacy expression at " + location);
    }

    private AnimationControllerFileProto controllerFile(AnimationControllerFileProto source, String location) {
        var result = source.toBuilder().clearControllers();
        for (var controller : source.controllers()) {
            result.addControllers(controller(controller, ProgramSourcePath.controller(location, controller.name())));
        }
        return result.build();
    }

    private AnimationControllerProto controller(AnimationControllerProto source, String location) {
        var result = source.toBuilder().clearStates();
        for (var state : source.states()) {
            result.addStates(state(state, ProgramSourcePath.state(location, state.name())));
        }
        return result.build();
    }

    private StateProto state(StateProto source, String location) {
        var result = source.toBuilder().clearAnimations().clearTransitions().clearOnEntry().clearOnExit();
        var index = 0;
        for (var animation : source.animations()) {
            result.addAnimations(animation(animation, location + "/animation/" + index++));
        }
        index = 0;
        for (var transition : source.transitions()) {
            result.addTransitions(transition(transition, location + "/transition/" + index++));
        }
        result.addAllOnEntry(instructions(source.onEntry(), location + "/on_entry"));
        result.addAllOnExit(instructions(source.onExit(), location + "/on_exit"));
        return result.build();
    }

    private AnimationReferenceProto animation(AnimationReferenceProto source, String location) {
        return source.toBuilder()
            .setCondition(compile(source.condition(), MolangFrontend.SourceMode.EXPRESSION, location)).build();
    }

    private TransitionProto transition(TransitionProto source, String location) {
        return source.toBuilder()
            .setCondition(compile(source.condition(), MolangFrontend.SourceMode.EXPRESSION, location)).build();
    }

    private ProgramProto compile(ProgramProto source, MolangFrontend.SourceMode mode, String location) {
        return FrontendPrograms.compile(frontend, sourceText(source, location), mode, location,
            this::reportMolangSyntax);
    }

    private List<ProgramProto> instructions(List<ProgramProto> sources, String location) {
        var segments = new ArrayList<String>(sources.size());
        for (var source : sources) {
            segments.add(sourceText(source, location));
        }
        return FrontendPrograms.compileInstructions(frontend, segments, historicalInstructions, location,
            this::reportMolangSyntax);
    }

    private static String sourceText(ProgramProto source, String location) {
        if (source.format() != 0 || !source.hasSource()) {
            throw new NativeLegacyProtocol.ProtocolException("Legacy Program does not contain source at " + location);
        }
        return source.source();
    }

    private void reportMolangSyntax(MolangFrontend.SourceFailure failure) {
        diagnostics.add(RawModelDiagnostic.molangSyntax(failure));
    }
}
