package com.elfmcys.ysm.natives.render;

import com.elfmcys.ysm.buffer.UniBuffer;

/** A fixed or resolved configuration. Each world acquires its own native reference. */
public final class NativePhysicsAsset extends NativePhysicsBinding {
    NativePhysicsAsset(State state, Metadata metadata) {
        super(state, metadata);
    }

    /** Creates a standalone asset without author names from a complete, fixed private descriptor. */
    static NativePhysicsAsset create(UniBuffer compiled, int dynamicBoneCount, int bodyCount, int jointCount,
        int distanceJointCount, int parameterCount) {
        return (NativePhysicsAsset)NativePhysicsBinding.create(compiled, dynamicBoneCount, bodyCount, jointCount,
            distanceJointCount, parameterCount, 0, null, null);
    }
}
