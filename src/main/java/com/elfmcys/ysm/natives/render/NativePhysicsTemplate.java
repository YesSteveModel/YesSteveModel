package com.elfmcys.ysm.natives.render;

import java.lang.ref.Reference;
import java.util.Objects;
import java.util.function.Function;
import org.jetbrains.annotations.Nullable;

/**
 * Unresolved [physics binding](docs/architecture/native-runtime/overview.md#视觉物理资产与实体世界).
 * No installation scratch, submission history or world is shared between callers.
 */
public final class NativePhysicsTemplate extends NativePhysicsBinding {
    NativePhysicsTemplate(State state, Metadata metadata) {
        super(state, metadata);
    }

    public static final class ConfigurationFailure extends IllegalStateException {
        private ConfigurationFailure() {
            super("Failed to resolve physics configuration");
        }
    }

    /**
     * Borrows a complete initial batch in compiled order. The caller owns the returned asset even before first use.
     *
     * @throws ConfigurationFailure if the accepted initial values cannot form a physical configuration
     */
    public NativePhysicsAsset resolve(float[] values) {
        Function<State, NativePhysicsAsset> factory = state -> new NativePhysicsAsset(state, metadata);
        try {
            long ptr = nResolve(get(), Objects.requireNonNull(values));
            if (ptr == 0)
                throw new ConfigurationFailure();
            if (ptr == -1)
                throw new IllegalStateException("Invalid physics template resolution");
            return adopt(ptr, factory);
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    /** Matches HOLD/REUSE validation without a world. Returns null on success and retains no sample. */
    public @Nullable NativePhysicsWorld.InvalidInputDiagnostic validateInput(double dt, double x, double y, double z,
        float qx, float qy, float qz, float qw, float[] boneAttributes) {
        try {
            long packed = nValidate(get(), dt, x, y, z, qx, qy, qz, qw, Objects.requireNonNull(boneAttributes));
            if (packed == -1)
                throw new IllegalStateException("Invalid physics template input");
            return NativePhysicsWorld.decodeDiagnostic(packed, metadata.boneNames());
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    private static native long nResolve(long template, float[] values);

    private static native long nValidate(long template, double dt, double x, double y, double z, float qx, float qy,
        float qz, float qw, float[] attributes);
}
