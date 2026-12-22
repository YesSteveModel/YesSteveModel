package com.elfmcys.ysm.natives.render;

import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.buffer.annotation.Borrowed;
import com.elfmcys.ysm.util.Closeable;
import java.lang.ref.Reference;
import java.nio.ByteBuffer;
import java.util.Objects;
import org.jetbrains.annotations.Nullable;

/**
 * Owns one reusable geometry slice. The frame keeps this owner until the last upload or cancellation. No input
 * reference or native model pointer survives the synchronous call.
 *
 * <p>
 * Execution: the draw owner excludes state mutation, invalidation and release while extracting. Finish all uses of the
 * slice before reusing or closing it. A successful empty extraction has zero vertices. Failure clears the previous
 * result and leaves the ordinary draw publication intact.
 *
 * <p>
 * Seam: implements [effect geometry extraction](docs/architecture/native-runtime/overview.md#特效几何与掩码).
 */
public final class NativeEffectExtractor implements Closeable {
    private static final int CUSTOM = 0, BLOOM = 1, DISTORTION = 2, MASK = 3, SURFACE = 4, SHELL = 5;
    private static final int BATCH_COUNT = Batch.values().length;
    private static final NativeBuffer EMPTY = NativeBuffer.borrow(ByteBuffer.allocateDirect(0));

    public enum CullMode {
        AUTO, BACK, FRONT, NONE
    }

    /** Submission order. Each quad uses indices 0,1,2 and 2,3,0 with CCW front faces. */
    public enum Batch {
        CUTOUT, CUTOUT_NO_CULLING, TRANSLUCENT, TRANSLUCENT_CULLING, EXTRA_CULLING, EXTRA_TWO_SIDED
    }

    public enum BodyMaterial {
        CUTOUT, TRANSLUCENT, OUTLINE
    }

    /** One body draw uses one actual material, even if both opaque and translucent partitions are present. */
    public record MaskMaterial(BodyMaterial type, float alphaCutoff, boolean cutoffAfterModulation) {
        public MaskMaterial {
            Objects.requireNonNull(type);
            if (!Float.isFinite(alphaCutoff))
                throw new IllegalArgumentException("Invalid mask cutoff");
        }
    }

    /** Encloses the emitted model-space positions before any shader displacement. */
    public record Bounds(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
    }

    private final int[] metadata = new int[BATCH_COUNT + 15];
    private @Nullable NativeStorage storage;
    private int vertexCount;
    private int stride;
    private CullMode cull = CullMode.NONE;
    private @Nullable MaskMaterial material;
    private @Nullable Bounds bounds;

    /**
     * Requires: targetBones contains one selection byte per baked bone for this declaration. Only undisplaced geometry
     * can bound the weighted and bloom passes. A missing bound keeps the affected passes full-size.
     */
    public boolean custom(NativeModelState state, byte[] targetBones, CullMode mode, boolean collectUndisplacedBounds) {
        return extract(state, CUSTOM, targetBones, null, collectUndisplacedBounds, mode, null, null, 0);
    }

    /** RGB and intensity per baked bone. Null or an intensity of -1 uses the current skin's default. */
    public boolean bloom(NativeModelState state, @Nullable float[] bloomRgbi) {
        return extract(state, BLOOM, null, bloomRgbi, true, CullMode.AUTO, null, null, 0);
    }

    /** The selection follows custom(). Null multipliers use one on every bone. */
    public boolean distortion(NativeModelState state, byte[] targetBones, CullMode mode,
        @Nullable float[] multipliers) {
        return extract(state, DISTORTION, targetBones, multipliers, false, mode, null, null, 0);
    }

    /** Null material selects only Fresnel shells. Other surfaces require the current skin and its cutoff policy. */
    public boolean surface(NativeModelState state, byte[] targets, CullMode mode, boolean bounds, int argb,
        @Nullable MaskMaterial material) {
        return extract(state, material == null ? SHELL : SURFACE, targets, null, bounds, mode, null, material, argb);
    }

    /**
     * Requires: supply the matrices in {@link NativeRenderer#getMatBuffer} layout, the actual host ARGB tint and cutoff
     * policy within the same body borrow. The frame separately retains the chosen texture.
     */
    public boolean mask(NativeModelState state, NativeBuffer matrices, int argb, MaskMaterial material) {
        return mask(state, matrices, argb, material, false);
    }

    public boolean mask(NativeModelState state, NativeBuffer matrices, int argb, MaskMaterial material,
        boolean contour) {
        return extract(state, MASK, null, null, contour, CullMode.NONE, matrices, material, argb);
    }

    /** Four words in ascending group order, valid only for the current contour extraction. */
    public long groupWord(int i) {
        int at = BATCH_COUNT + 7 + 2 * i;
        return Integer.toUnsignedLong(metadata[at]) | ((long)metadata[at + 1] << 32);
    }

    private boolean extract(NativeModelState state, int kind, @Nullable byte[] targets, @Nullable float[] values,
        boolean collectBounds, CullMode mode, @Nullable NativeBuffer matrices, @Nullable MaskMaterial mask, int argb) {
        reset();
        if (!state.isValid())
            return false;
        if (kind == MASK && (matrices == null || matrices.size() < 57 * Float.BYTES || matrices.ptr() % Float.BYTES != 0
            || mask == null))
            return false;

        try {
            var pointer = state.get();
            long transform = matrices == null ? 0 : matrices.ptr();
            var capacity = storage == null ? 0 : storage.size();
            int result = nExtract(pointer, kind, targets, values, collectBounds, transform,
                NativeRenderer.packColor(argb), storage == null ? 0 : storage.ptr(), capacity, metadata);
            if (result > 0 && result <= UniBuffer.MAX_SIZE) {
                // Only growth needs another crossing. The synchronous borrow keeps the same publication and inputs.
                var replacement =
                    NativeBuffer.allocate(Math.max(result, Math.min(UniBuffer.MAX_SIZE, capacity + capacity / 2)));
                if (storage != null)
                    storage.close();
                storage = replacement;
                result = nExtract(pointer, kind, targets, values, collectBounds, transform,
                    NativeRenderer.packColor(argb), storage.ptr(), storage.size(), metadata);
            }
            if (result != 0)
                return false;

            int count = 0;
            for (int i = 0; i < BATCH_COUNT; i++)
                count = Math.addExact(count, metadata[i]);
            int bytes = kind == BLOOM || kind == DISTORTION ? 56 : 40;
            if ((long)count * bytes > (storage == null ? 0 : storage.size()))
                return false;
            if (metadata[BATCH_COUNT] != 0)
                bounds = new Bounds(component(0), component(1), component(2), component(3), component(4), component(5));
            vertexCount = count;
            stride = bytes;
            cull = mode;
            material = mask;
            return true;
        } finally {
            Reference.reachabilityFence(state);
            Reference.reachabilityFence(matrices);
            Reference.reachabilityFence(storage);
        }
    }

    private float component(int index) {
        return Float.intBitsToFloat(metadata[BATCH_COUNT + 1 + index]);
    }

    /** Borrowed packed vertices, without unused allocation capacity or host padding. */
    @Borrowed
    public NativeBuffer vertices() {
        return vertexCount == 0 ? EMPTY : storage.slice(0, vertexCount * stride);
    }

    public int vertexCount() {
        return vertexCount;
    }

    public int vertexCount(Batch batch) {
        return vertexCount == 0 ? 0 : metadata[batch.ordinal()];
    }

    public int stride() {
        return stride;
    }

    /** Masks already passed CPU culling. Slot-one faces defer culling to the displaced triangles. */
    public CullMode cull(Batch batch) {
        if (cull != CullMode.AUTO)
            return cull;
        return switch (batch) {
            case CUTOUT, TRANSLUCENT_CULLING, EXTRA_CULLING -> CullMode.BACK;
            default -> CullMode.NONE;
        };
    }

    public @Nullable Bounds bounds() {
        return bounds;
    }

    public @Nullable MaskMaterial maskMaterial() {
        return material;
    }

    private void reset() {
        vertexCount = 0;
        stride = 0;
        cull = CullMode.NONE;
        material = null;
        bounds = null;
    }

    /** Ends the result borrow. A much smaller successor must not retain a previous model's peak allocation. */
    public void recycle() {
        if (storage != null && (long)vertexCount * stride * 2 < storage.size())
            close();
        else
            reset();
    }

    @Override
    public void close() {
        reset();
        if (storage != null) {
            storage.close();
            storage = null;
        }
    }

    /** Zero publishes counts and optional bounds, positive requests capacity in bytes, negative rejects the slice. */
    private static native int nExtract(long state, int kind, @Nullable byte[] targets, @Nullable float[] values,
        boolean collectBounds, long matrices, int color, long destination, int capacity, int[] metadata);
}
