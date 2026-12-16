package com.elfmcys.ysm.natives.render;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.ArrayStorage;
import com.elfmcys.ysm.proto.baked.physics.CompiledPhysicsSpecProto;
import java.io.IOException;

public final class PhysicsFixtures {
    private PhysicsFixtures() {}

    static ArrayStorage goldenInput() throws IOException {
        try (var resource = PhysicsFixtures.class.getResourceAsStream("/format/physics-spec-v1.bin")) {
            return ArrayBuffer.move(resource.readAllBytes());
        }
    }

    public static NativePhysicsAsset asset() throws IOException {
        try (var input = goldenInput()) {
            return NativePhysicsAsset.create(input, 1, 3, 2, 1, 0);
        }
    }

    public static NativePhysicsAsset asset(CompiledPhysicsSpecProto spec) {
        try (var input = ArrayBuffer.move(spec.toByteArray())) {
            return NativePhysicsAsset.create(input, spec.dynamicBoneCount(), spec.bodies().size(), spec.joints().size(),
                spec.distanceJoints().size(), spec.slots().size());
        }
    }

    public static float[] identityPose() {
        var pose = new float[28];
        for (int i : new int[] {6, 7, 8, 20, 21, 22})
            pose[i] = 1;
        return pose;
    }
}
