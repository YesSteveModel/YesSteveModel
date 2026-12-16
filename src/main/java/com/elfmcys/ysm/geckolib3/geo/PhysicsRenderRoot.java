package com.elfmcys.ysm.geckolib3.geo;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Quaternionfc;
import org.joml.Vector3f;

/** Rigid model root shared by the solver and draw, with translation relative to the host dispatcher. */
public record PhysicsRenderRoot(double x, double y, double z, float offsetX, float offsetY, float offsetZ, float qx,
    float qy, float qz, float qw, RiderPose riderPose, @Nullable Quaternionfc localRotation) {

    public PhysicsRenderRoot(double x, double y, double z, float offsetX, float offsetY, float offsetZ, float qx,
        float qy, float qz, float qw, RiderPose riderPose) {
        this(x, y, z, offsetX, offsetY, offsetZ, qx, qy, qz, qw, riderPose, null);
    }

    /** Only the host's displayed yaw contributes inertia. GUI translation, mirroring and zoom stay in the draw. */
    public static PhysicsRenderRoot inventory(float bodyYaw) {
        var rotation = new Quaternionf().rotationY((float)Math.toRadians(180 - bodyYaw));
        return new PhysicsRenderRoot(0, 0, 0, 0, 0, 0, rotation.x, rotation.y, rotation.z, rotation.w, RiderPose.NONE);
    }

    public double distanceSquared(PhysicsRenderRoot other) {
        double dx = x - other.x;
        double dy = y - other.y;
        double dz = z - other.z;
        return dx * dx + dy * dy + dz * dz;
    }

    void apply(PoseStack pose, Quaternionf rotation) {
        pose.translate(offsetX, offsetY, offsetZ);
        pose.mulPose(localRotation == null ? rotation.set(qx, qy, qz, qw) : rotation.set(localRotation));
    }

    /** Main-thread host transform, consumed once after the vehicle has published the seat. */
    public static final class Body {
        private final double x, y, z;
        private final Matrix4f local;

        Body(Vec3 position, Vec3 hostOffset, Matrix4f body) {
            x = position.x + hostOffset.x;
            y = position.y + hostOffset.y;
            z = position.z + hostOffset.z;
            local = new Matrix4f(body);
        }

        public PhysicsRenderRoot finish(RiderPose rider) {
            var draw = new Quaternionf().rotateZYX(rider.roll(), 0, rider.pitch()).invert();
            local.rotate(draw).translate(0, 0.01f, 0);
            local.getNormalizedRotation(draw).normalize();
            float dx = local.m30(), dy = local.m31(), dz = local.m32();
            rider.prependSeat(local);

            // Preserve forward and up under shear. A reflected seat keeps its reflection only in the draw.
            var forward = local.getColumn(2, new Vector3f()).normalize();
            var right = local.getColumn(1, new Vector3f()).cross(forward).normalize();
            var up = forward.cross(right, new Vector3f());
            var q = new Matrix3f(right, up, forward).getNormalizedRotation(new Quaternionf()).normalize();
            if (!q.isFinite())
                throw new IllegalStateException("Invalid seat transform");
            return new PhysicsRenderRoot(x + local.m30(), y + local.m31(), z + local.m32(), dx, dy, dz, q.x, q.y, q.z,
                q.w, rider, draw);
        }
    }

    static final class Scratch {
        final PoseStack pose = new PoseStack();
        final Quaternionf rotation = new Quaternionf();

        void rotateRider(PoseStack target, float pitch, float roll) {
            target.mulPose(rotation.identity().rotateZYX(roll, 0, pitch).invert());
        }

        boolean reset() {
            if (!pose.clear())
                return false;
            pose.setIdentity();
            return true;
        }

        PhysicsRenderRoot capture(Vec3 position, Vec3 hostOffset) {
            var matrix = pose.last().pose();
            matrix.getNormalizedRotation(rotation).normalize();
            // The dispatcher owns the renderer offset.
            return new PhysicsRenderRoot(position.x + hostOffset.x + matrix.m30(),
                position.y + hostOffset.y + matrix.m31(), position.z + hostOffset.z + matrix.m32(), matrix.m30(),
                matrix.m31(), matrix.m32(), rotation.x, rotation.y, rotation.z, rotation.w, RiderPose.NONE);
        }
    }
}
