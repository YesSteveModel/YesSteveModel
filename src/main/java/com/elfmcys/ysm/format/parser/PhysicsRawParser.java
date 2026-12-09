package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.format.schema.model.physics.PhysicsBindPose;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsDefinitionValidator;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsAxisDampingProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsBoxProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsCapsuleProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsConeLimitProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsDistanceFrequencySpringProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsDistanceJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsDistanceStiffnessSpringProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsFrequencySpringProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsMode;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsNoneProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuatProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsRigidBodyProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSphereProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsStiffnessSpringProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSwingTwistLimitProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import org.joml.Quaterniond;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

final class PhysicsRawParser {
    private static final float PI = (float)Math.PI;

    private PhysicsRawParser() {}

    static PhysicsDefinitionValidator.Result parse(String text, PhysicsBindPose pose) throws IOException {
        Json root;
        try {
            root = new Json(JsonParser.parseString(text), "physics");
        } catch (JsonParseException failure) {
            throw new IOException("Invalid physics JSON", failure);
        }
        root.fields("gravity", "rigid_bodies", "joints", "distance_joints", "colliders", "chains", "chain_links");
        long declaredBodies =
            (long)root.listSize("rigid_bodies") + root.listSize("colliders") + root.listSize("chains");
        long declaredJoints = (long)root.listSize("joints") + root.listSize("distance_joints");
        PhysicsDefinitionValidator.validateCounts(declaredBodies, declaredJoints);

        var result = PhysicsModelProto.newBuilder();
        if (root.has("gravity")) {
            result.setGravity(root.require("gravity").vec3());
        }
        var rawBodies = root.list("rigid_bodies");
        var advancedBodies = new ArrayList<PhysicsRigidBodyProto>(rawBodies.size());
        for (var rawBody : rawBodies) {
            advancedBodies.add(body(rawBody));
        }

        var colliders = root.list("colliders");
        var chainSources = root.list("chains");
        var expandedChains = PhysicsSimpleExpander.expandBodiesAndChains(advancedBodies, pose, colliders, chainSources,
            (int)declaredBodies, (int)declaredJoints);
        var allBodies = expandedChains.bodies();
        for (var b : allBodies) {
            result.addRigidBodies(b);
        }

        var bodyIndexByName = new HashMap<String, Integer>(allBodies.size() * 2);
        var duplicateBodyNames = new HashSet<String>();
        for (int index = 0; index < allBodies.size(); ++index) {
            var b = allBodies.get(index);
            if (b.hasName() && !b.nameUnsafe().isEmpty()) {
                if (bodyIndexByName.putIfAbsent(b.nameUnsafe(), index) != null) {
                    duplicateBodyNames.add(b.nameUnsafe());
                }
            }
        }

        for (var joint : root.list("joints")) {
            result.addJoints(joint(joint, bodyIndexByName, duplicateBodyNames));
        }
        for (var chainJoint : expandedChains.chainJoints()) {
            result.addJoints(chainJoint);
        }
        for (var distanceJoint : root.list("distance_joints")) {
            result.addDistanceJoints(
                distanceJoint(distanceJoint, pose, allBodies, bodyIndexByName, duplicateBodyNames));
        }
        for (var linkJoint : PhysicsSimpleExpander.expandChainLinks(root.list("chain_links"), pose, allBodies,
            expandedChains, bodyIndexByName, duplicateBodyNames)) {
            result.addDistanceJoints(linkJoint);
        }

        var expanded = result.build();
        var admitted = PhysicsDefinitionValidator.validate(expanded, pose);
        for (int index : admitted.unanchoredMode2Bodies()) {
            if (index >= advancedBodies.size() + colliders.size()) {
                throw root.invalid("cannot represent the chain anchor at bone " + expanded.rigidBodies().get(index)
                    .boneUnsafe() + " within the Mode 2 pivot tolerance");
            }
        }
        return admitted;
    }

    private static PhysicsRigidBodyProto body(Json body) throws IOException {
        body.fields("name", "mode", "bone", "shape", "local_position", "local_rotation", "collision_group",
            "non_collision_mask", "non_collision_set", "mass", "linear_damping", "angular_damping", "restitution",
            "friction", "gravity_scale", "gravity_falloff", "immobile", "immobile_ref_bone", "disable_when_hidden");
        var result = PhysicsRigidBodyProto.newBuilder()
            .setMode(body.require("mode").choice(PhysicsMode.class))
            .setLocalPosition(body.has("local_position") ? body.require("local_position").vec3() : vec(0, 0, 0))
            .setLocalRotation(body.has("local_rotation") ? body.require("local_rotation").rotation()
                : quat(new Quaterniond()))
            .setCollisionGroup(body.has("collision_group") ? body.require("collision_group").integer() : 0)
            .setNonCollisionMask(body.has("non_collision_mask") ? body.require("non_collision_mask").integer() : 0)
            .setLinearDamping(body.has("linear_damping") ? body.require("linear_damping").number() : 0f)
            .setAngularDamping(body.has("angular_damping") ? body.require("angular_damping").number() : 0f)
            .setRestitution(body.has("restitution") ? body.require("restitution").number() : 0f)
            .setFriction(body.has("friction") ? body.require("friction").number() : 0.5f);
        shape(result, body.require("shape"), true);
        if (body.has("name")) result.setName(body.require("name").string());
        if (body.has("bone")) result.setBone(body.require("bone").string());
        if (body.has("non_collision_set")) result.setNonCollisionSet(body.require("non_collision_set").integer());
        if (body.has("mass")) result.setMass(body.require("mass").number());
        if (body.has("gravity_scale")) result.setGravityScale(body.require("gravity_scale").number());
        if (body.has("gravity_falloff")) result.setGravityFalloff(body.require("gravity_falloff").number());
        if (body.has("immobile")) result.setImmobile(body.require("immobile").number());
        if (body.has("immobile_ref_bone")) result.setImmobileRefBone(body.require("immobile_ref_bone").string());
        body.optionalBoolean("disable_when_hidden").ifPresent(result::setDisableWhenHidden);
        return result.build();
    }

    static void shape(PhysicsRigidBodyProto.Builder result, Json shape, boolean allowNone) throws IOException {
        switch (shape.require("type").string().toUpperCase(Locale.ROOT)) {
            case "NONE" -> {
                if (!allowNone) throw shape.invalid("expected sphere, box, or capsule");
                shape.fields("type");
                result.setNone(PhysicsNoneProto.newBuilder().build());
            }
            case "SPHERE" -> {
                shape.fields("type", "radius");
                result.setSphere(PhysicsSphereProto.newBuilder().setRadius(shape.require("radius").number()).build());
            }
            case "BOX" -> {
                shape.fields("type", "half_extents");
                result.setBox(PhysicsBoxProto.newBuilder().setHalfExtents(shape.require("half_extents").vec3()).build());
            }
            case "CAPSULE" -> {
                shape.fields("type", "radius", "half_height");
                result.setCapsule(PhysicsCapsuleProto.newBuilder().setRadius(shape.require("radius").number())
                    .setHalfHeight(shape.require("half_height").number()).build());
            }
            default -> throw shape.invalid("unsupported collision shape " + shape.require("type").string());
        }
    }

    private static PhysicsJointProto joint(Json joint, Map<String, Integer> bodyIndexByName,
        Set<String> duplicateBodyNames) throws IOException {
        joint.fields("name", "body_a", "body_b", "anchor_position", "anchor_rotation", "translation_limit_min",
            "translation_limit_max", "rotation_limit", "spring", "target_pose", "disable_collisions");
        var result = PhysicsJointProto.newBuilder()
            .setBodyA(bodyRef(joint.require("body_a"), bodyIndexByName, duplicateBodyNames))
            .setBodyB(bodyRef(joint.require("body_b"), bodyIndexByName, duplicateBodyNames))
            .setAnchorPosition(joint.require("anchor_position").vec3())
            .setAnchorRotation(joint.has("anchor_rotation") ? joint.require("anchor_rotation").rotation()
                : quat(new Quaterniond()))
            .setTranslationLimitMin(joint.has("translation_limit_min") ? joint.require("translation_limit_min").vec3()
                : vec(0, 0, 0))
            .setTranslationLimitMax(joint.has("translation_limit_max") ? joint.require("translation_limit_max").vec3()
                : vec(0, 0, 0));
        var limit = joint.require("rotation_limit");
        switch (limit.require("type").string().toUpperCase(Locale.ROOT)) {
            case "SWING_TWIST" -> {
                limit.fields("type", "twist_min", "twist_max", "swing_y_min", "swing_y_max", "swing_z_min",
                    "swing_z_max");
                result.setSwingTwist(PhysicsSwingTwistLimitProto.newBuilder()
                    .setTwistMin(limit.has("twist_min") ? limit.require("twist_min").radians(-180, 180) : -PI)
                    .setTwistMax(limit.has("twist_max") ? limit.require("twist_max").radians(-180, 180) : PI)
                    .setSwingYMin(limit.has("swing_y_min") ? limit.require("swing_y_min").radians(-180, 180) : -PI)
                    .setSwingYMax(limit.has("swing_y_max") ? limit.require("swing_y_max").radians(-180, 180) : PI)
                    .setSwingZMin(limit.has("swing_z_min") ? limit.require("swing_z_min").radians(-180, 180) : -PI)
                    .setSwingZMax(limit.has("swing_z_max") ? limit.require("swing_z_max").radians(-180, 180) : PI)
                    .build());
            }
            case "CONE" -> {
                limit.fields("type", "twist_min", "twist_max", "cone_half_angle");
                result.setCone(PhysicsConeLimitProto.newBuilder()
                    .setTwistMin(limit.has("twist_min") ? limit.require("twist_min").radians(-180, 180) : -PI)
                    .setTwistMax(limit.has("twist_max") ? limit.require("twist_max").radians(-180, 180) : PI)
                    .setConeHalfAngle(limit.require("cone_half_angle").radians(0, 180)).build());
            }
            default -> throw limit.invalid("expected SWING_TWIST or CONE");
        }
        var spring = joint.require("spring");
        switch (spring.require("type").string().toUpperCase(Locale.ROOT)) {
            case "STIFFNESS" -> {
                spring.fields("type", "linear_stiffness", "angular_stiffness", "linear_damping", "angular_damping");
                var stiffness = PhysicsStiffnessSpringProto.newBuilder()
                    .setLinearStiffness(spring.has("linear_stiffness") ? spring.require("linear_stiffness").vec3()
                        : vec(0, 0, 0))
                    .setAngularStiffness(spring.has("angular_stiffness") ? spring.require("angular_stiffness").vec3()
                        : vec(0, 0, 0));
                if (spring.has("linear_damping")) {
                    stiffness.setLinearDamping(damping(spring.require("linear_damping")));
                }
                if (spring.has("angular_damping")) {
                    stiffness.setAngularDamping(damping(spring.require("angular_damping")));
                }
                result.setStiffness(stiffness.build());
            }
            case "FREQUENCY" -> {
                spring.fields("type", "linear_frequency_hz", "angular_frequency_hz", "linear_damping_ratio",
                    "angular_damping_ratio");
                result.setFrequency(PhysicsFrequencySpringProto.newBuilder()
                    .setLinearFrequencyHz(spring.has("linear_frequency_hz")
                        ? spring.require("linear_frequency_hz").vec3() : vec(0, 0, 0))
                    .setAngularFrequencyHz(spring.has("angular_frequency_hz")
                        ? spring.require("angular_frequency_hz").vec3() : vec(0, 0, 0))
                    .setLinearDampingRatio(spring.has("linear_damping_ratio")
                        ? spring.require("linear_damping_ratio").vec3() : vec(0, 0, 0))
                    .setAngularDampingRatio(spring.has("angular_damping_ratio")
                        ? spring.require("angular_damping_ratio").vec3() : vec(0, 0, 0)).build());
            }
            default -> throw spring.invalid("expected STIFFNESS or FREQUENCY");
        }
        if (joint.has("name")) result.setName(joint.require("name").string());
        if (joint.has("target_pose")) result.setTargetPose(joint.require("target_pose").choice(PhysicsTargetPose.class));
        if (joint.has("disable_collisions")) result.setDisableCollisions(joint.require("disable_collisions").bool());
        return result.build();
    }

    private static PhysicsDistanceJointProto distanceJoint(Json joint, PhysicsBindPose pose,
        List<PhysicsRigidBodyProto> bodies, Map<String, Integer> bodyIndexByName, Set<String> duplicateBodyNames)
        throws IOException {
        joint.fields("name", "body_a", "body_b", "anchor_a", "anchor_b", "min_distance", "max_distance", "spring",
            "disable_collisions");
        int bodyA = bodyRef(joint.require("body_a"), bodyIndexByName, duplicateBodyNames);
        int bodyB = bodyRef(joint.require("body_b"), bodyIndexByName, duplicateBodyNames);
        var anchorA = joint.has("anchor_a") ? joint.require("anchor_a").vec3()
            : defaultAnchor(pose, bodies, bodyA, joint);
        var anchorB = joint.has("anchor_b") ? joint.require("anchor_b").vec3()
            : defaultAnchor(pose, bodies, bodyB, joint);
        float rest = (float)distance(anchorA, anchorB);
        float minDistance = joint.has("min_distance") ? joint.require("min_distance").number() : rest;
        float maxDistance = joint.has("max_distance") ? joint.require("max_distance").number() : rest;
        var result = PhysicsDistanceJointProto.newBuilder()
            .setBodyA(bodyA).setBodyB(bodyB)
            .setAnchorA(anchorA).setAnchorB(anchorB)
            .setMinDistance(minDistance).setMaxDistance(maxDistance);
        if (joint.has("spring")) {
            var spring = joint.require("spring");
            switch (spring.require("type").string().toUpperCase(Locale.ROOT)) {
                case "STIFFNESS" -> {
                    spring.fields("type", "stiffness", "damping");
                    result.setStiffness(PhysicsDistanceStiffnessSpringProto.newBuilder()
                        .setStiffness(spring.require("stiffness").number())
                        .setDamping(spring.has("damping") ? spring.require("damping").number() : 0f).build());
                }
                case "FREQUENCY" -> {
                    spring.fields("type", "frequency_hz", "damping_ratio");
                    result.setFrequency(PhysicsDistanceFrequencySpringProto.newBuilder()
                        .setFrequencyHz(spring.require("frequency_hz").number())
                        .setDampingRatio(spring.has("damping_ratio") ? spring.require("damping_ratio").number() : 0f)
                        .build());
                }
                default -> throw spring.invalid("expected STIFFNESS or FREQUENCY");
            }
        }
        if (joint.has("name")) result.setName(joint.require("name").string());
        if (joint.has("disable_collisions")) result.setDisableCollisions(joint.require("disable_collisions").bool());
        return result.build();
    }

    private static PhysicsVec3Proto defaultAnchor(PhysicsBindPose pose, List<PhysicsRigidBodyProto> bodies, int index,
        Json joint) throws IOException {
        if (index < 0 || index >= bodies.size()) {
            throw joint.invalid("body index out of range: " + index);
        }
        return vec(bodyCenter(pose, bodies.get(index)));
    }

    static Vector3d bodyCenter(PhysicsBindPose pose, PhysicsRigidBodyProto body) {
        var local = body.localPosition();
        var result = new Vector3d(local.xUnsafe(), local.yUnsafe(), local.zUnsafe());
        if (body.hasBone()) {
            int boneIndex = pose.indexOf(body.boneUnsafe());
            if (boneIndex >= 0) {
                var bone = pose.bone(boneIndex);
                bone.rotation().transform(result).add(bone.positionMeters());
            }
        }
        return result;
    }

    private static double distance(PhysicsVec3Proto a, PhysicsVec3Proto b) {
        double dx = a.xUnsafe() - b.xUnsafe();
        double dy = a.yUnsafe() - b.yUnsafe();
        double dz = a.zUnsafe() - b.zUnsafe();
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static int bodyRef(Json field, Map<String, Integer> bodyIndexByName, Set<String> duplicateBodyNames)
        throws IOException {
        if (field.value().isJsonPrimitive() && field.value().getAsJsonPrimitive().isString()) {
            var name = field.string();
            if (duplicateBodyNames.contains(name)) {
                throw field.invalid("ambiguous rigid body name " + name);
            }
            var index = bodyIndexByName.get(name);
            if (index == null) {
                throw field.invalid("unknown rigid body " + name);
            }
            return index;
        }
        return field.integer();
    }

    private static PhysicsAxisDampingProto damping(Json damping) throws IOException {
        if (damping.value().isJsonArray()) {
            var values = damping.vec3();
            return PhysicsAxisDampingProto.newBuilder().setX(values.xUnsafe()).setY(values.yUnsafe())
                .setZ(values.zUnsafe()).build();
        }
        if (damping.value().isJsonPrimitive() && damping.value().getAsJsonPrimitive().isNumber()) {
            float value = damping.number();
            return PhysicsAxisDampingProto.newBuilder().setX(value).setY(value).setZ(value).build();
        }
        damping.fields("x", "y", "z");
        var result = PhysicsAxisDampingProto.newBuilder();
        if (damping.has("x")) result.setX(damping.require("x").number());
        if (damping.has("y")) result.setY(damping.require("y").number());
        if (damping.has("z")) result.setZ(damping.require("z").number());
        return result.build();
    }

    static PhysicsVec3Proto vec(Vector3dc vector) {
        return vec(vector.x(), vector.y(), vector.z());
    }

    static PhysicsVec3Proto vec(double x, double y, double z) {
        return PhysicsVec3Proto.newBuilder().setX((float)x).setY((float)y).setZ((float)z).build();
    }

    static PhysicsQuatProto quat(Quaterniondc rotation) {
        return PhysicsQuatProto.newBuilder().setX((float)rotation.x()).setY((float)rotation.y())
            .setZ((float)rotation.z()).setW((float)rotation.w()).build();
    }

    record Json(JsonElement value, String path) {
        IOException invalid(String detail) {
            return new IOException(path + ": " + detail);
        }

        void fields(String... names) throws IOException {
            if (!value.isJsonObject()) throw invalid("expected an object");
            var allowed = List.of(names);
            for (var entry : value.getAsJsonObject().entrySet()) {
                if (!allowed.contains(entry.getKey())) throw invalid("unsupported field " + entry.getKey());
            }
        }

        boolean has(String name) {
            return value.getAsJsonObject().has(name);
        }

        Json require(String name) throws IOException {
            if (!value.isJsonObject()) throw invalid("expected an object");
            var field = value.getAsJsonObject().get(name);
            if (field == null) throw invalid("missing " + name);
            return new Json(field, path + "." + name);
        }

        List<Json> list(String name) throws IOException {
            return has(name) ? require(name).array() : List.of();
        }

        int listSize(String name) throws IOException {
            return has(name) ? require(name).asArray().size() : 0;
        }

        List<Json> array() throws IOException {
            var elements = asArray();
            var result = new ArrayList<Json>(elements.size());
            for (int index = 0; index < elements.size(); ++index) {
                result.add(new Json(elements.get(index), path + "[" + index + "]"));
            }
            return result;
        }

        private JsonArray asArray() throws IOException {
            if (!value.isJsonArray())
                throw invalid("expected an array");
            return value.getAsJsonArray();
        }

        String string() throws IOException {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw invalid("expected a string");
            return value.getAsString();
        }

        boolean bool() throws IOException {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw invalid("expected a boolean");
            return value.getAsBoolean();
        }

        Optional<Boolean> optionalBoolean(String name) throws IOException {
            return has(name) ? Optional.of(require(name).bool()) : Optional.empty();
        }

        double decimal() throws IOException {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) throw invalid("expected a number");
            var number = value.getAsDouble();
            if (!Double.isFinite(number)) throw invalid("expected a finite number");
            return number;
        }

        float number() throws IOException {
            var input = decimal();
            var number = (float)input;
            if (!Float.isFinite(number) || number == 0 && input != 0) throw invalid("outside float range");
            return number;
        }

        double range(double min, double max) throws IOException {
            var number = decimal();
            if (number < min || number > max) throw invalid("expected a value in [" + min + ", " + max + "]");
            return number;
        }

        float radians(double min, double max) throws IOException {
            return (float)Math.toRadians(range(min, max));
        }

        int integer() throws IOException {
            try {
                decimal();
                return value.getAsBigDecimal().intValueExact();
            } catch (ArithmeticException failure) {
                throw invalid("expected an integer in range");
            }
        }

        <E extends Enum<E>> E choice(Class<E> type) throws IOException {
            var name = string();
            var upper = name.toUpperCase(Locale.ROOT);
            try {
                if (!upper.equals("UNRECOGNIZED")) return Enum.valueOf(type, upper);
            } catch (IllegalArgumentException ignored) {
                // The JSON path is more useful than the generated Java enum name.
            }
            throw invalid("unsupported value " + name);
        }

        PhysicsVec3Proto vec3() throws IOException {
            var elements = array();
            if (elements.size() != 3) throw invalid("expected three components");
            return vec(elements.get(0).number(), elements.get(1).number(), elements.get(2).number());
        }

        PhysicsQuatProto rotation() throws IOException {
            var elements = array();
            return switch (elements.size()) {
                case 3 -> quat(new Quaterniond().rotationZYX(Math.toRadians(elements.get(2).decimal()),
                    Math.toRadians(elements.get(1).decimal()), Math.toRadians(elements.get(0).decimal())));
                case 4 -> PhysicsQuatProto.newBuilder().setX(elements.get(0).number()).setY(elements.get(1).number())
                    .setZ(elements.get(2).number()).setW(elements.get(3).number()).build();
                default -> throw invalid("expected three Euler angles or four quaternion components");
            };
        }
    }
}
