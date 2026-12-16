package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsBindPose;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsDefinitionValidator;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsParameters;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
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
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuatProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsRigidBodyProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSphereProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsStiffnessSpringProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSwingTwistLimitProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import org.joml.Quaterniond;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;

import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsObject.*;
import static com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity.*;

final class PhysicsRawParser {
    private static final float PI = (float)Math.PI;

    private PhysicsRawParser() {}

    private static Json readRoot(JsonReader reader, String path, PhysicsGroupNames groups) throws IOException {
        reader.setLenient(true);
        if (reader.peek() != JsonToken.BEGIN_OBJECT)
            throw new IOException(path + ": expected an object");
        var root = new JsonObject();
        boolean declared = false;
        reader.beginObject();
        while (reader.hasNext()) {
            var key = reader.nextName();
            if (key.equals("collision_groups")) {
                if (declared)
                    throw new IOException(path + ": duplicate collision_groups");
                declared = true;
                groups.readTable(reader, path + ".collision_groups");
            } else {
                root.add(key, JsonParser.parseReader(reader));
            }
        }
        reader.endObject();
        reader.setLenient(false);
        if (reader.peek() != JsonToken.END_DOCUMENT)
            throw new IOException(path + ": trailing input");
        return new Json(root, path);
    }

    static PhysicsDefinitionValidator.Result parse(String file, String text, PhysicsBindPose pose,
        GeoModelProto geometry, MolangFrontend frontend, Consumer<MolangFrontend.SourceFailure> diagnostics)
        throws IOException {
        Json root;
        var groups = new PhysicsGroupNames();
        try (var reader = new JsonReader(new StringReader(text))) {
            root = readRoot(reader, file + "#physics", groups);
        } catch (JsonParseException failure) {
            throw new IOException("Invalid physics JSON: " + failure.getMessage(), failure);
        }
        root.fields("gravity", "rigid_bodies", "joints", "distance_joints", "colliders", "chains", "chain_links");
        long declaredBodies = (long)root.listSize("rigid_bodies") + root.listSize("colliders");
        long declaredJoints = (long)root.listSize("joints") + root.listSize("distance_joints");
        PhysicsDefinitionValidator.validateCounts(declaredBodies + root.listSize("chains"), declaredJoints);

        var chainSources = root.list("chains");
        long roots = 0;
        for (var chain : chainSources) {
            if (!chain.value().isJsonObject() || chain.has("root_bone") == chain.has("root_bones"))
                throw chain.invalid("choose exactly one of root_bone and root_bones");
            int count = chain.has("root_bone") ? 1 : chain.listSize("root_bones");
            if (count == 0)
                throw chain.require("root_bones").invalid("expected a nonempty list of roots");
            roots += count;
        }
        // The expansion budget already includes anchors but will charge every retained segment separately.
        declaredBodies += roots;
        PhysicsDefinitionValidator.validateCounts(declaredBodies + roots, declaredJoints + roots);

        var sources = new PhysicsRawSources(frontend, diagnostics);
        var result = PhysicsModelProto.newBuilder();
        if (root.has("gravity")) {
            result.setGravity(sources.vector(root, "gravity", GRAVITY, 0));
        }
        var rawBodies = root.list("rigid_bodies");
        var advancedBodies = new ArrayList<PhysicsRigidBodyProto>(rawBodies.size());
        for (var rawBody : rawBodies) {
            advancedBodies.add(body(rawBody, sources, advancedBodies.size(), groups));
        }

        var colliders = root.list("colliders");
        var expandedChains = PhysicsSimpleExpander.expandBodiesAndChains(advancedBodies, pose, colliders, chainSources,
            (int)declaredBodies, (int)declaredJoints, sources, root.listSize("joints"), geometry, groups);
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

        int jointIndex = 0;
        for (var joint : root.list("joints")) {
            result.addJoints(joint(joint, bodyIndexByName, duplicateBodyNames, sources, jointIndex++, pose, allBodies));
        }
        for (var chainJoint : expandedChains.chainJoints()) {
            result.addJoints(chainJoint);
        }
        int distanceIndex = 0;
        for (var distanceJoint : root.list("distance_joints")) {
            result.addDistanceJoints(distanceJoint(distanceJoint, pose, allBodies, bodyIndexByName, duplicateBodyNames,
                sources, distanceIndex++));
        }
        for (var linkJoint : PhysicsSimpleExpander.expandChainLinks(root.list("chain_links"), pose, allBodies,
            expandedChains, bodyIndexByName, duplicateBodyNames, sources, distanceIndex)) {
            result.addDistanceJoints(linkJoint);
        }

        sources.appendTo(result);
        var expanded = result.build();
        PhysicsDefinitionValidator.Result admitted;
        var rootsByBody = expandedChains.rootReferences();
        try {
            admitted = PhysicsDefinitionValidator.validate(expanded, pose);
        } catch (PhysicsDefinitionValidator.BodyFailure failure) {
            var ref = rootsByBody.getOrDefault(failure.bodyIndex(), rootsByBody.get(failure.conflictingBodyIndex()));
            if (ref == null)
                throw failure;
            throw ref.invalid("chain " + ref.string() + ": " + failure.getMessage());
        }
        for (var missing : admitted.unanchoredMode2Bodies()) {
            var ref = rootsByBody.get(missing.bodyIndex());
            if (ref != null)
                throw ref.invalid("cannot represent the chain " + ref.string() + " anchor at bone "
                    + expanded.rigidBodies().get(missing.bodyIndex()).boneUnsafe()
                    + " within the Mode 2 pivot tolerance");
        }
        return admitted;
    }

    private static PhysicsRigidBodyProto body(Json body, PhysicsRawSources sources, int index, PhysicsGroupNames groups)
        throws IOException {
        body.fields("active", "name", "mode", "bone", "shape", "local_position", "local_rotation", "collision_group",
            "non_collision_mask", "ignore_groups", "collide_groups", "non_collision_set", "mass", "linear_damping",
            "angular_damping", "restitution", "friction", "gravity_scale", "gravity_falloff", "immobile",
            "immobile_ref_bone", "disable_when_hidden");
        var result = PhysicsRigidBodyProto.newBuilder().setMode(body.require("mode").choice(PhysicsMode.class))
            .setLocalRotation(
                body.has("local_rotation") ? body.require("local_rotation").rotation() : quat(new Quaterniond()))
            .setCollisionGroup(groups.group(body, 0)).setNonCollisionMask(groups.mask(body));
        sources.active(body).write(BODY, index, result::setActive);
        sources.scalar(body, "gravity_scale", GRAVITY_SCALE, BODY, index, null, result::setGravityScale);
        sources.scalar(body, "gravity_falloff", GRAVITY_FALLOFF, BODY, index, null, result::setGravityFalloff);
        sources.scalar(body, "linear_damping", LINEAR_DAMPING, BODY, index, 0f, result::setLinearDamping);
        sources.scalar(body, "angular_damping", ANGULAR_DAMPING, BODY, index, 0f, result::setAngularDamping);
        sources.scalar(body, "immobile", IMMOBILE, BODY, index, null, result::setImmobile);
        sources.scalar(body, "friction", FRICTION, BODY, index, 0.5f, result::setFriction);
        sources.scalar(body, "restitution", RESTITUTION, BODY, index, 0f, result::setRestitution);
        shape(result, body.require("shape"), true, sources, index);
        result.setLocalPosition(sources.vector(body, "local_position", LOCAL_POSITION, index));
        sources.scalar(body, "mass", MASS, BODY, index, null, result::setMass);
        if (body.has("name"))
            result.setName(body.require("name").string());
        if (body.has("bone"))
            result.setBone(body.require("bone").string());
        if (body.has("non_collision_set"))
            result.setNonCollisionSet(body.require("non_collision_set").integer());
        if (body.has("immobile_ref_bone"))
            result.setImmobileRefBone(body.require("immobile_ref_bone").string());
        body.optionalBoolean("disable_when_hidden").ifPresent(result::setDisableWhenHidden);
        return result.build();
    }

    static void shape(PhysicsRigidBodyProto.Builder result, Json shape, boolean allowNone, PhysicsRawSources sources,
        int index) throws IOException {
        switch (shape.require("type").string().toUpperCase(Locale.ROOT)) {
            case "NONE" -> {
                if (!allowNone)
                    throw shape.invalid("expected sphere, box, or capsule");
                shape.fields("type");
                result.setNone(PhysicsNoneProto.newBuilder().build());
            }
            case "SPHERE" -> {
                shape.fields("type", "radius");
                var sphere = PhysicsSphereProto.newBuilder();
                sources.scalar(shape, "radius", RADIUS, BODY, index, null, sphere::setRadius);
                result.setSphere(sphere.build());
            }
            case "BOX" -> {
                shape.fields("type", "half_extents");
                result.setBox(PhysicsBoxProto.newBuilder()
                    .setHalfExtents(sources.vector(shape, "half_extents", HALF_EXTENTS, index)).build());
            }
            case "CAPSULE" -> {
                shape.fields("type", "radius", "half_height");
                var capsule = PhysicsCapsuleProto.newBuilder();
                sources.scalar(shape, "radius", RADIUS, BODY, index, null, capsule::setRadius);
                sources.scalar(shape, "half_height", HALF_HEIGHT, BODY, index, null, capsule::setHalfHeight);
                result.setCapsule(capsule.build());
            }
            default -> throw shape.invalid("unsupported collision shape " + shape.require("type").string());
        }
    }

    private static PhysicsJointProto joint(Json joint, Map<String, Integer> bodyIndexByName,
        Set<String> duplicateBodyNames, PhysicsRawSources sources, int index, PhysicsBindPose pose,
        List<PhysicsRigidBodyProto> bodies) throws IOException {
        joint.fields("active", "name", "body_a", "body_b", "anchor_position", "anchor_rotation", "anchor_bone",
            "anchor_offset", "limit_pose", "translation_limit_min", "translation_limit_max", "rotation_limit", "spring",
            "target_pose", "disable_collisions");
        int a = bodyRef(joint.require("body_a"), bodyIndexByName, duplicateBodyNames);
        int b = bodyRef(joint.require("body_b"), bodyIndexByName, duplicateBodyNames);
        var result = PhysicsJointProto.newBuilder().setBodyA(a).setBodyB(b)
            .setAnchorPosition(jointAnchor(joint, pose, bodies, a, b))
            .setAnchorRotation(
                joint.has("anchor_rotation") ? joint.require("anchor_rotation").rotation() : quat(new Quaterniond()))
            .setTranslationLimitMin(
                joint.has("translation_limit_min") ? joint.require("translation_limit_min").vec3() : vec(0, 0, 0))
            .setTranslationLimitMax(
                joint.has("translation_limit_max") ? joint.require("translation_limit_max").vec3() : vec(0, 0, 0));
        sources.active(joint).write(JOINT, index, result::setActive);
        if (joint.has("limit_pose"))
            result.setLimitPose(joint.require("limit_pose").choice(PhysicsTargetPose.class));
        sources.targetPose(joint, null).write(JOINT, index, result::setTargetPose);
        var limit = joint.require("rotation_limit");
        switch (limit.require("type").string().toUpperCase(Locale.ROOT)) {
            case "SWING_TWIST" -> {
                limit.fields("type", "twist_min", "twist_max", "swing_y_min", "swing_y_max", "swing_z_min",
                    "swing_z_max");
                var swing = PhysicsSwingTwistLimitProto.newBuilder();
                angle(limit, sources, index, TWIST_MIN, -PI, swing::setTwistMin);
                angle(limit, sources, index, TWIST_MAX, PI, swing::setTwistMax);
                angle(limit, sources, index, SWING_Y_MIN, -PI, swing::setSwingYMin);
                angle(limit, sources, index, SWING_Y_MAX, PI, swing::setSwingYMax);
                angle(limit, sources, index, SWING_Z_MIN, -PI, swing::setSwingZMin);
                angle(limit, sources, index, SWING_Z_MAX, PI, swing::setSwingZMax);
                result.setSwingTwist(swing.build());
            }
            case "CONE" -> {
                limit.fields("type", "twist_min", "twist_max", "cone_half_angle");
                var cone = PhysicsConeLimitProto.newBuilder();
                angle(limit, sources, index, TWIST_MIN, -PI, cone::setTwistMin);
                angle(limit, sources, index, TWIST_MAX, PI, cone::setTwistMax);
                var angle = limit.require("cone_half_angle");
                if (angle.isString())
                    sources.declare(CONE_HALF_ANGLE, angle).target(JOINT, index, -1, null);
                else
                    cone.setConeHalfAngle(angle.radians(0, 180));
                result.setCone(cone.build());
            }
            default -> throw limit.invalid("expected SWING_TWIST or CONE");
        }
        var spring = joint.require("spring");
        switch (spring.require("type").string().toUpperCase(Locale.ROOT)) {
            case "STIFFNESS" -> {
                spring.fields("type", "linear_stiffness", "angular_stiffness", "linear_damping", "angular_damping");
                var stiffness = PhysicsStiffnessSpringProto.newBuilder()
                    .setLinearStiffness(sources.vector(spring, "linear_stiffness", LINEAR_STIFFNESS, index))
                    .setAngularStiffness(sources.vector(spring, "angular_stiffness", ANGULAR_STIFFNESS, index));
                if (spring.has("linear_damping")) {
                    stiffness.setLinearDamping(sources.damping(spring, "linear_damping", LINEAR_SPRING_DAMPING, index));
                }
                if (spring.has("angular_damping")) {
                    stiffness
                        .setAngularDamping(sources.damping(spring, "angular_damping", ANGULAR_SPRING_DAMPING, index));
                }
                result.setStiffness(stiffness.build());
            }
            case "FREQUENCY" -> {
                spring.fields("type", "linear_frequency_hz", "angular_frequency_hz", "linear_damping_ratio",
                    "angular_damping_ratio");
                result.setFrequency(PhysicsFrequencySpringProto.newBuilder()
                    .setLinearFrequencyHz(sources.vector(spring, "linear_frequency_hz", LINEAR_FREQUENCY_HZ, index))
                    .setAngularFrequencyHz(sources.vector(spring, "angular_frequency_hz", ANGULAR_FREQUENCY_HZ, index))
                    .setLinearDampingRatio(sources.vector(spring, "linear_damping_ratio", LINEAR_DAMPING_RATIO, index))
                    .setAngularDampingRatio(
                        sources.vector(spring, "angular_damping_ratio", ANGULAR_DAMPING_RATIO, index))
                    .build());
            }
            default -> throw spring.invalid("expected STIFFNESS or FREQUENCY");
        }
        if (joint.has("name"))
            result.setName(joint.require("name").string());
        if (joint.has("disable_collisions"))
            result.setDisableCollisions(joint.require("disable_collisions").bool());
        return result.build();
    }

    private static void angle(Json limit, PhysicsRawSources sources, int index, PhysicsQuantity quantity,
        float fallback, Consumer<Float> setter) throws IOException {
        var name = quantity.name().toLowerCase(Locale.ROOT);
        if (!limit.has(name)) {
            setter.accept(fallback);
            return;
        }
        var value = limit.require(name);
        if (value.isString())
            sources.declare(quantity, value).target(JOINT, index, -1, null);
        else
            setter.accept(value.radians(-180, 180));
    }

    private static PhysicsVec3Proto jointAnchor(Json joint, PhysicsBindPose pose, List<PhysicsRigidBodyProto> bodies,
        int a, int b) throws IOException {
        if (a < 0 || a >= bodies.size() || b < 0 || b >= bodies.size())
            throw joint.invalid("body index out of range");
        if (joint.has("anchor_position")) {
            if (joint.has("anchor_bone") || joint.has("anchor_offset"))
                throw joint.invalid("anchor_position cannot be combined with anchor_bone or anchor_offset");
            return joint.require("anchor_position").vec3();
        }
        int bone;
        if (joint.has("anchor_bone")) {
            var field = joint.require("anchor_bone");
            bone = pose.indexOf(field.string());
            if (bone < 0)
                throw field.invalid("unknown bone " + field.string());
        } else {
            var left = bodies.get(a);
            var right = bodies.get(b);
            int x = left.hasBone() ? pose.indexOf(left.boneUnsafe()) : -1;
            int y = right.hasBone() ? pose.indexOf(right.boneUnsafe()) : -1;
            if (descendsFrom(pose, x, y))
                bone = x;
            else if (descendsFrom(pose, y, x))
                bone = y;
            else
                bone = left.modeUnsafe() == PhysicsMode.MODE_2_PHYSICS_BONE
                    && right.modeUnsafe() != PhysicsMode.MODE_2_PHYSICS_BONE ? x : y;
            if (bone < 0)
                throw joint.invalid("provide anchor_position or anchor_bone for an unbound endpoint");
        }
        var pivot = new Vector3d(pose.bone(bone).positionMeters());
        if (joint.has("anchor_offset")) {
            var offset = joint.require("anchor_offset").vec3();
            pivot.add(offset.xUnsafe(), offset.yUnsafe(), offset.zUnsafe());
        }
        return vec(pivot);
    }

    private static boolean descendsFrom(PhysicsBindPose pose, int child, int ancestor) {
        if (ancestor < 0)
            return false;
        while (child >= 0) {
            child = pose.bone(child).parentIndex();
            if (child == ancestor)
                return true;
        }
        return false;
    }

    private static PhysicsDistanceJointProto distanceJoint(Json joint, PhysicsBindPose pose,
        List<PhysicsRigidBodyProto> bodies, Map<String, Integer> bodyIndexByName, Set<String> duplicateBodyNames,
        PhysicsRawSources sources, int index) throws IOException {
        joint.fields("active", "name", "body_a", "body_b", "anchor_a", "anchor_b", "min_distance", "max_distance",
            "spring", "disable_collisions");
        int bodyA = bodyRef(joint.require("body_a"), bodyIndexByName, duplicateBodyNames);
        int bodyB = bodyRef(joint.require("body_b"), bodyIndexByName, duplicateBodyNames);
        var anchorA = joint.has("anchor_a") ? joint.require("anchor_a").vec3()
            : defaultAnchor(pose, bodies, bodyA, joint, "anchor_a");
        var anchorB = joint.has("anchor_b") ? joint.require("anchor_b").vec3()
            : defaultAnchor(pose, bodies, bodyB, joint, "anchor_b");
        float rest = (float)PhysicsParameters.restLength(anchorA, anchorB);
        var result = PhysicsDistanceJointProto.newBuilder().setBodyA(bodyA).setBodyB(bodyB).setAnchorA(anchorA)
            .setAnchorB(anchorB);
        sources.active(joint).write(DISTANCE, index, result::setActive);
        sources.scalar(joint, "min_distance", MIN_DISTANCE, DISTANCE, index, rest, result::setMinDistance);
        sources.scalar(joint, "max_distance", MAX_DISTANCE, DISTANCE, index, rest, result::setMaxDistance);
        if (joint.has("spring")) {
            var spring = joint.require("spring");
            switch (spring.require("type").string().toUpperCase(Locale.ROOT)) {
                case "STIFFNESS" -> {
                    spring.fields("type", "stiffness", "damping");
                    var stiffness = PhysicsDistanceStiffnessSpringProto.newBuilder();
                    sources.scalar(spring, "stiffness", STIFFNESS, DISTANCE, index, null, stiffness::setStiffness);
                    sources.scalar(spring, "damping", DAMPING, DISTANCE, index, 0f, stiffness::setDamping);
                    result.setStiffness(stiffness.build());
                }
                case "FREQUENCY" -> {
                    spring.fields("type", "frequency_hz", "damping_ratio");
                    var frequency = PhysicsDistanceFrequencySpringProto.newBuilder();
                    sources.scalar(spring, "frequency_hz", FREQUENCY_HZ, DISTANCE, index, null,
                        frequency::setFrequencyHz);
                    sources.scalar(spring, "damping_ratio", DAMPING_RATIO, DISTANCE, index, 0f,
                        frequency::setDampingRatio);
                    result.setFrequency(frequency.build());
                }
                default -> throw spring.invalid("expected STIFFNESS or FREQUENCY");
            }
        }
        if (joint.has("name"))
            result.setName(joint.require("name").string());
        if (joint.has("disable_collisions"))
            result.setDisableCollisions(joint.require("disable_collisions").bool());
        return result.build();
    }

    private static PhysicsVec3Proto defaultAnchor(PhysicsBindPose pose, List<PhysicsRigidBodyProto> bodies, int index,
        Json joint, String field) throws IOException {
        if (index < 0 || index >= bodies.size()) {
            throw joint.invalid("body index out of range: " + index);
        }
        if (variableCenter(bodies.get(index)))
            throw joint.invalid(field + " is required for a body with a variable local_position");
        return vec(bodyCenter(pose, bodies.get(index)));
    }

    static boolean variableCenter(PhysicsRigidBodyProto body) {
        var position = body.localPosition();
        return !position.hasX() || !position.hasY() || !position.hasZ();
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

    private static int bodyRef(Json field, Map<String, Integer> bodyIndexByName, Set<String> duplicateBodyNames)
        throws IOException {
        if (field.value().isJsonPrimitive() && field.value().getAsJsonPrimitive().isString()) {
            return namedBody(field, bodyIndexByName, duplicateBodyNames);
        }
        return field.integer();
    }

    static int namedBody(Json field, Map<String, Integer> bodyIndexByName, Set<String> duplicateBodyNames)
        throws IOException {
        var name = field.string();
        if (duplicateBodyNames.contains(name))
            throw field.invalid("ambiguous rigid body name " + name);
        var index = bodyIndexByName.get(name);
        if (index == null)
            throw field.invalid("unknown rigid body " + name);
        return index;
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
            if (!value.isJsonObject())
                throw invalid("expected an object");
            var allowed = List.of(names);
            for (var entry : value.getAsJsonObject().entrySet()) {
                if (!allowed.contains(entry.getKey()))
                    throw invalid("unsupported field " + entry.getKey());
            }
        }

        boolean has(String name) {
            return value.getAsJsonObject().has(name);
        }

        Json require(String name) throws IOException {
            if (!value.isJsonObject())
                throw invalid("expected an object");
            var field = value.getAsJsonObject().get(name);
            if (field == null)
                throw invalid("missing " + name);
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

        boolean isString() {
            return value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
        }

        String string() throws IOException {
            if (!isString())
                throw invalid("expected a string");
            return value.getAsString();
        }

        boolean bool() throws IOException {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean())
                throw invalid("expected a boolean");
            return value.getAsBoolean();
        }

        Optional<Boolean> optionalBoolean(String name) throws IOException {
            return has(name) ? Optional.of(require(name).bool()) : Optional.empty();
        }

        double decimal() throws IOException {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())
                throw invalid("expected a number");
            var number = value.getAsDouble();
            if (!Double.isFinite(number))
                throw invalid("expected a finite number");
            return number;
        }

        float number() throws IOException {
            var input = decimal();
            var number = (float)input;
            if (!Float.isFinite(number) || number == 0 && input != 0)
                throw invalid("outside float range");
            return number;
        }

        double range(double min, double max) throws IOException {
            var number = decimal();
            if (number < min || number > max)
                throw invalid("expected a value in [" + min + ", " + max + "]");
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
                if (!upper.equals("UNRECOGNIZED"))
                    return Enum.valueOf(type, upper);
            } catch (IllegalArgumentException ignored) {
                // The JSON path is more useful than the generated Java enum name.
            }
            throw invalid("unsupported value " + name);
        }

        PhysicsVec3Proto vec3() throws IOException {
            var elements = array();
            if (elements.size() != 3)
                throw invalid("expected three components");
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
