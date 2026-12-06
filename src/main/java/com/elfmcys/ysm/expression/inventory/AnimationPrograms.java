package com.elfmcys.ysm.expression.inventory;

import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;

import java.util.List;

/** Source array positions survive runtime keyframe sorting and duplicate or equal program bodies. */
public final class AnimationPrograms {
    private AnimationPrograms() {}

    public enum Channel {
        ROTATION("rotation"), POSITION("position"), SCALE("scale");

        private final String name;

        Channel(String name) {
            this.name = name;
        }
    }

    public static String samplePath(String bonePath, Channel channel, int frame, boolean post, int axis) {
        return bonePath + '/' + channel.name + '/' + frame + (post ? "/post/" : "/pre/") + axis;
    }

    public static String blendPath(String animationPath) {
        return animationPath + "/blend-weight";
    }

    public static String instructionPath(String animationPath, int frame) {
        return animationPath + "/instruction/" + frame;
    }

    @FunctionalInterface
    public interface Visitor<E extends Exception> {
        void program(ProgramProto source, ProgramRole role, String location, String discriminator) throws E;
    }

    public static <E extends Exception> int visit(AnimationProto animation, String filePath, Visitor<E> visitor)
        throws E {
        var base = ProgramSourcePath.animation(filePath, animation.name());
        int literals = 0;
        if (animation.hasBlendWeight()) {
            var blend = animation.blendWeightUnsafe();
            if (blend.hasNum() || !blend.hasProgram())
                literals++;
            else
                visitor.program(blend.program(), ProgramRole.ANIMATION_SAMPLE, blendPath(base), "");
        }
        for (var bone : animation.boneAnimations()) {
            var path = ProgramSourcePath.bone(base, bone.boneName());
            literals += frames(bone.rotation(), path, Channel.ROTATION, visitor);
            literals += frames(bone.position(), path, Channel.POSITION, visitor);
            literals += frames(bone.scale(), path, Channel.SCALE, visitor);
        }
        var frames = animation.instructionKeyframes();
        for (int frame = 0; frame < frames.size(); frame++) {
            var programs = frames.get(frame).programs();
            for (int item = 0; item < programs.size(); item++)
                visitor.program(programs.get(item), ProgramRole.ANIMATION_INSTRUCTION, instructionPath(base, frame),
                    Integer.toString(item));
        }
        return literals;
    }

    private static <E extends Exception> int frames(List<BoneKeyFrameProto> frames, String path, Channel channel,
        Visitor<E> visitor) throws E {
        int literals = 0;
        for (int index = 0; index < frames.size(); index++) {
            var frame = frames.get(index);
            literals += values(frame.pre(), path, channel, index, false, visitor);
            literals += values(frame.post(), path, channel, index, true, visitor);
        }
        return literals;
    }

    private static <E extends Exception> int values(List<ExpressionValueProto> values, String path, Channel channel,
        int frame, boolean post, Visitor<E> visitor) throws E {
        int literals = 0;
        for (int axis = 0; axis < values.size(); axis++) {
            var value = values.get(axis);
            if (value.hasNum() || !value.hasProgram()) {
                literals++;
            } else {
                visitor.program(value.program(), ProgramRole.ANIMATION_SAMPLE,
                    samplePath(path, channel, frame, post, axis), "");
            }
        }
        return literals;
    }
}
