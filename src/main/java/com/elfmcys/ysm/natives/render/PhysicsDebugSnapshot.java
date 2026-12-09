package com.elfmcys.ysm.natives.render;

import java.util.Objects;

/** A detached read-only model-space snapshot in metres, valid after the world is closed. */
public final class PhysicsDebugSnapshot {
    private static final int BODY_STRIDE = 14;
    private static final int JOINT_STRIDE = 22;
    private static final int DISTANCE_JOINT_STRIDE = 11;
    private static final DisableReason[] DISABLE_REASONS = DisableReason.values();
    private final int bodies;
    private final int joints;
    private final int distanceJoints;
    private final int wordsPerRow;
    final float[] packed;
    final long[] observed;
    final long[] touching;
    boolean contactsSampled;

    PhysicsDebugSnapshot(int bodies, int joints, int distanceJoints) {
        this.bodies = bodies;
        this.joints = joints;
        this.distanceJoints = distanceJoints;
        wordsPerRow = (bodies + Long.SIZE - 1) / Long.SIZE;
        packed = new float[bodies * BODY_STRIDE + joints * JOINT_STRIDE + distanceJoints * DISTANCE_JOINT_STRIDE];
        observed = new long[bodies * wordsPerRow];
        touching = new long[observed.length];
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

    public Body body(int index) {
        int p = Objects.checkIndex(index, bodies) * BODY_STRIDE;
        return new Body((int)packed[p], (int)packed[p + 1], packed[p + 2], packed[p + 3], packed[p + 4], packed[p + 5],
            packed[p + 6], packed[p + 7], packed[p + 8], packed[p + 9], packed[p + 10], packed[p + 11], packed[p + 12],
            DISABLE_REASONS[(int)packed[p + 13]]);
    }

    public Joint joint(int index) {
        int p = bodies * BODY_STRIDE + Objects.checkIndex(index, joints) * JOINT_STRIDE;
        return new Joint((int)packed[p], (int)packed[p + 1], (int)packed[p + 2], packed[p + 3], packed[p + 4],
            packed[p + 5], packed[p + 6], packed[p + 7], packed[p + 8], packed[p + 9], packed[p + 10], packed[p + 11],
            packed[p + 12], packed[p + 13], packed[p + 14], packed[p + 15], packed[p + 16] != 0, (int)packed[p + 17],
            packed[p + 18], packed[p + 19], packed[p + 20], packed[p + 21]);
    }

    public DistanceJoint distanceJoint(int index) {
        int p = bodies * BODY_STRIDE + joints * JOINT_STRIDE
            + Objects.checkIndex(index, distanceJoints) * DISTANCE_JOINT_STRIDE;
        return new DistanceJoint((int)packed[p], (int)packed[p + 1], packed[p + 2], packed[p + 3], packed[p + 4],
            packed[p + 5], packed[p + 6], packed[p + 7], packed[p + 8], packed[p + 9], packed[p + 10] != 0);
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
        NONE, HIDDEN, ZERO_SCALE
    }

    /** Shape selectors are NONE, SPHERE, BOX and CAPSULE in ascending order. Capsule uses radius and half-height. */
    public record Body(int mode, int shape, float radiusOrX, float y, float z, float px, float py, float pz, float qx,
        float qy, float qz, float qw, float scale, DisableReason disableReason) {
    }

    /** Angles are in radians. A NaN angle denotes an undefined component or a suspended joint. */
    public record Joint(int bodyA, int bodyB, int limit, float ax, float ay, float az, float bx, float by, float bz,
        float qx, float qy, float qz, float qw, float animationX, float animationY, float animationZ, boolean enabled,
        int hardLimitChild, float twist, float swingY, float swingZ, float coneAngle) {
    }

    public record DistanceJoint(int bodyA, int bodyB, float ax, float ay, float az, float bx, float by, float bz,
        float minDistance, float maxDistance, boolean enabled) {
    }
}
