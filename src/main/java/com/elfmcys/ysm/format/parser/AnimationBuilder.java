package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.inventory.ProgramSourcePath;
import com.elfmcys.ysm.format.parser.pojo.animation.Animation;
import com.elfmcys.ysm.format.parser.pojo.animation.AnimationFile;
import com.elfmcys.ysm.format.parser.pojo.animation.BoneAnimation;
import com.elfmcys.ysm.format.parser.pojo.animation.keyframe.BoneKeyFrame;
import com.elfmcys.ysm.format.parser.pojo.animation.keyframe.BoneKeyFrameList;
import com.elfmcys.ysm.format.parser.pojo.animation.value.UnionValue;
import com.elfmcys.ysm.geckolib3.core.builder.LoopType;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.EasingType;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneAnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EventKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.InstructionKeyFrameProto;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Objects;
import java.util.function.Consumer;

public class AnimationBuilder {
    private final MolangFrontend frontend;
    private final boolean historicalInstructions;
    private final Consumer<MolangFrontend.SourceFailure> diagnostics;

    private AnimationBuilder(MolangFrontend frontend, boolean historicalInstructions,
        Consumer<MolangFrontend.SourceFailure> diagnostics) {
        this.frontend = frontend;
        this.historicalInstructions = historicalInstructions;
        this.diagnostics = diagnostics;
    }

    public static AnimationFileProto build(AnimationFile pojo) {
        return build(pojo, new MolangFrontend(), "animation", false, warning -> {
        });
    }

    static AnimationFileProto build(AnimationFile pojo, MolangFrontend frontend, String sourceName,
        boolean historicalInstructions, Consumer<MolangFrontend.SourceFailure> diagnostics) {
        var builder = new AnimationBuilder(frontend, historicalInstructions, diagnostics);
        var result = AnimationFileProto.newBuilder();
        var animations = new ArrayList<>(pojo.animations);
        animations.sort(Comparator.comparing(value -> Objects.requireNonNullElse(value.animationName, "")));
        var filePath = sourceName + "#animation";
        for (var animation : animations) {
            var name = Objects.requireNonNullElse(animation.animationName, "");
            result.addAnimations(builder.toProto(animation, ProgramSourcePath.animation(filePath, name)));
        }
        return result.build();
    }

    private AnimationProto toProto(Animation src, String location) {
        var dst = AnimationProto.newBuilder().setName(Objects.requireNonNullElse(src.animationName, ""))
            .setLength(src.animationLength).setLoop(toProto(src.loop));
        if (src.blendWeight != null) {
            dst.setBlendWeight(toProto(src.blendWeight, location + "/blend-weight"));
        }
        var bones = new ArrayList<>(src.boneAnimations);
        bones.sort(Comparator.comparing(value -> Objects.requireNonNullElse(value.boneName, "")));
        for (var boneAnimation : bones) {
            var name = Objects.requireNonNullElse(boneAnimation.boneName, "");
            dst.addBoneAnimations(toProto(boneAnimation, ProgramSourcePath.bone(location, name)));
        }
        for (var frameIndex = 0; frameIndex < src.customInstructionKeyframes.size(); frameIndex++) {
            var instruction = src.customInstructionKeyframes.get(frameIndex);
            if (instruction.eventData.isEmpty()) {
                continue;
            }
            dst.addInstructionKeyframes(InstructionKeyFrameProto.newBuilder().setStartTick(instruction.startTick)
                .addAllPrograms(FrontendPrograms.compileInstructions(frontend, instruction.eventData,
                    historicalInstructions, location + "/timeline/" + frameIndex, diagnostics))
                .build());
        }
        for (var sound : src.soundKeyFrames) {
            dst.addSoundKeyframes(EventKeyFrameProto.newBuilder()
                .setData(Objects.requireNonNullElse(sound.eventData, "")).setStartTick(sound.startTick).build());
        }
        return dst.build();
    }

    private BoneAnimationProto toProto(BoneAnimation src, String location) {
        var dst = BoneAnimationProto.newBuilder().setBoneName(Objects.requireNonNullElse(src.boneName, ""));
        addKeyFrames(dst::addRotation, src.rotationKeyFrames, location + "/rotation");
        addKeyFrames(dst::addPosition, src.positionKeyFrames, location + "/position");
        addKeyFrames(dst::addScale, src.scaleKeyFrames, location + "/scale");
        return dst.build();
    }

    private void addKeyFrames(Consumer<BoneKeyFrameProto> adder, BoneKeyFrameList list, String location) {
        Objects.requireNonNull(list, location);
        for (var index = 0; index < list.keyFrames.size(); index++) {
            adder.accept(toProto(list.keyFrames.get(index), location + '/' + index));
        }
    }

    private BoneKeyFrameProto toProto(BoneKeyFrame src, String location) {
        var dst = BoneKeyFrameProto.newBuilder().setStartTick(src.startTick)
            .setEasingType(src.easingType == EasingType.CATMULLROM
                ? com.elfmcys.ysm.proto.mixel.asset.model.data.EasingType.CATMULLROM
                : com.elfmcys.ysm.proto.mixel.asset.model.data.EasingType.LINEAR);
        if (src.preValue != null) {
            for (var index = 0; index < src.preValue.components.size(); index++) {
                dst.addPre(toProto(src.preValue.components.get(index), location + "/pre/" + index));
            }
        }
        if (src.postValue != null) {
            for (var index = 0; index < src.postValue.components.size(); index++) {
                dst.addPost(toProto(src.postValue.components.get(index), location + "/post/" + index));
            }
        }
        return dst.build();
    }

    private ExpressionValueProto toProto(UnionValue src, String location) {
        var dst = ExpressionValueProto.newBuilder();
        if (src.type == UnionValue.ValueType.FLOAT) {
            dst.setNum(src.floatValue);
        } else if (src.type == UnionValue.ValueType.STRING) {
            dst.setProgram(FrontendPrograms.compile(frontend, src.stringValue, MolangFrontend.SourceMode.EXPRESSION,
                location, diagnostics));
        }
        return dst.build();
    }

    private static com.elfmcys.ysm.proto.mixel.asset.model.data.LoopType toProto(LoopType loop) {
        if (loop == LoopType.LOOP) {
            return com.elfmcys.ysm.proto.mixel.asset.model.data.LoopType.LOOP;
        }
        if (loop == LoopType.HOLD_ON_LAST_FRAME) {
            return com.elfmcys.ysm.proto.mixel.asset.model.data.LoopType.HOLD_ON_LAST_FRAME;
        }
        return com.elfmcys.ysm.proto.mixel.asset.model.data.LoopType.PLAY_ONCE;
    }
}
