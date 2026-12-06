package com.elfmcys.ysm.geckolib3.core.keyframe.bone;

import com.elfmcys.ysm.geckolib3.core.util.MathUtil;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import org.joml.Vector3f;

public class CatmullRomKeyFrame extends BoneKeyFrame {
    private final Vector3v leftPoint;
    private final Vector3v endPoint;
    private final Vector3v rightPoint;
    private final Vector3v postPoint;

    public CatmullRomKeyFrame(float startTick, float totalTick, Vector3v leftPoint, Vector3v current, Vector3v endPoint,
        Vector3v postRight, Vector3v postPoint) {
        super(startTick, totalTick, current);
        this.leftPoint = leftPoint;
        this.endPoint = endPoint;
        this.rightPoint = postRight;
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
        // A control point's expressions must finish before evaluating the next point.
        leftPoint.eval(evaluation, dest);
        float leftX = dest.x, leftY = dest.y, leftZ = dest.z;
        beginPoint.eval(evaluation, dest);
        float beginX = dest.x, beginY = dest.y, beginZ = dest.z;
        endPoint.eval(evaluation, dest);
        float endX = dest.x, endY = dest.y, endZ = dest.z;
        rightPoint.eval(evaluation, dest);
        return dest.set(MathUtil.catmullRom(percentCompleted, leftX, beginX, endX, dest.x),
            MathUtil.catmullRom(percentCompleted, leftY, beginY, endY, dest.y),
            MathUtil.catmullRom(percentCompleted, leftZ, beginZ, endZ, dest.z));
    }
}
