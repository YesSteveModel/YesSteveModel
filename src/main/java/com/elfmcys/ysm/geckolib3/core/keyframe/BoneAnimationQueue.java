/*
 * Copyright (c) 2020. Author: Bernie G. (Gecko)
 */

package com.elfmcys.ysm.geckolib3.core.keyframe;

import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.host.AnimationExecutionState;
import com.elfmcys.ysm.expression.host.ControllerExecutionState;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.BoneKeyFrame;
import com.elfmcys.ysm.geckolib3.core.keyframe.point.AnimationPoint;
import com.elfmcys.ysm.geckolib3.core.keyframe.point.BeginningTransitionPoint;
import com.elfmcys.ysm.geckolib3.core.snapshot.BoneSnapshot;
import com.elfmcys.ysm.geckolib3.core.snapshot.BoneTopLevelSnapshot;

import com.elfmcys.ysm.geckolib3.util.SegmentCursor;
import org.jetbrains.annotations.Nullable;
import org.joml.Vector3f;

public class BoneAnimationQueue {
    private final ControllerExecutionState controller;
    private final AnimationExecutionState animation;
    public final BoneTopLevelSnapshot topLevelSnapshot;
    public final BoneSnapshot transitionOffset;

    @Nullable
    public SegmentCursor<BoneKeyFrame> rotationKeyFrames;
    @Nullable
    public SegmentCursor<BoneKeyFrame> positionKeyFrames;
    @Nullable
    public SegmentCursor<BoneKeyFrame> scaleKeyFrames;

    private boolean active = false;
    private float blendWeight = 1;

    public Vector3f rotationOffset;
    public Vector3f positionOffset;
    public Vector3f scaleOffset;

    public boolean disableEndingTransition;

    public AnimationPoint rotation;
    public AnimationPoint position;
    public AnimationPoint scale;

    public BoneAnimationQueue(BoneTopLevelSnapshot snapshot, ControllerExecutionState controller,
        AnimationExecutionState animation) {
        this.controller = controller;
        this.animation = animation;
        topLevelSnapshot = snapshot;
        transitionOffset = new BoneSnapshot(snapshot.bone);
    }

    // Sampling can outlive advancement and alternate between players on the same bone.
    public Vector3f sample(AnimationPoint point, EntityExpressionRuntime.Evaluation evaluation, Vector3f dest) {
        evaluation.setControllerContext(controller);
        evaluation.setAnimationContext(animation);
        try {
            return point.getLerpPoint(evaluation, dest);
        } finally {
            evaluation.setControllerContext(null);
        }
    }

    public Vector3f sampleTransitionTarget(BeginningTransitionPoint point,
        EntityExpressionRuntime.Evaluation evaluation, Vector3f dest) {
        evaluation.setControllerContext(controller);
        evaluation.setAnimationContext(animation);
        try {
            return point.getTransitionDst(evaluation, dest);
        } finally {
            evaluation.setControllerContext(null);
        }
    }

    public void setActive(BoneAnimation animation, EntityExpressionRuntime.Evaluation evaluation) {
        rotationKeyFrames = animation.rotationCursor(evaluation);
        positionKeyFrames = animation.positionCursor(evaluation);
        scaleKeyFrames = animation.scaleCursor(evaluation);
        active = true;
        disableEndingTransition = scaleKeyFrames != null;
        resetQueues();
    }

    public BoneSnapshot transitionOffset() {
        return transitionOffset;
    }

    public AnimationPoint rotation() {
        return rotation;
    }

    public AnimationPoint position() {
        return position;
    }

    public AnimationPoint scale() {
        return scale;
    }

    /**
     * 该骨骼上是否有动画
     */
    public boolean isActive() {
        return active;
    }

    public void setInactive() {
        rotationKeyFrames = null;
        positionKeyFrames = null;
        scaleKeyFrames = null;

        rotationOffset = null;
        positionOffset = null;
        scaleOffset = null;

        active = false;
        resetQueues();
    }

    /**
     * 权重不小于 0
     */
    public float getBlendWeight() {
        return blendWeight;
    }

    public void setBlendWeight(float blendWeight) {
        this.blendWeight = blendWeight > 0 ? blendWeight : 0; // bb 里就是这样的
    }

    public void resetQueues() {
        rotation = null;
        position = null;
        scale = null;
    }
}
