package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.format.parser.PhysicsRawParser.Json;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsBindPose;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsDefinitionValidator;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsCapsuleProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsConeLimitProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsDistanceFrequencySpringProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsDistanceJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsFrequencySpringProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsMode;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsNoneProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsRigidBodyProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSphereProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto;
import org.joml.Quaterniond;
import org.joml.Vector3d;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.elfmcys.ysm.format.parser.PhysicsRawParser.bodyCenter;
import static com.elfmcys.ysm.format.parser.PhysicsRawParser.quat;
import static com.elfmcys.ysm.format.parser.PhysicsRawParser.vec;

final class PhysicsSimpleExpander {
    private static final int COLLIDER_GROUP = 0;
    private static final double MIN_REST_DISTANCE = 1e-4;
    private static final PhysicsVec3Proto ZERO = vec(0, 0, 0);

    private PhysicsSimpleExpander() {}

    record ExpandedChains(List<PhysicsRigidBodyProto> bodies, List<PhysicsJointProto> chainJoints,
        Map<String, ExpandedChain> chainsByRoot, Map<String, Integer> dynamicBodyByBone, ExpansionBudget budget) {
    }

    record ExpandedChain(String rootBone, List<List<Integer>> bodiesByDepth) {
    }

    static ExpandedChains expandBodiesAndChains(List<PhysicsRigidBodyProto> advancedBodies, PhysicsBindPose pose,
        List<Json> colliders, List<Json> chainSources, int declaredBodies, int declaredJoints) throws IOException {
        var budget = new ExpansionBudget(declaredBodies, declaredJoints);
        var bodies = new ArrayList<PhysicsRigidBodyProto>(advancedBodies);
        var chainJoints = new ArrayList<PhysicsJointProto>();
        var chainsByRoot = new HashMap<String, ExpandedChain>();
        var dynamicBodyByBone = new HashMap<String, Integer>();
        if (colliders.isEmpty() && chainSources.isEmpty()) {
            return new ExpandedChains(bodies, chainJoints, chainsByRoot, dynamicBodyByBone, budget);
        }
        var chains = new ArrayList<Chain>(chainSources.size());
        for (var source : chainSources) {
            chains.add(readChain(pose, source, budget));
        }
        var fixedColliders = new ArrayList<PhysicsRigidBodyProto>(colliders.size());
        var unnamedCollidersByBone = new HashMap<String, Integer>();
        for (var collider : colliders) {
            var body = collider(collider, unnamedCollidersByBone);
            bodies.add(body);
            fixedColliders.add(body);
        }
        var collision = PhysicsCollisionGroups.solve(chains.stream().map(Chain::collision).toList(),
            advancedBodies, fixedColliders);
        var usedSets = new HashSet<Integer>();
        for (var body : advancedBodies) {
            int set = body.nonCollisionSet().orElse(0);
            if (set != 0) usedSets.add(set);
        }
        for (var collider : fixedColliders) {
            int set = collider.nonCollisionSet().orElse(0);
            if (set != 0) usedSets.add(set);
        }
        int nextSet = 1;
        int nextBody = bodies.size();
        for (int index = 0; index < chains.size(); ++index) {
            var chain = chains.get(index);
            int nonCollisionSet = 0;
            if (!chain.collision().within() && chain.collision().between()) {
                while (usedSets.contains(nextSet)) {
                    ++nextSet;
                }
                if (nextSet > 0xffff) {
                    throw new IOException("physics.chains: non_collision_set identifiers exhausted");
                }
                nonCollisionSet = nextSet++;
                usedSets.add(nonCollisionSet);
            }
            nextBody = expandChain(bodies, chainJoints, chainsByRoot, dynamicBodyByBone, pose, chain,
                collision.get(index), nonCollisionSet, nextBody);
        }
        return new ExpandedChains(bodies, chainJoints, chainsByRoot, dynamicBodyByBone, budget);
    }

    static List<PhysicsDistanceJointProto> expandChainLinks(List<Json> linkSources, PhysicsBindPose pose,
        List<PhysicsRigidBodyProto> bodies, ExpandedChains expanded, Map<String, Integer> bodyIndexByName,
        Set<String> duplicateBodyNames) throws IOException {
        if (linkSources.isEmpty()) {
            return List.of();
        }
        var result = new ArrayList<PhysicsDistanceJointProto>();
        var usedNames = new HashMap<String, Integer>();
        for (var source : linkSources) {
            expandLinkGroup(source, pose, bodies, expanded, bodyIndexByName, duplicateBodyNames, usedNames, result);
        }
        return result;
    }

    private static void expandLinkGroup(Json source, PhysicsBindPose pose, List<PhysicsRigidBodyProto> bodies,
        ExpandedChains expanded, Map<String, Integer> bodyIndexByName, Set<String> duplicateBodyNames,
        Map<String, Integer> usedNames, List<PhysicsDistanceJointProto> out) throws IOException {
        source.fields("chains", "loop", "start_depth", "end_depth", "shear", "pairs", "stretch", "compress", "pull",
            "spring", "hard_limit", "anchor", "disable_collisions");
        boolean hasChains = source.has("chains");
        boolean hasPairs = source.has("pairs");
        if (hasChains == hasPairs) {
            throw source.invalid("expected exactly one of chains or pairs");
        }
        if (hasPairs && (source.has("loop") || source.has("start_depth") || source.has("end_depth")
            || source.has("shear"))) {
            throw source.invalid("loop, start_depth, end_depth, and shear are only valid with chains");
        }
        var anchorMode = source.has("anchor") ? source.require("anchor").choice(LinkAnchor.class) : LinkAnchor.CENTER;
        var stretch = ScalarCurve.optional(source, "stretch", 0.15f, 0, Double.POSITIVE_INFINITY, true, false);
        var compress = ScalarCurve.optional(source, "compress", 0.5f, 0, 1, true, true);
        boolean hardLimit = source.has("hard_limit") && source.require("hard_limit").bool();
        ScalarCurve pull = hardLimit ? null : ScalarCurve.optional(source, "pull", 0.5f, 0, 1, false, true);
        ScalarCurve spring = hardLimit ? null : ScalarCurve.optional(source, "spring", 0.2f, 0, 1, true, true);
        boolean disableCollisions = source.has("disable_collisions") && source.require("disable_collisions").bool();

        if (hasChains) {
            var chainRefs = source.require("chains").array();
            boolean loop = source.has("loop") && source.require("loop").bool();
            int minChains = loop ? 3 : 2;
            if (chainRefs.size() < minChains) {
                throw source.require("chains").invalid("expected at least " + minChains + " chains");
            }
            var resolved = new ArrayList<ExpandedChain>(chainRefs.size());
            for (var ref : chainRefs) {
                var rootName = ref.string();
                var chain = expanded.chainsByRoot().get(rootName);
                if (chain == null) {
                    throw ref.invalid("unknown chain root_bone " + rootName);
                }
                resolved.add(chain);
            }
            int startDepth = source.has("start_depth") ? source.require("start_depth").integer() : 1;
            if (startDepth < 0) {
                throw source.require("start_depth").invalid("expected a nonnegative integer");
            }
            int endDepth = source.has("end_depth") ? source.require("end_depth").integer() : Integer.MAX_VALUE;
            if (endDepth < startDepth) {
                throw source.require("end_depth").invalid("end_depth must be >= start_depth");
            }
            boolean shear = source.has("shear") && source.require("shear").bool();

            int pairCount = loop ? resolved.size() : resolved.size() - 1;
            int beforeSize = out.size();
            for (int i = 0; i < pairCount; ++i) {
                var chainA = resolved.get(i);
                var chainB = resolved.get((i + 1) % resolved.size());
                if (chainA.rootBone().equals(chainB.rootBone())) {
                    throw source.require("chains").invalid("adjacent chains must be distinct: " + chainA.rootBone());
                }
                int maxDepth = Math.min(endDepth,
                    Math.min(chainA.bodiesByDepth().size(), chainB.bodiesByDepth().size()) - 1);
                if (maxDepth < startDepth) {
                    continue;
                }
                for (int d = startDepth; d <= maxDepth; ++d) {
                    if (chainA.bodiesByDepth().get(d).size() != 1) {
                        throw source.invalid("chain " + chainA.rootBone() + " branches at depth " + d
                            + "; use pairs for branching chains");
                    }
                    if (chainB.bodiesByDepth().get(d).size() != 1) {
                        throw source.invalid("chain " + chainB.rootBone() + " branches at depth " + d
                            + "; use pairs for branching chains");
                    }
                }
                for (int d = startDepth; d <= maxDepth; ++d) {
                    double t = maxDepth == startDepth ? 0.0 : (double)(d - startDepth) / (maxDepth - startDepth);
                    int bodyA = chainA.bodiesByDepth().get(d).get(0);
                    int bodyB = chainB.bodiesByDepth().get(d).get(0);
                    out.add(buildDistanceLink(source, pose, bodies, bodyA, bodyB, anchorMode, t, stretch, compress,
                        hardLimit, pull, spring, disableCollisions, "link.", usedNames, expanded.budget()));
                    if (shear && d + 1 <= maxDepth) {
                        int bodyANext = chainA.bodiesByDepth().get(d + 1).get(0);
                        int bodyBNext = chainB.bodiesByDepth().get(d + 1).get(0);
                        double tMid = maxDepth == startDepth ? 0.0
                            : (d + 0.5 - startDepth) / (maxDepth - startDepth);
                        out.add(buildDistanceLink(source, pose, bodies, bodyA, bodyBNext, anchorMode, tMid, stretch,
                            compress, hardLimit, pull, spring, disableCollisions, "link.shear.", usedNames,
                            expanded.budget()));
                        out.add(buildDistanceLink(source, pose, bodies, bodyANext, bodyB, anchorMode, tMid, stretch,
                            compress, hardLimit, pull, spring, disableCollisions, "link.shear.", usedNames,
                            expanded.budget()));
                    }
                }
            }
            if (out.size() == beforeSize) {
                throw source.invalid("no chain segments matched start_depth " + startDepth
                    + " (single-bone chains require start_depth: 0)");
            }
        } else {
            var pairs = source.require("pairs").array();
            if (pairs.isEmpty()) {
                throw source.require("pairs").invalid("expected at least one pair");
            }
            for (var pair : pairs) {
                var ends = pair.array();
                if (ends.size() != 2) {
                    throw pair.invalid("expected [bodyA, bodyB]");
                }
                int bodyA = resolveLinkEndpoint(ends.get(0), expanded.dynamicBodyByBone(), bodyIndexByName,
                    duplicateBodyNames);
                int bodyB = resolveLinkEndpoint(ends.get(1), expanded.dynamicBodyByBone(), bodyIndexByName,
                    duplicateBodyNames);
                if (bodyA == bodyB) {
                    throw pair.invalid("distance link endpoints must be distinct");
                }
                out.add(buildDistanceLink(pair, pose, bodies, bodyA, bodyB, anchorMode, 0.0, stretch, compress,
                    hardLimit, pull, spring, disableCollisions, "link.", usedNames, expanded.budget()));
            }
        }
    }

    private static int resolveLinkEndpoint(Json ref, Map<String, Integer> dynamicBodyByBone,
        Map<String, Integer> bodyIndexByName, Set<String> duplicateBodyNames) throws IOException {
        var name = ref.string();
        var chainBody = dynamicBodyByBone.get(name);
        if (chainBody != null) {
            return chainBody;
        }
        if (duplicateBodyNames.contains(name)) {
            throw ref.invalid("ambiguous rigid body name " + name);
        }
        var body = bodyIndexByName.get(name);
        if (body == null) {
            throw ref.invalid("unknown chain bone or rigid body " + name);
        }
        return body;
    }

    private static PhysicsDistanceJointProto buildDistanceLink(Json source, PhysicsBindPose pose,
        List<PhysicsRigidBodyProto> bodies, int bodyAIndex, int bodyBIndex, LinkAnchor anchorMode, double depth,
        ScalarCurve stretch, ScalarCurve compress, boolean hardLimit, ScalarCurve pull, ScalarCurve spring,
        boolean disableCollisions, String namePrefix, Map<String, Integer> usedNames, ExpansionBudget budget)
        throws IOException {
        budget.reserveJoint();
        var bodyA = bodies.get(bodyAIndex);
        var bodyB = bodies.get(bodyBIndex);
        var anchorA = linkAnchorPoint(pose, bodyA, anchorMode);
        var anchorB = linkAnchorPoint(pose, bodyB, anchorMode);
        double rest = anchorA.distance(anchorB);
        if (rest < MIN_REST_DISTANCE) {
            throw source.invalid("coincident link endpoints between " + label(bodyA, bodyAIndex) + " and "
                + label(bodyB, bodyBIndex));
        }
        float minDist = (float)Math.max(0.0, rest * (1.0 - compress.sample(depth)));
        float maxDist = (float)(rest * (1.0 + stretch.sample(depth)));
        String baseName = namePrefix + label(bodyA, bodyAIndex) + "." + label(bodyB, bodyBIndex);
        int count = usedNames.merge(baseName, 1, Integer::sum);
        String name = count == 1 ? baseName : baseName + "." + count;
        var builder = PhysicsDistanceJointProto.newBuilder()
            .setName(name)
            .setBodyA(bodyAIndex).setBodyB(bodyBIndex)
            .setAnchorA(vec(anchorA)).setAnchorB(vec(anchorB))
            .setMinDistance(minDist).setMaxDistance(maxDist)
            .setDisableCollisions(disableCollisions);
        if (!hardLimit) {
            float frequency = 6.0f * pull.sample(depth);
            float dampingRatio = 1.5f - 1.35f * spring.sample(depth);
            builder.setFrequency(PhysicsDistanceFrequencySpringProto.newBuilder()
                .setFrequencyHz(frequency).setDampingRatio(dampingRatio).build());
        }
        return builder.build();
    }

    private static Vector3d linkAnchorPoint(PhysicsBindPose pose, PhysicsRigidBodyProto body, LinkAnchor mode) {
        if (mode == LinkAnchor.PIVOT && body.hasBone()) {
            int boneIndex = pose.indexOf(body.boneUnsafe());
            if (boneIndex >= 0) {
                return new Vector3d(pose.bone(boneIndex).positionMeters());
            }
        }
        return bodyCenter(pose, body);
    }

    private static String label(PhysicsRigidBodyProto body, int index) {
        if (body.hasName() && !body.nameUnsafe().isEmpty()) {
            return body.nameUnsafe();
        }
        if (body.hasBone() && !body.boneUnsafe().isEmpty()) {
            return body.boneUnsafe();
        }
        return Integer.toString(index);
    }

    private static PhysicsRigidBodyProto collider(Json collider, Map<String, Integer> unnamedCollidersByBone)
        throws IOException {
        collider.fields("name", "bone", "shape", "local_position", "local_rotation", "collision_group",
            "non_collision_mask", "non_collision_set", "restitution", "friction", "disable_when_hidden");
        var boneName = collider.require("bone").string();
        var result = body(PhysicsMode.MODE_0_BONE, boneName, group(collider, COLLIDER_GROUP),
            collider.has("non_collision_mask") ? collider.require("non_collision_mask").integer() : 0,
            collider.optionalBoolean("disable_when_hidden")).setRestitution(number(collider, "restitution", 0))
            .setFriction(number(collider, "friction", 0.5f));
        if (collider.has("name")) {
            result.setName(collider.require("name").string());
        } else {
            int count = unnamedCollidersByBone.merge(boneName, 1, Integer::sum);
            result.setName(count == 1 ? boneName + ".collider" : boneName + ".collider." + count);
        }
        if (collider.has("non_collision_set")) result.setNonCollisionSet(collider.require("non_collision_set").integer());
        if (collider.has("local_position")) result.setLocalPosition(collider.require("local_position").vec3());
        if (collider.has("local_rotation")) result.setLocalRotation(collider.require("local_rotation").rotation());
        PhysicsRawParser.shape(result, collider.require("shape"), false);
        return result.build();
    }

    private static Chain readChain(PhysicsBindPose pose, Json chain, ExpansionBudget budget) throws IOException {
        chain.fields("root_bone", "ignore_bones", "endpoint_offset", "mode", "radius", "pull", "spring", "immobile",
            "immobile_type", "gravity", "gravity_falloff", "target_pose", "limit_angle", "twist_limit",
            "restitution", "friction", "collision_group", "collide_with_body", "self_collision",
            "inter_chain_collision", "disable_when_hidden");
        var rootRef = chain.require("root_bone");
        int root = resolve(pose, rootRef);
        int parent = pose.bone(root).parentIndex();
        if (parent < 0) {
            throw rootRef.invalid("model root " + pose.bone(root).name()
                + " has no animation parent; start the chain at a child bone that should swing");
        }
        var ignored = new HashSet<Integer>();
        for (var ref : chain.list("ignore_bones")) {
            ignored.add(resolve(pose, ref));
        }
        for (int ancestor = root; ancestor >= 0; ancestor = pose.bone(ancestor).parentIndex()) {
            if (ignored.contains(ancestor)) {
                throw rootRef.invalid("ignore_bones cuts the chain root");
            }
        }
        var segments = chainSegments(pose, root, ignored, budget);
        var policy = new PhysicsCollisionGroups.Policy(group(chain, -1), enabled(chain, "collide_with_body"),
            enabled(chain, "self_collision"), enabled(chain, "inter_chain_collision"));
        return new Chain(parent, segments, ChainPreset.read(chain), policy);
    }

    private static int expandChain(List<PhysicsRigidBodyProto> bodies, List<PhysicsJointProto> joints,
        Map<String, ExpandedChain> chainsByRoot, Map<String, Integer> dynamicBodyByBone, PhysicsBindPose pose,
        Chain chain, PhysicsCollisionGroups.Assignment collision, int nonCollisionSet, int nextBody) {
        int maxDepth = chain.segments().stream().mapToInt(Segment::depth).max().orElseThrow();
        String parentName = pose.bone(chain.parent()).name();
        String rootBoneName = pose.bone(chain.segments().get(0).bone()).name();
        var preset = chain.preset();
        bodies.add(body(PhysicsMode.MODE_0_BONE, parentName, collision.group(), 0, preset.disableWhenHidden())
            .setName(rootBoneName + ".anchor").setNone(PhysicsNoneProto.newBuilder().build()).build());
        var bodyByBone = new HashMap<Integer, Integer>();
        bodyByBone.put(chain.parent(), nextBody++);
        var bodiesByDepth = new ArrayList<List<Integer>>(maxDepth + 1);
        for (int d = 0; d <= maxDepth; ++d) {
            bodiesByDepth.add(new ArrayList<>());
        }
        for (var segment : chain.segments()) {
            int bodyIndex = nextBody++;
            appendSegment(bodies, joints, pose, segment, maxDepth, preset, bodyByBone, collision.group(),
                collision.mask(), nonCollisionSet, parentName, bodyIndex);
            bodiesByDepth.get(segment.depth()).add(bodyIndex);
            dynamicBodyByBone.put(pose.bone(segment.bone()).name(), bodyIndex);
        }
        chainsByRoot.put(rootBoneName, new ExpandedChain(rootBoneName, bodiesByDepth));
        return nextBody;
    }

    private static List<Segment> chainSegments(PhysicsBindPose pose, int root, Set<Integer> ignored,
        ExpansionBudget budget) throws IOException {
        var result = new ArrayList<Segment>();
        var parents = new ArrayDeque<Iterator<Integer>>();
        budget.reserveSegment();
        int bone = root;
        for (;;) {
            var children = new ArrayList<Integer>();
            for (int child : pose.children(bone)) {
                if (!ignored.contains(child)) {
                    budget.reserveSegment();
                    children.add(child);
                }
            }
            result.add(new Segment(bone, parents.size(), children));
            if (!children.isEmpty())
                parents.push(children.iterator());
            while (!parents.isEmpty() && !parents.peek().hasNext())
                parents.pop();
            if (parents.isEmpty())
                return result;
            bone = parents.peek().next();
        }
    }

    private static void appendSegment(List<PhysicsRigidBodyProto> bodies, List<PhysicsJointProto> joints,
        PhysicsBindPose pose, Segment segment, int maxDepth, ChainPreset preset, Map<Integer, Integer> bodyByBone,
        int group, int mask, int nonCollisionSet, String parentName, int bodyIndex) {
        var bone = pose.bone(segment.bone());
        var parent = pose.bone(bone.parentIndex());
        var direction = new Vector3d();
        if (segment.children().size() == 1) {
            direction.set(pose.bone(segment.children().get(0)).positionMeters()).sub(bone.positionMeters());
        } else if (segment.children().isEmpty()) {
            bone.rotation().transform(preset.endpointOffset(), direction);
        }
        double depth = maxDepth == 0 ? 0.0 : (double)segment.depth() / maxDepth;
        float radius = preset.radius().sample(depth);
        float pull = preset.pull().sample(depth);
        float springValue = preset.spring().sample(depth);
        float limitAngleDeg = preset.limitAngle().sample(depth);
        var body = body(preset.mode(), bone.name(), group, mask, preset.disableWhenHidden()).setName(bone.name())
            .setMass(0.1f).setLinearDamping(0.05f).setAngularDamping(0.12f).setRestitution(preset.restitution())
            .setFriction(preset.friction()).setGravityScale(preset.gravity().sample(depth))
            .setGravityFalloff(preset.gravityFalloff().sample(depth)).setImmobile(preset.immobile().sample(depth));
        if (nonCollisionSet > 0) {
            body.setNonCollisionSet(nonCollisionSet);
        }
        if (preset.immobileType() == ImmobileType.ALL_MOTION) {
            body.setImmobileRefBone(parentName);
        }
        if (direction.lengthSquared() > 0) {
            var localOffset = bone.rotation().transformInverse(direction, new Vector3d());
            float halfHeight = (float)(0.5 * localOffset.length());
            var capsuleRotation = new Quaterniond().rotationTo(new Vector3d(0, 1, 0),
                new Vector3d(localOffset).normalize());
            body.setCapsule(PhysicsCapsuleProto.newBuilder().setRadius(radius).setHalfHeight(halfHeight).build());
            body.setLocalPosition(vec(localOffset.mul(0.5))).setLocalRotation(quat(capsuleRotation));
        } else {
            body.setSphere(PhysicsSphereProto.newBuilder().setRadius(radius).build());
            direction.set(bone.positionMeters()).sub(parent.positionMeters());
            if (direction.lengthSquared() == 0) {
                bone.rotation().transform(direction.set(0, -1, 0));
            }
        }
        bodies.add(body.build());
        var limit = PhysicsConeLimitProto.newBuilder().setConeHalfAngle((float)Math.toRadians(limitAngleDeg))
            .setTwistMin(preset.twistMin()).setTwistMax(preset.twistMax()).build();
        // Pull controls stiffness through natural frequency. Spring controls overshoot through the damping ratio.
        double frequency = 5.0 * pull;
        double dampingRatio = 1.5 - 1.35 * springValue;
        var spring = PhysicsFrequencySpringProto.newBuilder().setLinearFrequencyHz(ZERO)
            .setAngularFrequencyHz(vec(frequency, frequency, frequency)).setLinearDampingRatio(ZERO)
            .setAngularDampingRatio(vec(dampingRatio, dampingRatio, dampingRatio)).build();
        var rotation = new Quaterniond().rotationTo(new Vector3d(1, 0, 0), direction.normalize());
        joints.add(PhysicsJointProto.newBuilder().setName(parent.name() + "." + bone.name())
            .setBodyA(bodyByBone.get(bone.parentIndex())).setBodyB(bodyIndex)
            .setAnchorPosition(vec(bone.positionMeters())).setAnchorRotation(quat(rotation))
            .setTranslationLimitMin(ZERO).setTranslationLimitMax(ZERO).setCone(limit)
            .setFrequency(spring).setTargetPose(preset.targetPose()).setDisableCollisions(true).build());
        bodyByBone.put(segment.bone(), bodyIndex);
    }

    private static PhysicsRigidBodyProto.Builder body(PhysicsMode mode, String bone, int group, int mask,
        Optional<Boolean> disableWhenHidden) {
        var result = PhysicsRigidBodyProto.newBuilder().setMode(mode).setBone(bone).setLocalPosition(ZERO)
            .setLocalRotation(quat(new Quaterniond())).setCollisionGroup(group).setNonCollisionMask(mask)
            .setLinearDamping(0).setAngularDamping(0).setRestitution(0).setFriction(0.5f);
        disableWhenHidden.ifPresent(result::setDisableWhenHidden);
        return result;
    }

    private static int group(Json source, int defaultGroup) throws IOException {
        if (!source.has("collision_group")) {
            return defaultGroup;
        }
        var field = source.require("collision_group");
        int value = field.integer();
        if (value < 0 || value >= PhysicsCollisionGroups.GROUP_COUNT) {
            throw field.invalid("expected a collision group from 0 to 15");
        }
        return value;
    }

    private static int resolve(PhysicsBindPose pose, Json reference) throws IOException {
        var name = reference.string();
        int index = pose.indexOf(name);
        if (index < 0) {
            throw reference.invalid("unknown bone " + name);
        }
        return index;
    }

    private static float number(Json source, String field, float fallback) throws IOException {
        return source.has(field) ? source.require(field).number() : fallback;
    }

    private static boolean enabled(Json source, String field) throws IOException {
        return !source.has(field) || source.require(field).bool();
    }

    private record CurveKey(double position, float value) {}

    private record ScalarCurve(List<CurveKey> keys) {
        static ScalarCurve constant(float value) {
            return new ScalarCurve(List.of(new CurveKey(0, value)));
        }

        static ScalarCurve parse(Json field, double min, double max, boolean minInclusive, boolean maxInclusive)
            throws IOException {
            if (field.value().isJsonPrimitive()) {
                return constant(bounded(field, min, max, minInclusive, maxInclusive));
            }
            var items = field.array();
            if (items.isEmpty()) {
                throw field.invalid("expected at least one curve key");
            }
            if (items.size() == 2 && items.get(0).value().isJsonPrimitive()) {
                return new ScalarCurve(List.of(
                    new CurveKey(0, bounded(items.get(0), min, max, minInclusive, maxInclusive)),
                    new CurveKey(1, bounded(items.get(1), min, max, minInclusive, maxInclusive))));
            }
            var keys = new ArrayList<CurveKey>(items.size());
            double previous = -1;
            for (var item : items) {
                var pair = item.array();
                if (pair.size() != 2) {
                    throw item.invalid("expected [position, value]");
                }
                double position = pair.get(0).range(0, 1);
                if (position <= previous) {
                    throw item.invalid("curve key positions must increase strictly");
                }
                keys.add(new CurveKey(position, bounded(pair.get(1), min, max, minInclusive, maxInclusive)));
                previous = position;
            }
            return new ScalarCurve(keys);
        }

        static ScalarCurve optional(Json source, String name, float fallback, double min, double max,
            boolean minInclusive, boolean maxInclusive) throws IOException {
            return source.has(name) ? parse(source.require(name), min, max, minInclusive, maxInclusive)
                : constant(fallback);
        }

        private static float bounded(Json field, double min, double max, boolean minInclusive, boolean maxInclusive)
            throws IOException {
            float value = field.number();
            if (minInclusive ? value < min : value <= min) {
                throw field.invalid("expected a value " + (minInclusive ? ">= " : "> ") + min);
            }
            if (maxInclusive ? value > max : value >= max) {
                throw field.invalid("expected a value " + (maxInclusive ? "<= " : "< ") + max);
            }
            return value;
        }

        float sample(double depth) {
            var left = keys.get(0);
            if (depth <= left.position()) {
                return left.value();
            }
            for (int index = 1; index < keys.size(); ++index) {
                var right = keys.get(index);
                if (depth <= right.position()) {
                    double progress = (depth - left.position()) / (right.position() - left.position());
                    return (float)((1 - progress) * left.value() + progress * right.value());
                }
                left = right;
            }
            return left.value();
        }
    }

    private enum ImmobileType {
        WORLD, ALL_MOTION
    }

    private enum LinkAnchor {
        CENTER, PIVOT
    }

    private record Segment(int bone, int depth, List<Integer> children) {}

    private record Chain(int parent, List<Segment> segments, ChainPreset preset,
        PhysicsCollisionGroups.Policy collision) {
    }

    static final class ExpansionBudget {
        private int bodies;
        private int joints;

        ExpansionBudget(int bodies, int joints) {
            this.bodies = bodies;
            this.joints = joints;
        }

        void reserveSegment() throws IOException {
            PhysicsDefinitionValidator.validateCounts(++bodies, ++joints);
        }

        void reserveJoint() throws IOException {
            PhysicsDefinitionValidator.validateCounts(bodies, ++joints);
        }
    }

    private record ChainPreset(PhysicsMode mode, Vector3d endpointOffset, ScalarCurve radius, ScalarCurve pull,
        ScalarCurve spring, ScalarCurve immobile, ImmobileType immobileType, ScalarCurve gravity,
        ScalarCurve gravityFalloff, PhysicsTargetPose targetPose, ScalarCurve limitAngle, float twistMin,
        float twistMax, float restitution, float friction, Optional<Boolean> disableWhenHidden) {
        static ChainPreset read(Json source) throws IOException {
            var mode = source.has("mode") ? source.require("mode").choice(PhysicsMode.class)
                : PhysicsMode.MODE_2_PHYSICS_BONE;
            if (mode == PhysicsMode.MODE_0_BONE) {
                throw source.require("mode").invalid("a chain must use Mode 1 or Mode 2");
            }
            var endpoint = source.has("endpoint_offset") ? source.require("endpoint_offset").vec3() : ZERO;
            var offset = new Vector3d(endpoint.x().orElseThrow(), endpoint.y().orElseThrow(), endpoint.z().orElseThrow());
            var immobileType = source.has("immobile_type") ? source.require("immobile_type").choice(ImmobileType.class)
                : ImmobileType.WORLD;
            var targetPose = source.has("target_pose") ? source.require("target_pose").choice(PhysicsTargetPose.class)
                : PhysicsTargetPose.REST_POSE;
            var twistMin = (float)-Math.PI;
            var twistMax = (float)Math.PI;
            if (source.has("twist_limit")) {
                var twist = source.require("twist_limit");
                var bounds = twist.array();
                if (bounds.size() != 2) {
                    throw twist.invalid("expected [min, max]");
                }
                twistMin = bounds.get(0).radians(-180, 180);
                twistMax = bounds.get(1).radians(-180, 180);
            }
            var radius = ScalarCurve.parse(source.require("radius"), 0, Double.POSITIVE_INFINITY, false, false);
            var pull = ScalarCurve.optional(source, "pull", 0.35f, 0, 1, true, true);
            var spring = ScalarCurve.optional(source, "spring", 0.25f, 0, 1, true, true);
            var immobile = ScalarCurve.optional(source, "immobile", 0f, 0, 1, true, true);
            var gravity = ScalarCurve.optional(source, "gravity", 1f, Double.NEGATIVE_INFINITY,
                Double.POSITIVE_INFINITY, false, false);
            var gravityFalloff = ScalarCurve.optional(source, "gravity_falloff", 0f, 0, 1, true, true);
            var limitAngle = ScalarCurve.optional(source, "limit_angle", 45f, 0, 180, true, true);
            float restitution = 0f;
            if (source.has("restitution")) {
                var field = source.require("restitution");
                restitution = field.number();
                if (restitution < 0f || restitution > 1f) {
                    throw field.invalid("expected a value in [0, 1]");
                }
            }
            float friction = 0.5f;
            if (source.has("friction")) {
                var field = source.require("friction");
                friction = field.number();
                if (friction < 0f) {
                    throw field.invalid("expected a nonnegative value");
                }
            }
            return new ChainPreset(mode, offset, radius, pull, spring, immobile, immobileType, gravity, gravityFalloff,
                targetPose, limitAngle, twistMin, twistMax, restitution, friction,
                source.optionalBoolean("disable_when_hidden"));
        }
    }
}
