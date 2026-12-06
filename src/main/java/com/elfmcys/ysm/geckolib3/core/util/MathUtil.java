package com.elfmcys.ysm.geckolib3.core.util;

import net.minecraft.util.Mth;
import org.joml.Math;
import org.joml.Quaternionf;
import org.joml.Vector3f;

public class MathUtil {
    private static final float DEGREES_TO_RADIANS = Mth.DEG_TO_RAD;
    private static final float RADIANS_TO_DEGREES = Mth.RAD_TO_DEG;
    public static final float PI = (float)Math.PI;

    public static final float ROUND = (float)Math.toRadians(360f);
    public static final float HALF_ROUND = (float)Math.toRadians(180f);

    public static final Vector3f ZERO = new Vector3f(0.0f, 0.0f, 0.0f);
    public static final Vector3f ONE = new Vector3f(1.0f, 1.0f, 1.0f);

    /**
     * 只能用于最终插值，不可用于中间计算
     */
    public static void lerpRotationValues(float percentCompleted, Vector3f begin, Vector3f end, Vector3f initRot,
        Vector3f dst) {
        float initX = initRot.x, initY = initRot.y, initZ = initRot.z;
        var beginQuat = new Quaternionf().rotateZYX(begin.z + initZ, begin.y + initY, begin.x + initX);
        var endQuat = new Quaternionf().rotateZYX(end.z + initZ, end.y + initY, end.x + initX);
        beginQuat.nlerp(endQuat, percentCompleted, endQuat);
        getEulerAnglesZYX(endQuat, dst).sub(initX, initY, initZ);
    }

    /**
     * 当前版本 joml 的这个方法有 bug，此为修复后的版本
     */
    public static Vector3f getEulerAnglesZYX(Quaternionf q, Vector3f eulerAngles) {
        eulerAngles.x = Math.atan2(q.y * q.z + q.w * q.x, 0.5f - q.x * q.x - q.y * q.y);
        eulerAngles.y = Math.safeAsin(-2.0f * (q.x * q.z - q.w * q.y));
        eulerAngles.z = Math.atan2(q.x * q.y + q.w * q.z, 0.5f - q.y * q.y - q.z * q.z);
        return eulerAngles;
    }

    public static void lerpValues(float percentCompleted, Vector3f begin, Vector3f end, Vector3f dst) {
        dst.set(lerpValues(percentCompleted, begin.x(), end.x()), lerpValues(percentCompleted, begin.y(), end.y()),
            lerpValues(percentCompleted, begin.z(), end.z()));
    }

    public static float lerpValues(float percentCompleted, float startValue, float endValue) {
        return (startValue + percentCompleted * (endValue - startValue));
    }

    public static float catmullRom(float percent, float left, float begin, float end, float right) {
        float v0 = (end - left) * 0.5f;
        float v1 = (right - begin) * 0.5f;
        float t2 = percent * percent;
        float t3 = percent * t2;
        return ((2 * begin - 2 * end + v0 + v1) * t3 + (-3 * begin + 3 * end - 2 * v0 - v1) * t2 + v0 * percent
            + begin);
    }

    public static float degreesToRadians(float degrees) {
        return degrees * DEGREES_TO_RADIANS;
    }

    public static float radiansToDegrees(float degrees) {
        return degrees * RADIANS_TO_DEGREES;
    }

    public static void wrapRotation(Vector3f value, Vector3f dst) {
        dst.set(wrapRotation(value.x), wrapRotation(value.y), wrapRotation(value.z));
    }

    public static Vector3f wrapRotation(Vector3f value) {
        return new Vector3f(wrapRotation(value.x), wrapRotation(value.y), wrapRotation(value.z));
    }

    public static float wrapRotation(float value) {
        float f = value % ROUND;
        if (f >= HALF_ROUND) {
            f -= ROUND;
        }

        if (f < -HALF_ROUND) {
            f += ROUND;
        }

        return f;
    }

    public static void computeWeightedScale(Vector3f value, float weight, Vector3f dst) {
        dst.set(computeWeightedScale(value.x, weight), computeWeightedScale(value.y, weight),
            computeWeightedScale(value.z, weight));
    }

    public static float computeWeightedScale(float value, float weight) {
        return 1f + (value - 1f) * weight;
    }
}
