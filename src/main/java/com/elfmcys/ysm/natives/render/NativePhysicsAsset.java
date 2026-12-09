package com.elfmcys.ysm.natives.render;

import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.natives.NativeObject;
import com.elfmcys.ysm.natives.buffer.BufferArgument;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import org.jetbrains.annotations.Nullable;

import java.lang.ref.Reference;
import java.util.function.Function;

/** Owns the immutable physics backing shared by compatible textures. Worlds acquire their own native reference. */
public final class NativePhysicsAsset extends NativeObject {
    final BonePhysicsDelta identity;
    final int bodyCount;
    final int jointCount;
    final int distanceJointCount;
    final @Nullable String[] boneNames;
    private final @Nullable PhysicsModelProto definition;

    private NativePhysicsAsset(State state, short[] indices, int bodyCount, int jointCount, int distanceJointCount,
        @Nullable PhysicsModelProto definition, @Nullable String[] boneNames) {
        super(state);
        this.bodyCount = bodyCount;
        this.jointCount = jointCount;
        this.distanceJointCount = distanceJointCount;
        this.definition = definition;
        this.boneNames = boneNames;
        identity = new BonePhysicsDelta(indices);
        for (int i = 6; i < identity.values.length; i += BonePhysicsDelta.STRIDE) {
            identity.values[i] = 1;
        }
    }

    /** The admitted definition remains immutable and shares the lifetime of its compiled backing. */
    public static NativePhysicsAsset create(UniBuffer compiled, int dynamicBoneCount, PhysicsModelProto definition) {
        return create(compiled, dynamicBoneCount, definition, null);
    }

    public static NativePhysicsAsset create(UniBuffer compiled, int dynamicBoneCount, PhysicsModelProto definition,
        @Nullable String[] boneNames) {
        return create(compiled, dynamicBoneCount, definition.rigidBodies().size(), definition.joints().size(),
            definition.distanceJoints().size(), definition, boneNames);
    }

    public @Nullable PhysicsModelProto debugDefinition() {
        return definition;
    }

    public @Nullable String boneName(int slot) {
        return boneNames != null && slot >= 0 && slot < boneNames.length ? boneNames[slot] : null;
    }

    public static NativePhysicsAsset create(UniBuffer compiled, int dynamicBoneCount, int bodyCount, int jointCount) {
        return create(compiled, dynamicBoneCount, bodyCount, jointCount, 0);
    }

    public static NativePhysicsAsset create(UniBuffer compiled, int dynamicBoneCount, int bodyCount, int jointCount,
        int distanceJointCount) {
        return create(compiled, dynamicBoneCount, bodyCount, jointCount, distanceJointCount, null, null);
    }

    private static NativePhysicsAsset create(UniBuffer compiled, int dynamicBoneCount, int bodyCount, int jointCount,
        int distanceJointCount, @Nullable PhysicsModelProto definition, @Nullable String[] boneNames) {
        var indices = new short[dynamicBoneCount];
        Function<State, NativePhysicsAsset> factory = state -> new NativePhysicsAsset(state, indices, bodyCount,
            jointCount, distanceJointCount, definition, boneNames);
        try {
            var input = BufferArgument.packInput(compiled);
            long ptr = nCreate(input.obj(), input.flags(), indices, bodyCount, jointCount, distanceJointCount);
            if (ptr == 0) {
                throw new IllegalStateException("Failed to create physics asset");
            }
            return adopt(ptr, factory);
        } finally {
            Reference.reachabilityFence(compiled);
        }
    }

    private static native long nCreate(Object source, long flags, short[] indices, int bodyCount, int jointCount,
        int distanceJointCount);
}
