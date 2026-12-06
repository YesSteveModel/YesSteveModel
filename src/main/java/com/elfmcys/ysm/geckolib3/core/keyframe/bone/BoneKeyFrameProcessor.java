package com.elfmcys.ysm.geckolib3.core.keyframe.bone;

import it.unimi.dsi.fastutil.objects.ReferenceArrayList;

import java.util.List;

public final class BoneKeyFrameProcessor {
    private BoneKeyFrameProcessor() {}

    public static List<BoneKeyFrame> process(List<RawBoneKeyFrame> frames) {
        var source = new BoundFrames(frames);
        BoneKeyFrame[] list = new BoneKeyFrame[frames.size()];
        for (int i = 0; i < frames.size(); i++)
            list[i] = segment(source, i);
        return ReferenceArrayList.wrap(list);
    }

    public static BoneKeyFrame segment(Frames frames, int index) {
        if (index == 0)
            return EasingType.buildTransitionKeyFrame(frames);
        // Blockbench uses the curve if either side of the segment declares it.
        var easing = frames.easing(index);
        if (easing != EasingType.CATMULLROM)
            easing = frames.easing(index - 1);
        return easing.buildKeyFrame(frames, index);
    }

    /** The topology identifies the exact source sides required by an interpolation segment. */
    public interface Frames {
        int size();

        float tick(int index);

        EasingType easing(int index);

        Vector3v pre(int index);

        Vector3v post(int index);
    }

    private record BoundFrames(List<RawBoneKeyFrame> frames) implements Frames {
        @Override
        public int size() {
            return frames.size();
        }

        @Override
        public float tick(int index) {
            return frames.get(index).startTick();
        }

        @Override
        public EasingType easing(int index) {
            return frames.get(index).easingType();
        }

        @Override
        public Vector3v pre(int index) {
            return frames.get(index).preValue();
        }

        @Override
        public Vector3v post(int index) {
            return frames.get(index).postValue();
        }
    }
}
