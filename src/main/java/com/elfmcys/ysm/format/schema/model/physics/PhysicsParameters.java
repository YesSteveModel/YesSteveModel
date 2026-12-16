package com.elfmcys.ysm.format.schema.model.physics;

import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto;

/** Shared mapping for static expansion, installation and sampling in the authored domain. */
public final class PhysicsParameters {
    public static final float DEFAULT_MAX_PULL_FREQUENCY_HZ = 5f;

    private PhysicsParameters() {}

    public static boolean isInitialization(PhysicsQuantity quantity) {
        return switch (quantity) {
            case RADIUS, HALF_HEIGHT, HALF_EXTENTS, LOCAL_POSITION, MASS, TWIST_MIN, TWIST_MAX, SWING_Y_MIN,
                SWING_Y_MAX, SWING_Z_MIN, SWING_Z_MAX, CHAIN_RADIUS -> true;
            default -> false;
        };
    }

    public static PhysicsQuantity field(PhysicsQuantity quantity) {
        return switch (quantity) {
            case CHAIN_RADIUS -> PhysicsQuantity.RADIUS;
            case CHAIN_PULL -> PhysicsQuantity.ANGULAR_FREQUENCY_HZ;
            case CHAIN_SPRING -> PhysicsQuantity.ANGULAR_DAMPING_RATIO;
            case LINK_PULL -> PhysicsQuantity.FREQUENCY_HZ;
            case LINK_SPRING -> PhysicsQuantity.DAMPING_RATIO;
            case COMPRESS -> PhysicsQuantity.MIN_DISTANCE;
            case STRETCH -> PhysicsQuantity.MAX_DISTANCE;
            default -> quantity;
        };
    }

    public static boolean validMaxPullFrequencyHz(double value) {
        return value > 0 && value <= 15;
    }

    /** For multiplier-capable quantities this also governs unsampled raw keys. */
    public static boolean validBase(PhysicsQuantity quantity, double value) {
        return Double.isFinite(value) && switch (quantity) {
            case CHAIN_RADIUS -> value > 0;
            case LINEAR_DAMPING, ANGULAR_DAMPING -> value >= 0 && value < 1;
            case GRAVITY_SCALE -> true;
            case STRETCH -> value >= 0;
            case CONE_HALF_ANGLE -> value >= 0 && value <= 180;
            case LINK_PULL -> value > 0 && value <= 1;
            case CHAIN_PULL, CHAIN_SPRING, IMMOBILE, GRAVITY_FALLOFF, COMPRESS, LINK_SPRING -> value >= 0 && value <= 1;
            default -> false;
        };
    }

    public static float expand(PhysicsQuantity quantity, float value, double rest) {
        return expand(quantity, value, rest, DEFAULT_MAX_PULL_FREQUENCY_HZ);
    }

    /** Requires a domain-checked value. The caller owns runtime clamping and checks the result for overflow. */
    public static float expand(PhysicsQuantity quantity, float value, double rest, float maxPullFrequencyHz) {
        return switch (quantity) {
            case CHAIN_PULL -> maxPullFrequencyHz * value;
            case LINK_PULL -> 6f * value;
            case CHAIN_SPRING -> (float)(1.5 - 1.35 * value);
            case LINK_SPRING -> 1.5f - 1.35f * value;
            case COMPRESS -> (float)(rest * (1.0 - value));
            case STRETCH -> (float)(rest * (1.0 + value));
            case CONE_HALF_ANGLE, TWIST_MIN, TWIST_MAX, SWING_Y_MIN, SWING_Y_MAX, SWING_Z_MIN, SWING_Z_MAX ->
                (float)Math.toRadians(value);
            default -> value;
        };
    }

    /** Both limits of a dynamic window must use the persisted anchors, even when only one limit is dynamic. */
    public static double restLength(PhysicsVec3Proto a, PhysicsVec3Proto b) {
        double dx = (double)a.xUnsafe() - b.xUnsafe();
        double dy = (double)a.yUnsafe() - b.yUnsafe();
        double dz = (double)a.zUnsafe() - b.zUnsafe();
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }
}
