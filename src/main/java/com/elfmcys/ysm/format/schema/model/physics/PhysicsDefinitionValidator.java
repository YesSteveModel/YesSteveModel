package com.elfmcys.ysm.format.schema.model.physics;

import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsAxisDampingProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsDistanceJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsMode;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsObject;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuatProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsRigidBodyProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import org.jetbrains.annotations.Nullable;
import org.joml.Vector3d;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsObject.*;
import static com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity.*;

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
    private static final float PI = (float)Math.PI;

    private PhysicsDefinitionValidator() {}

    public record Result(PhysicsModelProto definition, List<MissingAnchor> unanchoredMode2Bodies) {
    }

    /** The nearest ancestor with a body, or -1. Mirroring is tested only on otherwise eligible parent joints. */
    public record MissingAnchor(int bodyIndex, int ancestorBone, boolean mirroredX) {
    }

    /** Expanded indices let the raw importer locate the declarations without retaining them in the asset. */
    public static final class BodyFailure extends IOException {
        private final int bodyIndex;
        private final int conflictingBodyIndex;

        private BodyFailure(int index, int conflict, IOException cause) {
            super("Invalid physics rigid_bodies[" + index + "]: " + cause.getMessage(), cause);
            bodyIndex = index;
            conflictingBodyIndex = conflict;
        }

        public int bodyIndex() {
            return bodyIndex;
        }

        /** The dynamic writer that invalidated this binding, or -1 for an error local to this body. */
        public int conflictingBodyIndex() {
            return conflictingBodyIndex;
        }
    }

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
        var targets = collectTargets(definition);
        if (definition.hasGravity() || !targets.isEmpty()) {
            var gravity = definition.gravityUnsafe();
            var fields = new Fields(targets, MODEL, -1);
            double x = fields.gravity(gravity == null ? null : gravity.xUnsafe(), 0, gravity == null);
            double y = fields.gravity(gravity == null ? null : gravity.yUnsafe(), 1, gravity == null);
            double z = fields.gravity(gravity == null ? null : gravity.zUnsafe(), 2, gravity == null);
            require(x * x + y * y + z * z <= MAX_GRAVITY_SQUARED, "gravity magnitude exceeds 100 m/s²");
        }

        var bindings = new BodyBinding[bodies.size()];
        var boneHasBody = new boolean[pose.size()];
        var dynamicWriter = new int[pose.size()];
        Arrays.fill(dynamicWriter, -1);
        ObjectArrayList<PhysicsRigidBodyProto> normalizedBodies = null;
        for (int index = 0; index < bodies.size(); index++) {
            var body = bodies.get(index);
            int conflict = -1;
            try {
                var binding = validateBody(body, pose, new Fields(targets, BODY, index));
                bindings[index] = binding;
                int bone = binding.bone();
                if (bone >= 0) {
                    boneHasBody[bone] = true;
                    if (binding.dynamic()) {
                        conflict = dynamicWriter[bone];
                        require(conflict < 0, "multiple dynamic bodies write the same bone");
                        dynamicWriter[bone] = index;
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
                throw new BodyFailure(index, conflict, failure);
            }
        }

        var ancestorWithBody = new int[pose.size()];
        for (int bone : pose.preorder()) {
            int parent = pose.bone(bone).parentIndex();
            if (dynamicWriter[bone] < 0 && parent >= 0)
                dynamicWriter[bone] = dynamicWriter[parent];
            ancestorWithBody[bone] = parent < 0 || boneHasBody[parent] ? parent : ancestorWithBody[parent];
        }
        for (int index = 0; index < bindings.length; index++) {
            var binding = bindings[index];
            if (!binding.dynamic() && dynamicWriter[binding.bone()] >= 0) {
                throw new BodyFailure(index, dynamicWriter[binding.bone()],
                    new IOException("Mode 0 bone must be purely animated"));
            }
            if (binding.immobileRef() >= 0 && dynamicWriter[binding.immobileRef()] >= 0) {
                throw new BodyFailure(index, dynamicWriter[binding.immobileRef()],
                    new IOException("immobile_ref_bone must be purely animated"));
            }
        }

        var anchors = new ParentAnchor[bindings.length];
        Arrays.fill(anchors, ParentAnchor.MISSING);
        ObjectArrayList<PhysicsJointProto> normalizedJoints = null;
        for (int index = 0; index < joints.size(); index++) {
            var joint = joints.get(index);
            try {
                var rotation =
                    validateJoint(joint, bindings, pose, ancestorWithBody, anchors, new Fields(targets, JOINT, index));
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
                validateDistanceJoint(distanceJoints.get(index), bindings, new Fields(targets, DISTANCE, index));
            } catch (IOException failure) {
                throw itemFailure("distance_joints", index, failure);
            }
        }

        if (!targets.isEmpty())
            throw new IOException("invalid physics target " + targets.iterator().next());
        var unanchored = new ArrayList<MissingAnchor>();
        for (int index = 0; index < bindings.length; index++) {
            if (bindings[index].mode() == PhysicsMode.MODE_2_PHYSICS_BONE && anchors[index] != ParentAnchor.VALID) {
                unanchored.add(new MissingAnchor(index, ancestorWithBody[bindings[index].bone()],
                    anchors[index] == ParentAnchor.MIRRORED_X));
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

    private static BodyBinding validateBody(PhysicsRigidBodyProto body, PhysicsBindPose pose, Fields fields)
        throws IOException {
        var mode = body.modeUnsafe();
        require(mode != null && mode != PhysicsMode.UNRECOGNIZED, "invalid or missing mode");
        int bone = resolveBone(pose, body.boneUnsafe(), "bone");
        require(bone >= 0 || mode == PhysicsMode.MODE_1_PHYSICS, "mode requires a bound bone");
        int reference = resolveBone(pose, body.immobileRefBoneUnsafe(), "immobile_ref_bone");

        boolean dynamic = mode != PhysicsMode.MODE_0_BONE;
        require(body.hasShape(), "missing shape");
        boolean material = body.shapeCase() != PhysicsRigidBodyProto.ShapeCase.NONE;
        switch (body.shapeCase()) {
            case NONE -> require(!dynamic, "NONE shape requires Mode 0");
            case SPHERE -> fields.positive(RADIUS, body.sphere().radiusUnsafe(), "sphere.radius");
            case BOX -> {
                var extents = body.box().halfExtents();
                fields.extent(0, extents.xUnsafe());
                fields.extent(1, extents.yUnsafe());
                fields.extent(2, extents.zUnsafe());
            }
            case CAPSULE -> {
                var capsule = body.capsule();
                fields.positive(RADIUS, capsule.radiusUnsafe(), "capsule.radius");
                if (!fields.take(HALF_HEIGHT, capsule.hasHalfHeight()))
                    nonnegative(capsule.halfHeightUnsafe(), "capsule.half_height");
            }
        }
        if (body.hasAdditionalInertia()) {
            require(boundRoundBody(body), "additional_inertia requires a bound dynamic sphere or capsule");
            nonnegative(body.additionalInertiaUnsafe(), "additional_inertia");
        }
        var position = body.localPosition();
        if (!dynamic && material) {
            fields.position(0, position.xUnsafe(), "local_position.x");
            fields.position(1, position.yUnsafe(), "local_position.y");
            fields.position(2, position.zUnsafe(), "local_position.z");
        } else {
            readVector(position, "local_position");
        }
        unsignedRange(body.collisionGroupUnsafe(), 15, "collision_group");
        unsignedRange(body.nonCollisionMaskUnsafe(), 0xffff, "non_collision_mask");
        if (body.hasNonCollisionSet()) {
            unsignedRange(body.nonCollisionSetUnsafe(), 0xffff, "non_collision_set");
        }
        if (dynamic)
            fields.positive(MASS, body.massUnsafe(), "mass");
        else if (body.hasMass())
            finite(body.massUnsafe(), "mass");
        fields.take(ACTIVE, body.hasActive());
        if (!dynamic || !fields.take(LINEAR_DAMPING, body.hasLinearDamping()))
            unitInterval(body.linearDampingUnsafe(), false, "linear_damping");
        if (!dynamic || !fields.take(ANGULAR_DAMPING, body.hasAngularDamping()))
            unitInterval(body.angularDampingUnsafe(), false, "angular_damping");
        if (!material || !fields.take(RESTITUTION, body.hasRestitution()))
            unitInterval(body.restitutionUnsafe(), true, "restitution");
        if (!material || !fields.take(FRICTION, body.hasFriction()))
            nonnegative(body.frictionUnsafe(), "friction");
        if (dynamic) {
            fields.take(GRAVITY_SCALE, body.hasGravityScale());
            fields.take(GRAVITY_FALLOFF, body.hasGravityFalloff());
            fields.take(IMMOBILE, body.hasImmobile());
        }
        finite(body.gravityScale().orElse(1f), "gravity_scale");
        unitInterval(body.gravityFalloff().orElse(0f), true, "gravity_falloff");
        unitInterval(body.immobile().orElse(0f), true, "immobile");
        return new BodyBinding(mode, bone, reference);
    }

    private static boolean boundRoundBody(PhysicsRigidBodyProto body) {
        return body.hasBone()
            && (body.modeUnsafe() == PhysicsMode.MODE_1_PHYSICS || body.modeUnsafe() == PhysicsMode.MODE_2_PHYSICS_BONE)
            && (body.hasSphere() || body.hasCapsule());
    }

    private static PhysicsQuatProto validateJoint(PhysicsJointProto joint, BodyBinding[] bindings, PhysicsBindPose pose,
        int[] ancestorWithBody, ParentAnchor[] anchors, Fields fields) throws IOException {
        int bodyA = unsignedRange(joint.bodyAUnsafe(), bindings.length - 1, "body_a");
        int bodyB = unsignedRange(joint.bodyBUnsafe(), bindings.length - 1, "body_b");
        require(bodyA != bodyB && (bindings[bodyA].dynamic() || bindings[bodyB].dynamic()),
            "joint must connect distinct bodies with a dynamic endpoint");
        fields.take(ACTIVE, joint.hasActive());
        boolean dynamicPose = fields.take(TARGET_POSE, joint.hasTargetPose());
        var targetPose = joint.targetPoseUnsafe();
        require(targetPose != PhysicsTargetPose.UNRECOGNIZED, "unknown target_pose");
        boolean animationTarget = dynamicPose || targetPose == PhysicsTargetPose.ANIMATION;
        require(!animationTarget || (bindings[bodyA].bone() >= 0 && bindings[bodyB].bone() >= 0),
            "ANIMATION target requires two bound bones");

        var anchor = readVector(joint.anchorPosition(), "anchor_position");
        var rotation = normalize(joint.anchorRotation(), "anchor_rotation");
        var minimum = readVector(joint.translationLimitMin(), "translation_limit_min");
        var maximum = readVector(joint.translationLimitMax(), "translation_limit_max");
        require(minimum.x <= maximum.x && minimum.y <= maximum.y && minimum.z <= maximum.z,
            "translation limit minimum exceeds maximum");
        boolean locked = minimum.lengthSquared() == 0 && maximum.lengthSquared() == 0;
        var limitPose = joint.limitPoseUnsafe();
        require(limitPose != PhysicsTargetPose.UNRECOGNIZED, "unknown limit_pose");
        if (limitPose == PhysicsTargetPose.ANIMATION) {
            require(locked, "ANIMATION limit_pose requires zero translation limits");
            require(animationTarget, "ANIMATION limit_pose requires an animation or dynamic target_pose");
        }
        validateRotationLimit(joint, fields);
        validateSpring(joint, fields);

        if (locked) {
            anchors[bodyA] = anchors[bodyA].consider(bindings[bodyA], bindings[bodyB], anchor, pose, ancestorWithBody);
            anchors[bodyB] = anchors[bodyB].consider(bindings[bodyB], bindings[bodyA], anchor, pose, ancestorWithBody);
        }
        return rotation;
    }

    private static void validateDistanceJoint(PhysicsDistanceJointProto joint, BodyBinding[] bindings, Fields fields)
        throws IOException {
        int bodyA = unsignedRange(joint.bodyAUnsafe(), bindings.length - 1, "body_a");
        int bodyB = unsignedRange(joint.bodyBUnsafe(), bindings.length - 1, "body_b");
        require(bodyA != bodyB && (bindings[bodyA].dynamic() || bindings[bodyB].dynamic()),
            "distance joint must connect distinct bodies with a dynamic endpoint");
        readVector(joint.anchorA(), "anchor_a");
        readVector(joint.anchorB(), "anchor_b");
        fields.take(ACTIVE, joint.hasActive());
        boolean minDynamic = fields.take(MIN_DISTANCE, joint.hasMinDistance());
        boolean maxDynamic = fields.take(MAX_DISTANCE, joint.hasMaxDistance());
        if (!minDynamic)
            nonnegative(joint.minDistanceUnsafe(), "min_distance");
        if (!maxDynamic)
            nonnegative(joint.maxDistanceUnsafe(), "max_distance");
        require(minDynamic || maxDynamic || joint.minDistanceUnsafe() <= joint.maxDistanceUnsafe(),
            "distance limit requires 0 <= min_distance <= max_distance");
        switch (joint.springCase()) {
            case NONE -> {
            }
            case STIFFNESS -> {
                var spring = joint.stiffness();
                if (!fields.take(STIFFNESS, spring.hasStiffness()))
                    require(finite(spring.stiffnessUnsafe(), "stiffness") > 0, "stiffness must be positive");
                if (!fields.take(DAMPING, spring.hasDamping()))
                    nonnegative(spring.dampingUnsafe(), "damping");
            }
            case FREQUENCY -> {
                var spring = joint.frequency();
                if (!fields.take(FREQUENCY_HZ, spring.hasFrequencyHz()))
                    require(finite(spring.frequencyHzUnsafe(), "frequency_hz") > 0, "frequency_hz must be positive");
                if (!fields.take(DAMPING_RATIO, spring.hasDampingRatio()))
                    nonnegative(spring.dampingRatioUnsafe(), "damping_ratio");
            }
        }
    }

    private enum ParentAnchor {
        MISSING, MIRRORED_X, VALID;

        ParentAnchor consider(BodyBinding child, BodyBinding other, Vector3d anchor, PhysicsBindPose pose,
            int[] ancestorWithBody) {
            if (this == VALID || child.mode() != PhysicsMode.MODE_2_PHYSICS_BONE || other.bone() < 0
                || other.bone() != ancestorWithBody[child.bone()])
                return this;
            var pivot = pose.bone(child.bone()).positionMeters();
            if (pivot.distanceSquared(anchor) <= PARENT_ANCHOR_TOLERANCE_SQUARED)
                return VALID;
            return pivot.distanceSquared(-anchor.x, anchor.y, anchor.z) <= PARENT_ANCHOR_TOLERANCE_SQUARED ? MIRRORED_X
                : this;
        }
    }

    private static void validateRotationLimit(PhysicsJointProto joint, Fields fields) throws IOException {
        switch (joint.rotationLimitCase()) {
            case NONE -> throw new IOException("missing rotation_limit");
            case SWING_TWIST -> {
                var limit = joint.swingTwist();
                fields.angleRange(TWIST_MIN, limit.twistMinUnsafe(), TWIST_MAX, limit.twistMaxUnsafe(), "twist");
                fields.angleRange(SWING_Y_MIN, limit.swingYMinUnsafe(), SWING_Y_MAX, limit.swingYMaxUnsafe(),
                    "swing_y");
                fields.angleRange(SWING_Z_MIN, limit.swingZMinUnsafe(), SWING_Z_MAX, limit.swingZMaxUnsafe(),
                    "swing_z");
            }
            case CONE -> {
                var limit = joint.cone();
                fields.angleRange(TWIST_MIN, limit.twistMinUnsafe(), TWIST_MAX, limit.twistMaxUnsafe(), "twist");
                if (fields.take(CONE_HALF_ANGLE, limit.hasConeHalfAngle()))
                    return;
                float cone = finite(limit.coneHalfAngleUnsafe(), "cone_half_angle");
                require(cone >= 0 && cone <= PI, "cone_half_angle must be in [0, pi]");
            }
        }
    }

    private static void validateSpring(PhysicsJointProto joint, Fields fields) throws IOException {
        switch (joint.springCase()) {
            case NONE -> throw new IOException("missing spring");
            case STIFFNESS -> {
                var spring = joint.stiffness();
                fields.vector(spring.linearStiffness(), LINEAR_STIFFNESS);
                fields.vector(spring.angularStiffness(), ANGULAR_STIFFNESS);
                fields.damping(spring.linearDampingUnsafe(), LINEAR_SPRING_DAMPING);
                fields.damping(spring.angularDampingUnsafe(), ANGULAR_SPRING_DAMPING);
            }
            case FREQUENCY -> {
                var spring = joint.frequency();
                fields.vector(spring.linearFrequencyHz(), LINEAR_FREQUENCY_HZ);
                fields.vector(spring.angularFrequencyHz(), ANGULAR_FREQUENCY_HZ);
                fields.vector(spring.linearDampingRatio(), LINEAR_DAMPING_RATIO);
                fields.vector(spring.angularDampingRatio(), ANGULAR_DAMPING_RATIO);
            }
        }
    }

    private record Slot(PhysicsObject kind, int index, PhysicsQuantity field, int axis) {
    }

    private static Set<Slot> collectTargets(PhysicsModelProto model) throws IOException {
        if (model.sources().isEmpty())
            return Set.of();
        var targets = new HashSet<Slot>();
        for (var source : model.sources()) {
            var quantity = source.quantity();
            require(quantity != QUANTITY_UNSPECIFIED && quantity != PhysicsQuantity.UNRECOGNIZED,
                "invalid physics quantity");
            var program = source.program();
            require(program.format() == 1 && program.hasBytecode() && program.bytecode().hasRemaining(),
                "missing or invalid physics program");
            require(!source.targets().isEmpty(), "empty physics source");
            if (source.hasMaxPullFrequencyHz())
                require(
                    quantity == CHAIN_PULL
                        && PhysicsParameters.validMaxPullFrequencyHz(source.maxPullFrequencyHzUnsafe()),
                    "invalid max_pull_frequency_hz");
            boolean multiplier = source.targets().get(0).hasBase();
            require(quantity != CHAIN_RADIUS || multiplier, "chain radius multiplier requires a base");
            for (var target : source.targets()) {
                require(target.field() == PhysicsParameters.field(quantity), "physics quantity and field mismatch");
                require(target.hasBase() == multiplier, "mixed direct and multiplier targets");
                if (multiplier)
                    require(PhysicsParameters.validBase(quantity, target.baseUnsafe()), "invalid physics curve base");
                require(target.kind() == MODEL ? !target.hasIndex() : target.index().orElse(-1) >= 0,
                    "invalid physics target index");
                if (quantity == CHAIN_RADIUS)
                    require(
                        target.kind() == BODY && target.indexUnsafe() < model.rigidBodies().size()
                            && boundRoundBody(model.rigidBodies().get(target.indexUnsafe())),
                        "chain radius multiplier requires a bound dynamic sphere or capsule");
                require(!target.hasAxis() || target.axisUnsafe() >= 0 && target.axisUnsafe() <= 2,
                    "invalid physics target axis");
                var slot = new Slot(target.kind(), target.index().orElse(-1), target.field(), target.axis().orElse(-1));
                require(targets.add(slot), "duplicate physics target");
            }
        }
        return targets;
    }

    // Only applicable branches claim slots. Any leftover denotes a wrong branch, axis, object or index.
    private record Fields(Set<Slot> pending, PhysicsObject kind, int index) {
        boolean take(PhysicsQuantity field, boolean constant) throws IOException {
            return take(field, -1, constant);
        }

        boolean take(PhysicsQuantity field, int axis, boolean constant) throws IOException {
            if (pending.isEmpty() || !pending.remove(new Slot(kind, index, field, axis)))
                return false;
            require(!constant, "physics target has both constant and program");
            return true;
        }

        void positive(PhysicsQuantity field, @Nullable Float value, String name) throws IOException {
            if (!take(field, value != null))
                require(finite(value, name) > 0, name + " must be positive");
        }

        void extent(int axis, @Nullable Float value) throws IOException {
            if (!take(HALF_EXTENTS, axis, value != null))
                require(finite(value, "box.half_extents") > 0, "box.half_extents must be positive");
        }

        void position(int axis, @Nullable Float value, String name) throws IOException {
            if (!take(LOCAL_POSITION, axis, value != null))
                finite(value, name);
        }

        void angleRange(PhysicsQuantity min, @Nullable Float lower, PhysicsQuantity max, @Nullable Float upper,
            String name) throws IOException {
            if (!take(min, lower != null))
                require(Math.abs(finite(lower, name + "_min")) <= PI, name + "_min is outside [-pi, pi]");
            if (!take(max, upper != null))
                require(Math.abs(finite(upper, name + "_max")) <= PI, name + "_max is outside [-pi, pi]");
            require(lower == null || upper == null || lower <= upper, name + " minimum exceeds maximum");
        }

        float gravity(@Nullable Float value, int axis, boolean defaultVector) throws IOException {
            if (take(GRAVITY, axis, value != null))
                return 0;
            if (defaultVector)
                return axis == 1 ? -9.81f : 0;
            return finite(value, "gravity");
        }

        void vector(PhysicsVec3Proto vector, PhysicsQuantity field) throws IOException {
            axis(field, 0, vector.xUnsafe(), false);
            axis(field, 1, vector.yUnsafe(), false);
            axis(field, 2, vector.zUnsafe(), false);
        }

        void damping(@Nullable PhysicsAxisDampingProto vector, PhysicsQuantity field) throws IOException {
            axis(field, 0, vector == null ? null : vector.xUnsafe(), true);
            axis(field, 1, vector == null ? null : vector.yUnsafe(), true);
            axis(field, 2, vector == null ? null : vector.zUnsafe(), true);
        }

        void axis(PhysicsQuantity field, int axis, @Nullable Float value, boolean optional) throws IOException {
            if (!take(field, axis, value != null) && (!optional || value != null))
                nonnegative(value, field.name().toLowerCase(java.util.Locale.ROOT));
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
        return PhysicsQuatProto.newBuilder().setX((float)(x / norm)).setY((float)(y / norm)).setZ((float)(z / norm))
            .setW((float)(w / norm)).build();
    }

    private static Vector3d readVector(PhysicsVec3Proto source, String field) throws IOException {
        return new Vector3d(finite(source.xUnsafe(), field + ".x"), finite(source.yUnsafe(), field + ".y"),
            finite(source.zUnsafe(), field + ".z"));
    }

    private static void nonnegative(@Nullable Float value, String field) throws IOException {
        require(finite(value, field) >= 0, field + " must be nonnegative");
    }

    private static void unitInterval(@Nullable Float value, boolean includeOne, String field) throws IOException {
        float scalar = finite(value, field);
        require(scalar >= 0 && (includeOne ? scalar <= 1 : scalar < 1), field + " is outside its unit interval");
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
