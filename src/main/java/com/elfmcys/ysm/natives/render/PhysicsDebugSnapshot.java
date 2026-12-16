package com.elfmcys.ysm.natives.render;

import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

/** Detached values from a completed sample. Geometry is in model space, gravity is in world space. */
public final class PhysicsDebugSnapshot {
    private static final int HEADER = 3;
    private static final int BODY_STRIDE = 23;
    private static final int JOINT_STRIDE = 52;
    private static final int DISTANCE_JOINT_STRIDE = 15;
    private static final DisableReason[] DISABLE_REASONS = DisableReason.values();
    private static final ConstraintDisableReason[] CONSTRAINT_REASONS = ConstraintDisableReason.values();
    private final int bodies;
    private final int joints;
    private final int distanceJoints;
    private final int wordsPerRow;
    final float[] packed;
    final long[] observed;
    final long[] touching;
    final @Nullable float[] gravityFactors;
    boolean contactsSampled;

    PhysicsDebugSnapshot(int bodies, int joints, int distanceJoints, boolean recording) {
        this.bodies = bodies;
        this.joints = joints;
        this.distanceJoints = distanceJoints;
        wordsPerRow = (bodies + Long.SIZE - 1) / Long.SIZE;
        packed =
            new float[HEADER + bodies * BODY_STRIDE + joints * JOINT_STRIDE + distanceJoints * DISTANCE_JOINT_STRIDE];
        observed = new long[bodies * wordsPerRow];
        touching = new long[observed.length];
        gravityFactors = recording ? new float[bodies] : null;
    }

    public int bodyCount() {
        return bodies;
    }

    public int jointCount() {
        return joints;
    }

    public int distanceJointCount() {
        return distanceJoints;
    }

    public Vec3 gravity() {
        return vec(0);
    }

    public boolean hasGravityFactors() {
        return gravityFactors != null;
    }

    /** Before integration damping. Inactive and kinematic bodies have no reading. */
    public float gravityFactor(int body) {
        if (gravityFactors == null)
            throw new IllegalStateException("Gravity factors require a recording snapshot");
        return gravityFactors[body];
    }

    private Vec3 vec(int p) {
        return new Vec3(packed[p], packed[p + 1], packed[p + 2]);
    }

    public Body body(int index) {
        int p = HEADER + Objects.checkIndex(index, bodies) * BODY_STRIDE;
        return new Body((int)packed[p], (int)packed[p + 1], packed[p + 2], packed[p + 3], packed[p + 4], packed[p + 5],
            packed[p + 6], packed[p + 7], packed[p + 8], packed[p + 9], packed[p + 10], packed[p + 11], packed[p + 12],
            DISABLE_REASONS[(int)packed[p + 13]], packed[p + 14] != 0, packed[p + 15], packed[p + 16], packed[p + 17],
            packed[p + 18], packed[p + 19], packed[p + 20], packed[p + 21], packed[p + 22]);
    }

    public Joint joint(int index) {
        int p = HEADER + bodies * BODY_STRIDE + Objects.checkIndex(index, joints) * JOINT_STRIDE;
        boolean swing = Float.isNaN(packed[p + 25]);
        return new Joint((int)packed[p], (int)packed[p + 1], (int)packed[p + 2], packed[p + 3], packed[p + 4],
            packed[p + 5], packed[p + 6], packed[p + 7], packed[p + 8], packed[p + 9], packed[p + 10], packed[p + 11],
            packed[p + 12], packed[p + 13], packed[p + 14], packed[p + 15], packed[p + 16] != 0, (int)packed[p + 17],
            packed[p + 18], packed[p + 19], packed[p + 20], packed[p + 21], CONSTRAINT_REASONS[(int)packed[p + 22]],
            packed[p + 23] != 0, packed[p + 24] == 0 ? PhysicsTargetPose.REST_POSE : PhysicsTargetPose.ANIMATION,
            packed[p + 25], vec(p + 26), vec(p + 29), vec(p + 32), vec(p + 35), vec(p + 38),
            new Quat(packed[p + 41], packed[p + 42], packed[p + 43], packed[p + 44]), packed[p + 45], packed[p + 46],
            swing ? packed[p + 47] : Float.NaN, swing ? packed[p + 48] : Float.NaN,
            swing ? packed[p + 49] : Float.NaN, swing ? packed[p + 50] : Float.NaN, packed[p + 51] != 0);
    }

    public DistanceJoint distanceJoint(int index) {
        int p = HEADER + bodies * BODY_STRIDE + joints * JOINT_STRIDE
            + Objects.checkIndex(index, distanceJoints) * DISTANCE_JOINT_STRIDE;
        return new DistanceJoint((int)packed[p], (int)packed[p + 1], packed[p + 2], packed[p + 3], packed[p + 4],
            packed[p + 5], packed[p + 6], packed[p + 7], packed[p + 8], packed[p + 9], packed[p + 10] != 0,
            CONSTRAINT_REASONS[(int)packed[p + 11]], packed[p + 12] != 0, packed[p + 13], packed[p + 14]);
    }

    public boolean contactsSampled() {
        return contactsSampled;
    }

    public ContactState contact(int a, int b) {
        Objects.checkIndex(a, bodies);
        Objects.checkIndex(b, bodies);
        if (!contactsSampled)
            return ContactState.UNSAMPLED;
        int word = a * wordsPerRow + b / Long.SIZE;
        long bit = 1L << b;
        if ((observed[word] & bit) == 0)
            return ContactState.NO_MANIFOLD;
        return (touching[word] & bit) != 0 ? ContactState.TOUCHING : ContactState.SPECULATIVE;
    }

    public void forEachContact(ContactConsumer consumer) {
        if (!contactsSampled)
            return;
        for (int a = 0; a + 1 < bodies; a++) {
            int start = a + 1;
            int first = start / Long.SIZE;
            int row = a * wordsPerRow;
            for (int word = first; word < wordsPerRow; word++) {
                long candidates = observed[row + word];
                if (word == first)
                    candidates &= -1L << start;
                while (candidates != 0) {
                    int bit = Long.numberOfTrailingZeros(candidates);
                    consumer.accept(a, word * Long.SIZE + bit,
                        (touching[row + word] & (1L << bit)) != 0 ? ContactState.TOUCHING : ContactState.SPECULATIVE);
                    candidates &= candidates - 1;
                }
            }
        }
    }

    @FunctionalInterface
    public interface ContactConsumer {
        void accept(int a, int b, ContactState state);
    }

    public enum ContactState {
        UNSAMPLED, NO_MANIFOLD, SPECULATIVE, TOUCHING
    }

    public enum DisableReason {
        NONE, HIDDEN, ZERO_SCALE, AUTHOR
    }

    public enum ConstraintDisableReason {
        NONE, AUTHOR, ENDPOINT
    }

    public record Vec3(float x, float y, float z) {
    }

    public record Quat(float x, float y, float z, float w) {
    }

    /** Shape selectors are NONE, SPHERE, BOX and CAPSULE in ascending order. Capsule uses radius and half-height. */
    public record Body(int mode, int shape, float radiusOrX, float y, float z, float px, float py, float pz, float qx,
        float qy, float qz, float qw, float scale, DisableReason disableReason, boolean active, float gravityScale,
        float gravityFalloff, float immobile, float linearDecayRate, float angularDecayRate, float friction,
        float restitution, float mass) {
        public boolean enabled() {
            return disableReason == DisableReason.NONE;
        }
    }

    /**
     * Angles are in radians. Undefined measurements are NaN, including the constraint-space target when disabled. P1
     * and P2 use the declared spring mode. Active is the author switch and enabled includes endpoint availability.
     */
    public record Joint(int bodyA, int bodyB, int limit, float ax, float ay, float az, float bx, float by, float bz,
        float qx, float qy, float qz, float qw, float animationX, float animationY, float animationZ, boolean enabled,
        int hardLimitChild, float twist, float swingY, float swingZ, float coneAngle,
        ConstraintDisableReason disableReason, boolean active, PhysicsTargetPose targetPose, float coneHalfAngle,
        Vec3 linearSpringP1, Vec3 linearSpringP2, Vec3 angularSpringP1, Vec3 angularSpringP2, Vec3 targetPosition,
        Quat targetRotation, float twistMin, float twistMax, float swingYMin, float swingYMax, float swingZMin,
        float swingZMax, boolean translationLocked) {
    }

    public record DistanceJoint(int bodyA, int bodyB, float ax, float ay, float az, float bx, float by, float bz,
        float minDistance, float maxDistance, boolean enabled, ConstraintDisableReason disableReason, boolean active,
        float springP1, float springP2) {
    }
}
