/*
 * Copyright (c) 2020. Author: Bernie G. (Gecko)
 */

package com.elfmcys.ysm.geckolib3.core.keyframe;

import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.BoneKeyFrame;
import com.elfmcys.ysm.geckolib3.util.OrderedSegmentSearcher;
import com.elfmcys.ysm.geckolib3.util.SegmentCursor;
import com.elfmcys.ysm.util.StringPool;
import org.jetbrains.annotations.Nullable;

import java.util.List;

public abstract sealed class BoneAnimation {
    public final String boneName;
    public final int bonePooledName;

    private BoneAnimation(String boneName) {
        this.boneName = boneName;
        this.bonePooledName = StringPool.computeIfAbsent(boneName);
    }

    public abstract @Nullable SegmentCursor<BoneKeyFrame> rotationCursor(EntityExpressionRuntime.Evaluation evaluation);

    public abstract @Nullable SegmentCursor<BoneKeyFrame> positionCursor(EntityExpressionRuntime.Evaluation evaluation);

    public abstract @Nullable SegmentCursor<BoneKeyFrame> scaleCursor(EntityExpressionRuntime.Evaluation evaluation);

    public static final class Bound extends BoneAnimation {
        public final List<BoneKeyFrame> rotationKeyFrames;
        public final List<BoneKeyFrame> positionKeyFrames;
        public final List<BoneKeyFrame> scaleKeyFrames;

        public Bound(String boneName, List<BoneKeyFrame> rotationKeyFrames, List<BoneKeyFrame> positionKeyFrames,
            List<BoneKeyFrame> scaleKeyFrames) {
            super(boneName);
            this.rotationKeyFrames = rotationKeyFrames;
            this.positionKeyFrames = positionKeyFrames;
            this.scaleKeyFrames = scaleKeyFrames;
        }

        @Override
        public SegmentCursor<BoneKeyFrame> rotationCursor(EntityExpressionRuntime.Evaluation evaluation) {
            return cursor(rotationKeyFrames);
        }

        @Override
        public SegmentCursor<BoneKeyFrame> positionCursor(EntityExpressionRuntime.Evaluation evaluation) {
            return cursor(positionKeyFrames);
        }

        @Override
        public SegmentCursor<BoneKeyFrame> scaleCursor(EntityExpressionRuntime.Evaluation evaluation) {
            return cursor(scaleKeyFrames);
        }

        private static SegmentCursor<BoneKeyFrame> cursor(List<BoneKeyFrame> frames) {
            return frames.isEmpty() ? null : new OrderedSegmentSearcher<>(frames, 0, BoneKeyFrame::getEndTick);
        }
    }

    public static final class Indexed extends BoneAnimation {
        private final IndexedBoneKeyFrames rotation;
        private final IndexedBoneKeyFrames position;
        private final IndexedBoneKeyFrames scale;

        public Indexed(String boneName, IndexedBoneKeyFrames rotation, IndexedBoneKeyFrames position,
            IndexedBoneKeyFrames scale) {
            super(boneName);
            this.rotation = rotation;
            this.position = position;
            this.scale = scale;
        }

        @Override
        public SegmentCursor<BoneKeyFrame> rotationCursor(EntityExpressionRuntime.Evaluation evaluation) {
            return cursor(rotation, evaluation);
        }

        @Override
        public SegmentCursor<BoneKeyFrame> positionCursor(EntityExpressionRuntime.Evaluation evaluation) {
            return cursor(position, evaluation);
        }

        @Override
        public SegmentCursor<BoneKeyFrame> scaleCursor(EntityExpressionRuntime.Evaluation evaluation) {
            return cursor(scale, evaluation);
        }

        private static SegmentCursor<BoneKeyFrame> cursor(IndexedBoneKeyFrames frames,
            EntityExpressionRuntime.Evaluation evaluation) {
            return frames == null ? null : evaluation.openAnimationTrack(frames);
        }
    }
}
