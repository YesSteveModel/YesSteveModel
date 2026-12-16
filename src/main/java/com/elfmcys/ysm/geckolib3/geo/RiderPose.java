package com.elfmcys.ysm.geckolib3.geo;

import com.mojang.blaze3d.vertex.PoseStack;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3f;
import org.joml.Matrix4f;

/** One seat's value snapshot. No references to the vehicle or its extract survive in physics history. */
public final class RiderPose {
    public static final RiderPose NONE = new RiderPose(null, 0, 0);

    private final Matrix4f seat;
    private final Matrix3f normal;
    private final float pitch;
    private final float roll;

    private RiderPose(@Nullable Matrix4f seat, float pitch, float roll) {
        this.seat = seat;
        normal = seat == null ? null : seat.normal(new Matrix3f());
        this.pitch = pitch;
        this.roll = roll;
    }

    /** Takes ownership of the detached locator. The riding offset is in seat space, after yaw compensation. */
    public static RiderPose capture(@Nullable Matrix4f locator, float yaw, double offset, float pitch, float roll) {
        if (locator == null)
            return pitch == 0 && roll == 0 ? NONE : new RiderPose(null, pitch, roll);
        float angle = (float)Math.toRadians(180 - yaw);
        locator.rotateLocalY(angle).rotateY(-angle).translate(0, (float)offset, 0);
        return new RiderPose(locator, pitch, roll);
    }

    public float pitch() {
        return pitch;
    }

    public float roll() {
        return roll;
    }

    public void applySeat(PoseStack stack) {
        if (seat != null) {
            var top = stack.last();
            top.pose().mulAffine(seat);
            top.normal().mul(normal);
        }
    }

    void prependSeat(Matrix4f body) {
        if (seat != null)
            seat.mulAffine(body, body);
    }
}
