package com.elfmcys.ysm.natives.render;

import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.natives.NativeObject;
import com.elfmcys.ysm.natives.buffer.BufferArgument;
import com.elfmcys.ysm.proto.baked.physics.CompiledPhysicsSpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.util.ProtoUtil;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.ref.Reference;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;
import org.jetbrains.annotations.Nullable;

/**
 * A read-only [physics binding](docs/architecture/native-runtime/overview.md#视觉物理资产与实体世界).
 * Preparation owns either a directly usable asset or a template. Borrowers exclude close through the preparation pin.
 */
public abstract sealed class NativePhysicsBinding extends NativeObject permits NativePhysicsAsset, NativePhysicsTemplate {
    // Resolved assets share the slot map and reset output with their template.
    record Metadata(BonePhysicsDelta identity, int bodies, int joints, int distances,
        @Nullable PhysicsModelProto definition, @Nullable String[] boneNames) {
    }

    final Metadata metadata;

    NativePhysicsBinding(State state, Metadata metadata) {
        super(state);
        this.metadata = metadata;
    }

    /** The caller transfers the baked names in the same order used to compile the admitted definition. */
    public static NativePhysicsBinding create(CompiledPhysicsSpecProto spec, PhysicsModelProto definition,
        String[] boneNames) {
        try (var compiled = ProtoUtil.serializeToNative(spec)) {
            return create(compiled, spec.dynamicBoneCount(), definition.rigidBodies().size(), definition.joints().size(),
                definition.distanceJoints().size(), spec.slots().size(), spec.initialSlots().size(), definition, boneNames);
        } catch (IOException error) {
            throw new UncheckedIOException(error);
        }
    }

    static NativePhysicsBinding create(UniBuffer compiled, int dynamicBoneCount, int bodyCount, int jointCount,
        int distanceJointCount, int parameterCount, int initialCount, @Nullable PhysicsModelProto definition,
        @Nullable String[] boneNames) {
        var identity = new BonePhysicsDelta(new short[dynamicBoneCount]);
        for (int i = 6; i < identity.values.length; i += BonePhysicsDelta.STRIDE)
            identity.values[i] = 1;
        var metadata = new Metadata(identity, bodyCount, jointCount, distanceJointCount, definition, boneNames);
        Function<State, NativePhysicsBinding> factory = initialCount == 0 ? state -> new NativePhysicsAsset(state, metadata)
            : state -> new NativePhysicsTemplate(state, metadata);
        try {
            var input = BufferArgument.packInput(compiled);
            var detail = new byte[1][];
            long ptr = nCreate(input.obj(), input.flags(), identity.indices, boneNames == null ? -1 : boneNames.length,
                bodyCount, jointCount, distanceJointCount, parameterCount, initialCount, detail);
            if (ptr == 0) {
                var reason = detail[0] == null ? "" : ": " + new String(detail[0], StandardCharsets.UTF_8);
                throw new IllegalStateException("Failed to create physics binding" + reason);
            }
            return adopt(ptr, factory);
        } finally {
            Reference.reachabilityFence(compiled);
        }
    }

    public @Nullable PhysicsModelProto debugDefinition() {
        return metadata.definition;
    }

    public int boneCount() {
        return metadata.boneNames == null ? 0 : metadata.boneNames.length;
    }

    public @Nullable String boneName(int slot) {
        return slot >= 0 && slot < boneCount() ? metadata.boneNames[slot] : null;
    }

    /** Detaches the static index tables on request, including before the first resolution or world creation. */
    public Layout readLayout() {
        var layout = new Layout(boneCount(), metadata.bodies, metadata.joints, metadata.identity.indices);
        try {
            if (!nLayout(get(), this instanceof NativePhysicsTemplate, layout.parents, layout.pivots, layout.bindings,
                layout.children))
                throw new IllegalStateException("Failed to read physics layout");
            return layout;
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    /** Indices use baked order. A missing parent, unbound body or entity-root reference is -1. */
    public static final class Layout {
        private final int[] parents, bindings, children;
        private final float[] pivots;
        private final short[] slots;

        private Layout(int bones, int bodies, int joints, short[] slots) {
            parents = new int[bones];
            pivots = new float[3 * bones];
            bindings = new int[2 * bodies];
            children = new int[joints];
            this.slots = slots;
        }

        public int parent(int bone) {
            return parents[bone];
        }

        /** Mirrored geometry pivot in metres, before the hierarchy applies any rotation. */
        public PhysicsDebugSnapshot.Vec3 pivot(int bone) {
            int p = bone * 3;
            return new PhysicsDebugSnapshot.Vec3(pivots[p], pivots[p + 1], pivots[p + 2]);
        }

        public int bodyBone(int body) {
            return bindings[2 * body];
        }

        public int immobileReferenceBone(int body) {
            return bindings[2 * body + 1];
        }

        /** The uniquely constrained child body, or -1 for auxiliary joints. */
        public int hardLimitChild(int joint) {
            return children[joint];
        }

        public int slotCount() {
            return slots.length;
        }

        public int boneIndex(int slot) {
            return Short.toUnsignedInt(slots[slot]);
        }
    }

    private static native long nCreate(Object source, long flags, short[] indices, int boneCount, int bodyCount,
        int jointCount, int distanceJointCount, int parameterCount, int initialCount, byte[][] detail);

    private static native boolean nLayout(long handle, boolean template, int[] parents, float[] pivots, int[] bindings,
        int[] children);
}
