package com.elfmcys.ysm.natives.render;

import com.elfmcys.ysm.natives.NativeObject;
import org.jetbrains.annotations.Nullable;

import java.lang.ref.Reference;
import java.util.Objects;
import java.util.function.Function;

/** One installation's mutable world. The owner excludes overlapping step, snapshot, and close calls. */
public final class NativePhysicsWorld extends NativeObject {
    // Ordinals are part of the paired JNI ABI.
    public enum Action {
        HOLD, REUSE, RESET, ADVANCE
    }

    public enum Result {
        OK, SKIPPED, RESET, INVALID_INPUT, SOLVER_FAULT
    }

    public enum InvalidInputReason {
        NONE, NON_FINITE_DT, NON_FINITE_ROOT, NON_FINITE_ATTRIBUTE, INVALID_DT_RANGE, NEGATIVE_SCALE,
        SCALE_OUT_OF_RANGE, NON_UNIFORM_SCALE, NON_FINITE_PARAMETER
    }

    public record InvalidInputDiagnostic(InvalidInputReason reason, int boneSlot, @Nullable String boneName) {
        public String describe() {
            if (boneSlot < 0)
                return reason.name();
            return boneName != null ? reason.name() + " at bone '" + boneName + "' (slot " + boneSlot + ")"
                : reason.name() + " at bone slot " + boneSlot;
        }
    }

    public record Sample(Result result, @Nullable BonePhysicsDelta delta) {
    }

    public static final class CreationFailure extends IllegalStateException {
        private CreationFailure() {
            super("Failed to create physics world");
        }
    }

    private static final InvalidInputReason[] INVALID_REASONS = InvalidInputReason.values();
    private static final Sample SKIPPED = new Sample(Result.SKIPPED, null);
    private static final Sample INVALID = new Sample(Result.INVALID_INPUT, null);
    private static final Sample FAULT = new Sample(Result.SOLVER_FAULT, null);
    private final Sample reset;
    private @Nullable Sample advanceBuffer;
    private final int bodyCount;
    private final int jointCount;
    private final int distanceJointCount;
    private final @Nullable String[] boneNames;
    private volatile @Nullable InvalidInputDiagnostic lastInvalidInput;

    private NativePhysicsWorld(State state, NativePhysicsAsset asset) {
        super(state);
        var metadata = asset.metadata;
        reset = new Sample(Result.RESET, metadata.identity());
        bodyCount = metadata.bodies();
        jointCount = metadata.joints();
        distanceJointCount = metadata.distances();
        boneNames = metadata.boneNames();
    }

    public static NativePhysicsWorld create(NativePhysicsAsset asset) {
        Function<State, NativePhysicsWorld> factory = state -> new NativePhysicsWorld(state, asset);
        try {
            long ptr = nCreate(asset.get());
            if (ptr == 0) {
                throw new CreationFailure();
            }
            return adopt(ptr, factory);
        } finally {
            Reference.reachabilityFence(asset);
        }
    }

    /** For constant assets or HOLD and REUSE, which only validate the pose. */
    public Sample process(Action action, double dt, double x, double y, double z, float qx, float qy, float qz,
        float qw, float[] boneAttributes) {
        return process(action, dt, x, y, z, qx, qy, qz, qw, boneAttributes, null);
    }

    /**
     * Borrows one complete baked pose and rigid world root. RESET and ADVANCE consume all admitted parameters in
     * descriptor order. Only OK and RESET publish a delta. The returned snapshot survives later calls and close.
     */
    public Sample process(Action action, double dt, double x, double y, double z, float qx, float qy, float qz,
        float qw, float[] boneAttributes, @Nullable float[] parameters) {
        var candidate =
            action == Action.ADVANCE ? new Sample(Result.OK, new BonePhysicsDelta(reset.delta.indices)) : null;
        return processInto(action, dt, x, y, z, qx, qy, qz, qw, boneAttributes, parameters, candidate);
    }

    /**
     * Same inputs as {@link #process}, but lends the world's current advance buffer to its exclusive pose owner.
     * Extract synchronously before the next advance or close. Neither the sample nor its delta identifies a frame.
     */
    public Sample processBorrowed(Action action, double dt, double x, double y, double z, float qx, float qy, float qz,
        float qw, float[] boneAttributes, @Nullable float[] parameters) {
        if (action == Action.ADVANCE && advanceBuffer == null)
            advanceBuffer = new Sample(Result.OK, new BonePhysicsDelta(reset.delta.indices));
        return processInto(action, dt, x, y, z, qx, qy, qz, qw, boneAttributes, parameters,
            action == Action.ADVANCE ? advanceBuffer : null);
    }

    private Sample processInto(Action action, double dt, double x, double y, double z, float qx, float qy, float qz,
        float qw, float[] boneAttributes, @Nullable float[] parameters, @Nullable Sample candidate) {
        Objects.requireNonNull(boneAttributes);
        try {
            long handle = get();
            int result = nProcess(handle, action.ordinal(), dt, x, y, z, qx, qy, qz, qw, boneAttributes, parameters,
                candidate == null ? null : candidate.delta.values);
            return switch (result) {
                case 0 -> {
                    lastInvalidInput = null;
                    yield candidate;
                }
                case 1 -> SKIPPED;
                case 2 -> {
                    lastInvalidInput = null;
                    yield reset;
                }
                case 3 -> {
                    lastInvalidInput = decodeDiagnostic(nLastInvalidInput(handle), boneNames);
                    yield INVALID;
                }
                case 4 -> FAULT;
                default -> throw new IllegalStateException("Failed to process physics sample");
            };
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    public @Nullable InvalidInputDiagnostic lastInvalidInput() {
        return lastInvalidInput;
    }

    static @Nullable InvalidInputDiagnostic decodeDiagnostic(long packed, @Nullable String[] boneNames) {
        int ordinal = (int)(packed >>> 32);
        if (ordinal <= 0 || ordinal >= INVALID_REASONS.length)
            return null;
        int slot = (int)packed;
        String boneName = boneNames != null && slot >= 0 && slot < boneNames.length ? boneNames[slot] : null;
        return new InvalidInputDiagnostic(INVALID_REASONS[ordinal], slot, boneName);
    }

    public void setDebugContactCapture(boolean enabled) {
        try {
            nSetDebugContactCapture(get(), enabled);
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    /** Requires capture and a valid completed reset, advance or reuse under the same exclusive ownership. */
    public PhysicsDebugSnapshot readDebugSnapshot() {
        return readSnapshot(false);
    }

    /** Use instead of the ordinary snapshot immediately after a successful world RESET or ADVANCE, before any reuse. */
    public PhysicsDebugSnapshot readRecordingSnapshot() {
        return readSnapshot(true);
    }

    private PhysicsDebugSnapshot readSnapshot(boolean recording) {
        var snapshot = new PhysicsDebugSnapshot(bodyCount, jointCount, distanceJointCount, recording);
        try {
            int result = nSnapshot(get(), snapshot.packed, snapshot.observed, snapshot.touching, snapshot.gravityFactors);
            if (result == -2)
                throw new IllegalStateException("Call setDebugContactCapture(true) before stepping the physics world");
            if (result < 0) {
                throw new IllegalStateException("Failed to read physics snapshot");
            }
            snapshot.contactsSampled = result == 1;
            return snapshot;
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    private static native long nCreate(long asset);

    private static native int nProcess(long world, int action, double dt, double x, double y, double z, float qx,
        float qy, float qz, float qw, float[] attributes, @Nullable float[] parameters, @Nullable float[] output);

    private static native long nLastInvalidInput(long world);

    private static native void nSetDebugContactCapture(long world, boolean enabled);

    private static native int nSnapshot(long world, float[] output, long[] observed, long[] touching,
        @Nullable float[] gravityFactors);
}
