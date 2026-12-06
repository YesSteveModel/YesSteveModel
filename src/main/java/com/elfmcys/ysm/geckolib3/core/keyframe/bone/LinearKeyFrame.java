package com.elfmcys.ysm.geckolib3.core.keyframe.bone;

import com.elfmcys.ysm.geckolib3.core.util.MathUtil;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import org.joml.Vector3f;

public class LinearKeyFrame extends BoneKeyFrame {
    private final Vector3v endPoint;
    private final Vector3v postPoint;

    public LinearKeyFrame(float startTick, float totalTick, Vector3v beginPoint, Vector3v endPoint,
        Vector3v postPoint) {
        super(startTick, totalTick, beginPoint);
        this.endPoint = endPoint;
        this.postPoint = postPoint;
    }

    @Override
    public Vector3f getLerpPoint(EntityExpressionRuntime.Evaluation evaluation, float percentCompleted, Vector3f dest) {
        if (isBegin(percentCompleted)) {
            return beginPoint.eval(evaluation, dest);
        }
        if (isEnd(percentCompleted)) {
            return postPoint.eval(evaluation, dest);
        }
        beginPoint.eval(evaluation, dest);
        float beginX = dest.x, beginY = dest.y, beginZ = dest.z;
        endPoint.eval(evaluation, dest);
        return dest.set(MathUtil.lerpValues(percentCompleted, beginX, dest.x),
            MathUtil.lerpValues(percentCompleted, beginY, dest.y),
            MathUtil.lerpValues(percentCompleted, beginZ, dest.z));
    }
}
