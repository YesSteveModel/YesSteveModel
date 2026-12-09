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
        SCALE_OUT_OF_RANGE, NON_UNIFORM_SCALE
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
    private final int bodyCount;
    private final int jointCount;
    private final int distanceJointCount;
    private final @Nullable String[] boneNames;
    private volatile @Nullable InvalidInputDiagnostic lastInvalidInput;

    private NativePhysicsWorld(State state, NativePhysicsAsset asset) {
        super(state);
        reset = new Sample(Result.RESET, asset.identity);
        bodyCount = asset.bodyCount;
        jointCount = asset.jointCount;
        distanceJointCount = asset.distanceJointCount;
        boneNames = asset.boneNames;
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

    /** Uses one complete baked-order attribute sample and a rigid world root. Only OK and RESET publish a delta. */
    public Sample process(Action action, double dt, double x, double y, double z, float qx, float qy, float qz,
        float qw, float[] boneAttributes) {
        Objects.requireNonNull(boneAttributes);
        var candidate =
            action == Action.ADVANCE ? new Sample(Result.OK, new BonePhysicsDelta(reset.delta.indices)) : null;
        try {
            long handle = get();
            int result = nProcess(handle, action.ordinal(), dt, x, y, z, qx, qy, qz, qw, boneAttributes,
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
                    lastInvalidInput = decodeDiagnostic(nLastInvalidInput(handle));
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

    private @Nullable InvalidInputDiagnostic decodeDiagnostic(long packed) {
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

    public PhysicsDebugSnapshot readDebugSnapshot() {
        var snapshot = new PhysicsDebugSnapshot(bodyCount, jointCount, distanceJointCount);
        try {
            int result = nSnapshot(get(), snapshot.packed, snapshot.observed, snapshot.touching);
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
        float qy, float qz, float qw, float[] attributes, @Nullable float[] output);

    private static native long nLastInvalidInput(long world);

    private static native void nSetDebugContactCapture(long world, boolean enabled);

    private static native int nSnapshot(long world, float[] output, long[] observed, long[] touching);
}
