package com.elfmcys.ysm.format.schema.model.physics;

import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsAxisDampingProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsDistanceJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsMode;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuatProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsRigidBodyProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.joml.Vector3d;
import org.jetbrains.annotations.Nullable;

/** Shared static admission for authored and persisted physics definitions. */
public final class PhysicsDefinitionValidator {
    private static final int MAX_BODIES = 512;
    private static final int MAX_JOINTS = 1024;
    private static final double MAX_GRAVITY_SQUARED = 100.0 * 100.0;
    private static final double MIN_QUATERNION_NORM_SQUARED = 1e-12;
    // Rounding four unit-quaternion components to binary32 can shift the squared norm by 2^-23.
    private static final double UNIT_NORM_SQUARED_TOLERANCE = 1.2e-7;
    private static final double PARENT_ANCHOR_TOLERANCE_SQUARED = 1e-5 * 1e-5;
    // The nearest binary32 value to pi must retain the inclusive endpoint on the wire.
    private static final float PI = (float) Math.PI;

    private PhysicsDefinitionValidator() {
    }

    /** Returns the admitted definition and the body indices whose Mode 2 parent support is absent. */
    public record Result(PhysicsModelProto definition, List<Integer> unanchoredMode2Bodies) {}

    /** Checks the shared budget before raw expansion or admission of a persisted definition. */
    public static void validateCounts(long bodyCount, long jointCount) throws IOException {
        require(bodyCount <= MAX_BODIES, "rigid body count exceeds " + MAX_BODIES);
        require(jointCount <= MAX_JOINTS, "joint count exceeds " + MAX_JOINTS);
    }

    /**
     * Validates the definition against the main geometry's binding pose. Returns the original message when its
     * rotations already have the admitted binary32 representation.
     */
    public static Result validate(PhysicsModelProto definition, PhysicsBindPose pose) throws IOException {
        var bodies = definition.rigidBodies();
        var joints = definition.joints();
        var distanceJoints = definition.distanceJoints();
        validateCounts(bodies.size(), (long)joints.size() + distanceJoints.size());
        if (definition.hasGravity()) {
            var gravity = readVector(definition.gravityUnsafe(), "gravity");
            require(gravity.lengthSquared() <= MAX_GRAVITY_SQUARED, "gravity magnitude exceeds 100 m/s²");
        }

        var bindings = new BodyBinding[bodies.size()];
        var boneHasBody = new boolean[pose.size()];
        var dynamicBone = new boolean[pose.size()];
        ObjectArrayList<PhysicsRigidBodyProto> normalizedBodies = null;
        for (int index = 0; index < bodies.size(); index++) {
            var body = bodies.get(index);
            try {
                var binding = validateBody(body, pose);
                bindings[index] = binding;
                int bone = binding.bone();
                if (bone >= 0) {
                    boneHasBody[bone] = true;
                    if (binding.dynamic()) {
                        require(!dynamicBone[bone], "multiple dynamic bodies write the same bone");
                        dynamicBone[bone] = true;
                    }
                }
                var rotation = normalize(body.localRotation(), "local_rotation");
                if (rotation != body.localRotation()) {
                    if (normalizedBodies == null) {
                        normalizedBodies = new ObjectArrayList<>(bodies);
                    }
                    normalizedBodies.set(index, body.withLocalRotation(rotation));
                }
            } catch (IOException failure) {
                throw itemFailure("rigid_bodies", index, failure);
            }
        }

        var dynamicLineage = new boolean[pose.size()];
        var ancestorWithBody = new int[pose.size()];
        for (int bone : pose.preorder()) {
            int parent = pose.bone(bone).parentIndex();
            dynamicLineage[bone] = dynamicBone[bone] || (parent >= 0 && dynamicLineage[parent]);
            ancestorWithBody[bone] = parent < 0 || boneHasBody[parent] ? parent : ancestorWithBody[parent];
        }
        for (int index = 0; index < bindings.length; index++) {
            var binding = bindings[index];
            if (!binding.dynamic() && dynamicLineage[binding.bone()]) {
                throw itemFailure("rigid_bodies", index, new IOException("Mode 0 bone must be purely animated"));
            }
            if (binding.immobileRef() >= 0 && dynamicLineage[binding.immobileRef()]) {
                throw itemFailure("rigid_bodies", index, new IOException("immobile_ref_bone must be purely animated"));
            }
        }

        var anchored = new boolean[bindings.length];
        ObjectArrayList<PhysicsJointProto> normalizedJoints = null;
        for (int index = 0; index < joints.size(); index++) {
            var joint = joints.get(index);
            try {
                var rotation = validateJoint(joint, bindings, pose, ancestorWithBody, anchored);
                if (rotation != joint.anchorRotation()) {
                    if (normalizedJoints == null) {
                        normalizedJoints = new ObjectArrayList<>(joints);
                    }
                    normalizedJoints.set(index, joint.withAnchorRotation(rotation));
                }
            } catch (IOException failure) {
                throw itemFailure("joints", index, failure);
            }
        }
        for (int index = 0; index < distanceJoints.size(); index++) {
            try {
                validateDistanceJoint(distanceJoints.get(index), bindings);
            } catch (IOException failure) {
                throw itemFailure("distance_joints", index, failure);
            }
        }

        var unanchored = new ArrayList<Integer>();
        for (int index = 0; index < bindings.length; index++) {
            if (bindings[index].mode() == PhysicsMode.MODE_2_PHYSICS_BONE && !anchored[index]) {
                unanchored.add(index);
            }
        }
        if (normalizedBodies != null) {
            definition = definition.withRigidBodies(normalizedBodies);
        }
        if (normalizedJoints != null) {
            definition = definition.withJoints(normalizedJoints);
        }
        return new Result(definition, List.copyOf(unanchored));
    }

    private static BodyBinding validateBody(PhysicsRigidBodyProto body, PhysicsBindPose pose) throws IOException {
        var mode = body.modeUnsafe();
        require(mode != null && mode != PhysicsMode.UNRECOGNIZED, "invalid or missing mode");
        int bone = resolveBone(pose, body.boneUnsafe(), "bone");
        require(bone >= 0 || mode == PhysicsMode.MODE_1_PHYSICS, "mode requires a bound bone");
        int reference = resolveBone(pose, body.immobileRefBoneUnsafe(), "immobile_ref_bone");

        require(body.hasShape(), "missing shape");
        switch (body.shapeCase()) {
            case NONE -> require(mode == PhysicsMode.MODE_0_BONE, "NONE shape requires Mode 0");
            case SPHERE -> require(finite(body.sphere().radiusUnsafe(), "sphere.radius") > 0,
                "sphere.radius must be positive");
            case BOX -> {
                var extents = readVector(body.box().halfExtents(), "box.half_extents");
                require(extents.x > 0 && extents.y > 0 && extents.z > 0, "box.half_extents must be positive");
            }
            case CAPSULE -> {
                var capsule = body.capsule();
                require(finite(capsule.radiusUnsafe(), "capsule.radius") > 0, "capsule.radius must be positive");
                nonnegative(capsule.halfHeightUnsafe(), "capsule.half_height");
            }
        }
        readVector(body.localPosition(), "local_position");
        unsignedRange(body.collisionGroupUnsafe(), 15, "collision_group");
        unsignedRange(body.nonCollisionMaskUnsafe(), 0xffff, "non_collision_mask");
        if (body.hasNonCollisionSet()) {
            unsignedRange(body.nonCollisionSetUnsafe(), 0xffff, "non_collision_set");
        }
        float mass = finite(body.mass().orElse(0f), "mass");
        require(mode == PhysicsMode.MODE_0_BONE || mass > 0, "dynamic mass must be present and positive");
        unitInterval(body.linearDampingUnsafe(), false, "linear_damping");
        unitInterval(body.angularDampingUnsafe(), false, "angular_damping");
        unitInterval(body.restitutionUnsafe(), true, "restitution");
        nonnegative(body.frictionUnsafe(), "friction");
        finite(body.gravityScale().orElse(1f), "gravity_scale");
        unitInterval(body.gravityFalloff().orElse(0f), true, "gravity_falloff");
        unitInterval(body.immobile().orElse(0f), true, "immobile");
        return new BodyBinding(mode, bone, reference);
    }

    private static PhysicsQuatProto validateJoint(PhysicsJointProto joint, BodyBinding[] bindings, PhysicsBindPose pose,
        int[] ancestorWithBody, boolean[] anchored) throws IOException {
        int bodyA = unsignedRange(joint.bodyAUnsafe(), bindings.length - 1, "body_a");
        int bodyB = unsignedRange(joint.bodyBUnsafe(), bindings.length - 1, "body_b");
        require(bodyA != bodyB && (bindings[bodyA].dynamic() || bindings[bodyB].dynamic()),
            "joint must connect distinct bodies with a dynamic endpoint");
        var targetPose = joint.targetPoseUnsafe();
        require(targetPose != PhysicsTargetPose.UNRECOGNIZED, "unknown target_pose");
        require(targetPose != PhysicsTargetPose.ANIMATION
            || (bindings[bodyA].bone() >= 0 && bindings[bodyB].bone() >= 0),
            "ANIMATION target requires two bound bones");

        var anchor = readVector(joint.anchorPosition(), "anchor_position");
        var rotation = normalize(joint.anchorRotation(), "anchor_rotation");
        var minimum = readVector(joint.translationLimitMin(), "translation_limit_min");
        var maximum = readVector(joint.translationLimitMax(), "translation_limit_max");
        require(minimum.x <= maximum.x && minimum.y <= maximum.y && minimum.z <= maximum.z,
            "translation limit minimum exceeds maximum");
        validateRotationLimit(joint);
        validateSpring(joint);

        if (minimum.lengthSquared() == 0 && maximum.lengthSquared() == 0) {
            if (isParentAnchor(bindings[bodyA], bindings[bodyB], anchor, pose, ancestorWithBody)) {
                anchored[bodyA] = true;
            }
            if (isParentAnchor(bindings[bodyB], bindings[bodyA], anchor, pose, ancestorWithBody)) {
                anchored[bodyB] = true;
            }
        }
        return rotation;
    }

    private static void validateDistanceJoint(PhysicsDistanceJointProto joint, BodyBinding[] bindings)
        throws IOException {
        int bodyA = unsignedRange(joint.bodyAUnsafe(), bindings.length - 1, "body_a");
        int bodyB = unsignedRange(joint.bodyBUnsafe(), bindings.length - 1, "body_b");
        require(bodyA != bodyB && (bindings[bodyA].dynamic() || bindings[bodyB].dynamic()),
            "distance joint must connect distinct bodies with a dynamic endpoint");
        readVector(joint.anchorA(), "anchor_a");
        readVector(joint.anchorB(), "anchor_b");
        float minDistance = finite(joint.minDistanceUnsafe(), "min_distance");
        float maxDistance = finite(joint.maxDistanceUnsafe(), "max_distance");
        require(minDistance >= 0 && minDistance <= maxDistance,
            "distance limit requires 0 <= min_distance <= max_distance");
        switch (joint.springCase()) {
            case NONE -> {}
            case STIFFNESS -> {
                var spring = joint.stiffness();
                require(finite(spring.stiffnessUnsafe(), "stiffness") > 0, "stiffness must be positive");
                nonnegative(spring.dampingUnsafe(), "damping");
            }
            case FREQUENCY -> {
                var spring = joint.frequency();
                require(finite(spring.frequencyHzUnsafe(), "frequency_hz") > 0, "frequency_hz must be positive");
                nonnegative(spring.dampingRatioUnsafe(), "damping_ratio");
            }
        }
    }

    private static boolean isParentAnchor(BodyBinding child, BodyBinding other, Vector3d anchor,
        PhysicsBindPose pose, int[] ancestorWithBody) {
        return child.mode() == PhysicsMode.MODE_2_PHYSICS_BONE && other.bone() >= 0
            && other.bone() == ancestorWithBody[child.bone()]
            && anchor.distanceSquared(pose.bone(child.bone()).positionMeters()) <= PARENT_ANCHOR_TOLERANCE_SQUARED;
    }

    private static void validateRotationLimit(PhysicsJointProto joint) throws IOException {
        switch (joint.rotationLimitCase()) {
            case NONE -> throw new IOException("missing rotation_limit");
            case SWING_TWIST -> {
                var limit = joint.swingTwist();
                angleRange(limit.twistMinUnsafe(), limit.twistMaxUnsafe(), "twist");
                angleRange(limit.swingYMinUnsafe(), limit.swingYMaxUnsafe(), "swing_y");
                angleRange(limit.swingZMinUnsafe(), limit.swingZMaxUnsafe(), "swing_z");
            }
            case CONE -> {
                var limit = joint.cone();
                angleRange(limit.twistMinUnsafe(), limit.twistMaxUnsafe(), "twist");
                float cone = finite(limit.coneHalfAngleUnsafe(), "cone_half_angle");
                require(cone >= 0 && cone <= PI, "cone_half_angle must be in [0, pi]");
            }
        }
    }

    private static void validateSpring(PhysicsJointProto joint) throws IOException {
        switch (joint.springCase()) {
            case NONE -> throw new IOException("missing spring");
            case STIFFNESS -> {
                var spring = joint.stiffness();
                nonnegativeVector(spring.linearStiffness(), "linear_stiffness");
                nonnegativeVector(spring.angularStiffness(), "angular_stiffness");
                validateAxisDamping(spring.linearDampingUnsafe(), "linear_damping");
                validateAxisDamping(spring.angularDampingUnsafe(), "angular_damping");
            }
            case FREQUENCY -> {
                var spring = joint.frequency();
                nonnegativeVector(spring.linearFrequencyHz(), "linear_frequency_hz");
                nonnegativeVector(spring.angularFrequencyHz(), "angular_frequency_hz");
                nonnegativeVector(spring.linearDampingRatio(), "linear_damping_ratio");
                nonnegativeVector(spring.angularDampingRatio(), "angular_damping_ratio");
            }
        }
    }

    private static void validateAxisDamping(@Nullable PhysicsAxisDampingProto damping, String field)
        throws IOException {
        if (damping != null) {
            nonnegative(damping.x().orElse(0f), field + ".x");
            nonnegative(damping.y().orElse(0f), field + ".y");
            nonnegative(damping.z().orElse(0f), field + ".z");
        }
    }

    private static PhysicsQuatProto normalize(PhysicsQuatProto source, String field) throws IOException {
        double x = finite(source.xUnsafe(), field + ".x");
        double y = finite(source.yUnsafe(), field + ".y");
        double z = finite(source.zUnsafe(), field + ".z");
        double w = finite(source.wUnsafe(), field + ".w");
        double normSquared = x * x + y * y + z * z + w * w;
        require(normSquared > MIN_QUATERNION_NORM_SQUARED, "degenerate " + field);
        if (Math.abs(normSquared - 1.0) <= UNIT_NORM_SQUARED_TOLERANCE) {
            return source;
        }
        double norm = Math.sqrt(normSquared);
        return PhysicsQuatProto.newBuilder().setX((float) (x / norm)).setY((float) (y / norm))
            .setZ((float) (z / norm)).setW((float) (w / norm)).build();
    }

    private static Vector3d readVector(PhysicsVec3Proto source, String field) throws IOException {
        return new Vector3d(finite(source.xUnsafe(), field + ".x"), finite(source.yUnsafe(), field + ".y"),
            finite(source.zUnsafe(), field + ".z"));
    }

    private static void nonnegativeVector(PhysicsVec3Proto source, String field) throws IOException {
        var vector = readVector(source, field);
        require(vector.x >= 0 && vector.y >= 0 && vector.z >= 0, field + " must be nonnegative");
    }

    private static void nonnegative(@Nullable Float value, String field) throws IOException {
        require(finite(value, field) >= 0, field + " must be nonnegative");
    }

    private static void unitInterval(@Nullable Float value, boolean includeOne, String field) throws IOException {
        float scalar = finite(value, field);
        require(scalar >= 0 && (includeOne ? scalar <= 1 : scalar < 1), field + " is outside its unit interval");
    }

    private static void angleRange(@Nullable Float lower, @Nullable Float upper, String field) throws IOException {
        float minimum = finite(lower, field + "_min");
        float maximum = finite(upper, field + "_max");
        require(minimum >= -PI && minimum <= maximum && maximum <= PI, field + " is outside an ordered [-pi, pi]");
    }

    private static float finite(@Nullable Float value, String field) throws IOException {
        require(value != null && Float.isFinite(value), "invalid or missing " + field);
        return value;
    }

    private static int unsignedRange(@Nullable Integer value, int maximum, String field) throws IOException {
        require(value != null && value >= 0 && value <= maximum, "out of range or missing " + field);
        return value;
    }

    private static int resolveBone(PhysicsBindPose pose, @Nullable String name, String field) throws IOException {
        if (name == null) {
            return -1;
        }
        int bone = pose.indexOf(name);
        require(bone >= 0, "unknown " + field + ": " + name);
        return bone;
    }

    private static void require(boolean condition, String message) throws IOException {
        if (!condition) {
            throw new IOException(message);
        }
    }

    private static IOException itemFailure(String items, int index, IOException failure) {
        return new IOException("Invalid physics " + items + "[" + index + "]: " + failure.getMessage(), failure);
    }

    private record BodyBinding(PhysicsMode mode, int bone, int immobileRef) {
        boolean dynamic() {
            return mode != PhysicsMode.MODE_0_BONE;
        }
    }
}
