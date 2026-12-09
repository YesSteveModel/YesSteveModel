package com.elfmcys.ysm.geckolib3.geo;

import com.elfmcys.ysm.client.animation.AnimationParallelTicker.RiderPose;
import com.mojang.blaze3d.vertex.PoseStack;
import org.joml.Quaternionf;

/** Rigid model root shared by the solver and draw, with translation relative to the host dispatcher. */
public record PhysicsRenderRoot(double x, double y, double z, float offsetX, float offsetY, float offsetZ, float qx,
    float qy, float qz, float qw, RiderPose riderPose) {
    public double distanceSquared(PhysicsRenderRoot other) {
        double dx = x - other.x;
        double dy = y - other.y;
        double dz = z - other.z;
        return dx * dx + dy * dy + dz * dz;
    }

    void apply(PoseStack pose) {
        pose.translate(offsetX, offsetY, offsetZ);
        pose.mulPose(new Quaternionf(qx, qy, qz, qw));
    }
}
