package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.expression.aot.FloatExpression;
import com.elfmcys.ysm.expression.aot.VoidProgram;
import com.elfmcys.ysm.expression.inventory.AnimationPrograms;
import com.elfmcys.ysm.expression.inventory.AnimationPrograms.Channel;
import com.elfmcys.ysm.expression.inventory.ProgramRole;
import com.elfmcys.ysm.expression.inventory.ProgramSourcePath;
import com.elfmcys.ysm.geckolib3.core.builder.Animation;
import com.elfmcys.ysm.geckolib3.core.builder.LoopType;
import com.elfmcys.ysm.geckolib3.core.keyframe.BoneAnimation;
import com.elfmcys.ysm.geckolib3.core.keyframe.IndexedBoneKeyFrames;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.BoneKeyFrame;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.BoneKeyFrameProcessor;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.EasingType;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.RawBoneKeyFrame;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.Vector3v;
import com.elfmcys.ysm.geckolib3.core.keyframe.event.EventKeyFrame;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import it.unimi.dsi.fastutil.ints.IntArrays;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;

import java.util.Comparator;
import java.util.List;

/** Projects a self-contained animation without changing its source program addresses. */
final class BakedAnimationMapper {
    private static final float RADIANS_PER_DEGREE = (float)Math.PI / 180.0f;

    private BakedAnimationMapper() {}

    static Animation animation(AnimationProto source, String base, AnimationProtoMapper.ProgramBinder binder,
        boolean indexed) {
        var bones = new ReferenceArrayList<BoneAnimation>(source.boneAnimations().size());
        for (var bone : source.boneAnimations()) {
            var name = bone.boneName();
            var path = ProgramSourcePath.bone(base, name);
            bones.add(indexed
                ? new BoneAnimation.Indexed(name, index(bone.rotation(), path, Channel.ROTATION, binder),
                    index(bone.position(), path, Channel.POSITION, binder),
                    index(bone.scale(), path, Channel.SCALE, binder))
                : new BoneAnimation.Bound(name, bind(bone.rotation(), path, Channel.ROTATION, binder),
                    bind(bone.position(), path, Channel.POSITION, binder),
                    bind(bone.scale(), path, Channel.SCALE, binder)));
        }

        var instructions = new ReferenceArrayList<EventKeyFrame<VoidProgram[]>>(source.instructionKeyframes().size());
        for (int index = 0; index < source.instructionKeyframes().size(); index++) {
            var frame = source.instructionKeyframes().get(index);
            if (frame.programs().isEmpty())
                continue;
            var path = AnimationPrograms.instructionPath(base, index);
            var programs = new VoidProgram[frame.programs().size()];
            for (int item = 0; item < programs.length; item++)
                programs[item] = binder.bindVoid(path, ProgramRole.ANIMATION_INSTRUCTION, Integer.toString(item),
                    frame.programs().get(item));
            instructions.add(new EventKeyFrame<>(frame.startTick(), programs));
        }
        instructions.sort(Comparator.comparingDouble(EventKeyFrame::getStartTick));

        var sounds = new ReferenceArrayList<EventKeyFrame<String>>(source.soundKeyframes().size());
        for (var frame : source.soundKeyframes())
            sounds.add(new EventKeyFrame<>(frame.startTick(), frame.data()));

        FloatExpression blend = null;
        if (source.hasBlendWeight()) {
            var value = source.blendWeightUnsafe();
            blend = value.hasProgram()
                ? binder.bindFloat(AnimationPrograms.blendPath(base), ProgramRole.ANIMATION_SAMPLE, "", value.program())
                : literal(value);
        }
        return new Animation(source.name(), source.length(),
            loop(source.loop().orElse(com.elfmcys.ysm.proto.mixel.asset.model.data.LoopType.UNSPECIFIED)), blend, bones,
            sounds, instructions);
    }

    private static List<BoneKeyFrame> bind(List<BoneKeyFrameProto> source, String path, Channel channel,
        AnimationProtoMapper.ProgramBinder binder) {
        if (source.isEmpty())
            return List.of();
        var raw = new ReferenceArrayList<RawBoneKeyFrame>(source.size());
        for (int index = 0; index < source.size(); index++) {
            var frame = source.get(index);
            var pre = point(frame.pre(), path, channel, index, false, binder);
            var post = frame.post().isEmpty() ? pre : point(frame.post(), path, channel, index, true, binder);
            raw.add(new RawBoneKeyFrame(frame.startTick(), easing(frame), pre, post));
        }
        raw.sort(Comparator.comparingDouble(RawBoneKeyFrame::startTick));
        return BoneKeyFrameProcessor.process(raw);
    }

    private static IndexedBoneKeyFrames index(List<BoneKeyFrameProto> source, String path, Channel channel,
        AnimationProtoMapper.ProgramBinder binder) {
        if (source.isEmpty())
            return null;

        var ticks = new float[source.size()];
        boolean ordered = true;
        for (int index = 0; index < ticks.length; index++) {
            ticks[index] = source.get(index).startTick();
            if (index > 0 && Float.compare(ticks[index - 1], ticks[index]) > 0)
                ordered = false;
        }
        int[] ordinals = null;
        if (!ordered) {
            ordinals = new int[ticks.length];
            for (int index = 0; index < ordinals.length; index++)
                ordinals[index] = index;
            IntArrays.stableSort(ordinals, (left, right) -> Float.compare(ticks[left], ticks[right]));
        }

        var rightBounds = ordered ? ticks : new float[ticks.length];
        int firstUnordered = ticks.length;
        float previousTick = 0;
        for (int index = 0; index < rightBounds.length; index++) {
            var tick = ticks[ordered ? index : ordinals[index]];
            // BoneKeyFrame reconstructs the right bound from its stored start and duration.
            var right = index == 0 ? 0f + tick : previousTick + (tick - previousTick);
            if (index > 0 && rightBounds[index - 1] > right && firstUnordered == ticks.length)
                firstUnordered = index;
            rightBounds[index] = right;
            previousTick = tick;
        }

        var frames = new IndexedFrames(source, ordinals, path, channel, binder);
        return new IndexedBoneKeyFrames(rightBounds, firstUnordered,
            index -> BoneKeyFrameProcessor.segment(frames, index));
    }

    private static Vector3v point(List<ExpressionValueProto> values, String path, Channel channel, int frame,
        boolean post, AnimationProtoMapper.ProgramBinder binder) {
        var x = values.isEmpty() ? new FloatExpression.Literal(0F)
            : value(values.get(0), path, channel, frame, post, 0, binder);
        var y = values.size() >= 3 ? value(values.get(1), path, channel, frame, post, 1, binder) : x;
        var z = values.size() >= 3 ? value(values.get(2), path, channel, frame, post, 2, binder) : x;
        if (channel == Channel.ROTATION)
            return new Vector3v(FloatExpression.scaled(x, -RADIANS_PER_DEGREE),
                FloatExpression.scaled(y, -RADIANS_PER_DEGREE), FloatExpression.scaled(z, RADIANS_PER_DEGREE));
        return new Vector3v(x, y, z);
    }

    private static FloatExpression value(ExpressionValueProto value, String path, Channel channel, int frame,
        boolean post, int axis, AnimationProtoMapper.ProgramBinder binder) {
        return value.hasProgram() ? binder.bindFloat(AnimationPrograms.samplePath(path, channel, frame, post, axis),
            ProgramRole.ANIMATION_SAMPLE, "", value.program()) : literal(value);
    }

    private static FloatExpression.Literal literal(ExpressionValueProto value) {
        return new FloatExpression.Literal(value.hasNum() ? value.num() : 0F);
    }

    private static EasingType easing(BoneKeyFrameProto frame) {
        return frame.easingType() == com.elfmcys.ysm.proto.mixel.asset.model.data.EasingType.CATMULLROM
            ? EasingType.CATMULLROM : EasingType.LINEAR;
    }

    private static LoopType loop(com.elfmcys.ysm.proto.mixel.asset.model.data.LoopType loop) {
        return switch (loop) {
            case LOOP -> LoopType.LOOP;
            case HOLD_ON_LAST_FRAME -> LoopType.HOLD_ON_LAST_FRAME;
            default -> LoopType.PLAY_ONCE;
        };
    }

    private record IndexedFrames(List<BoneKeyFrameProto> source, int[] ordinals, String path, Channel channel,
        AnimationProtoMapper.ProgramBinder binder) implements BoneKeyFrameProcessor.Frames {
        private int ordinal(int index) {
            return ordinals == null ? index : ordinals[index];
        }

        @Override
        public int size() {
            return source.size();
        }

        @Override
        public float tick(int index) {
            return source.get(ordinal(index)).startTick();
        }

        @Override
        public EasingType easing(int index) {
            return BakedAnimationMapper.easing(source.get(ordinal(index)));
        }

        @Override
        public Vector3v pre(int index) {
            int frame = ordinal(index);
            return point(source.get(frame).pre(), path, channel, frame, false, binder);
        }

        @Override
        public Vector3v post(int index) {
            int frame = ordinal(index);
            var value = source.get(frame);
            return value.post().isEmpty() ? point(value.pre(), path, channel, frame, false, binder)
                : point(value.post(), path, channel, frame, true, binder);
        }
    }
}
