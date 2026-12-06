package com.elfmcys.ysm.geckolib3.core.controller;

import com.elfmcys.ysm.geckolib3.core.keyframe.AnimationVec3;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.geckolib3.core.snapshot.BoneTopLevelSnapshot;
import org.joml.Vector3f;

/** Polls write into distinct, caller-owned output and sample buffers. A false result leaves the output unspecified. */
public interface IBoneAnimationQueue {
    BoneTopLevelSnapshot getSnapshot();

    boolean pollRotationPoint(EntityExpressionRuntime.Evaluation evaluation, AnimationVec3 target, Vector3f sample);

    boolean pollPositionPoint(EntityExpressionRuntime.Evaluation evaluation, AnimationVec3 target, Vector3f sample);

    boolean pollScalePoint(EntityExpressionRuntime.Evaluation evaluation, AnimationVec3 target, Vector3f sample);
}
