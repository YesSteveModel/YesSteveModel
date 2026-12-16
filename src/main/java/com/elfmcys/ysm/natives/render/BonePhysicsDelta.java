package com.elfmcys.ysm.natives.render;

import java.util.Objects;

/** Read-only parent-local translations (metres) and xyzw rotations. Lifetime follows the producing sample. */
public final class BonePhysicsDelta {
    static final int STRIDE = 7;
    final short[] indices;
    final float[] values;

    // The asset owns the immutable slot map. JNI fills the values only outside an extraction borrow.
    BonePhysicsDelta(short[] indices) {
        this.indices = indices;
        values = new float[indices.length * STRIDE];
    }

    public int size() {
        return indices.length;
    }

    public int boneIndex(int slot) {
        return Short.toUnsignedInt(indices[slot]);
    }

    public float component(int slot, int field) {
        return values[Objects.checkIndex(slot, size()) * STRIDE + Objects.checkIndex(field, STRIDE)];
    }
}
