package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.format.parser.PhysicsChainGeometry.Endpoint;
import com.elfmcys.ysm.format.parser.PhysicsChainGeometry.Segment;
import com.elfmcys.ysm.format.parser.PhysicsRawParser.Json;
import com.elfmcys.ysm.format.parser.PhysicsRawSources.Choice;
import com.elfmcys.ysm.format.parser.PhysicsRawSources.Source;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsBindPose;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsDefinitionValidator;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsParameters;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsCapsuleProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsConeLimitProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsDistanceFrequencySpringProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsDistanceJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsFrequencySpringProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsMode;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsNoneProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsObject;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsRigidBodyProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSphereProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSwingTwistLimitProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto;

import org.jetbrains.annotations.Nullable;
import org.joml.Quaterniond;
import org.joml.Vector3d;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.DoublePredicate;

import static com.elfmcys.ysm.format.parser.PhysicsRawParser.bodyCenter;
import static com.elfmcys.ysm.format.parser.PhysicsRawParser.quat;
import static com.elfmcys.ysm.format.parser.PhysicsRawParser.vec;
import static com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsObject.*;
import static com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity.*;

final class PhysicsSimpleExpander {
    private static final int COLLIDER_GROUP = 0;
    private static final double MIN_REST_DISTANCE = 1e-4;
    private static final PhysicsVec3Proto ZERO = vec(0, 0, 0);

    private PhysicsSimpleExpander() {}

    record ExpandedChains(List<PhysicsRigidBodyProto> bodies, List<PhysicsJointProto> chainJoints,
        Map<String, ExpandedChain> chainsByRoot, ExpansionBudget budget, Map<Integer, Json> rootReferences) {
    }

    record ExpandedChain(String rootBone, List<List<Integer>> bodiesByDepth) {
    }

    static ExpandedChains expandBodiesAndChains(List<PhysicsRigidBodyProto> advancedBodies, PhysicsBindPose pose,
        List<Json> colliders, List<Json> chainSources, int declaredBodies, int declaredJoints,
        PhysicsRawSources sources, int explicitJoints, GeoModelProto geometry, PhysicsGroupNames groups)
        throws IOException {
        var budget = new ExpansionBudget(declaredBodies, declaredJoints);
        var bodies = new ArrayList<PhysicsRigidBodyProto>(advancedBodies);
        var chainJoints = new ArrayList<PhysicsJointProto>();
        var chainsByRoot = new HashMap<String, ExpandedChain>();
        if (colliders.isEmpty() && chainSources.isEmpty()) {
            return new ExpandedChains(bodies, chainJoints, chainsByRoot, budget, Map.of());
        }
        var fixedColliders = new ArrayList<PhysicsRigidBodyProto>(colliders.size());
        var unnamedCollidersByBone = new HashMap<String, Integer>();
        for (var collider : colliders) {
            var body = collider(collider, unnamedCollidersByBone, sources, bodies.size(), groups);
            bodies.add(body);
            fixedColliders.add(body);
        }
        var chains = new ArrayList<Chain>(chainSources.size());
        var roots = new HashSet<Integer>();
        var rootReferences = new HashMap<Integer, Json>();
        var tree = new PhysicsChainGeometry(pose);
        for (var source : chainSources)
            readChains(pose, source, budget, sources, groups, roots, tree, chains);
        tree.resolveEndpoints(geometry);
        var collision = PhysicsCollisionGroups.solve(chains.stream().map(Chain::collision).toList(), advancedBodies,
            fixedColliders);
        var usedSets = new HashSet<Integer>();
        for (var body : advancedBodies) {
            int set = body.nonCollisionSet().orElse(0);
            if (set != 0)
                usedSets.add(set);
        }
        for (var collider : fixedColliders) {
            int set = collider.nonCollisionSet().orElse(0);
            if (set != 0)
                usedSets.add(set);
        }
        int nextSet = 1;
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
            int anchor = bodies.size();
            expandChain(bodies, chainJoints, chainsByRoot, pose, tree, chain, collision.get(index), nonCollisionSet,
                explicitJoints);
            for (int i = anchor; i < bodies.size(); i++)
                rootReferences.put(i, chain.reference());
        }
        return new ExpandedChains(bodies, chainJoints, chainsByRoot, budget, rootReferences);
    }

    static List<PhysicsDistanceJointProto> expandChainLinks(List<Json> linkSources, PhysicsBindPose pose,
        List<PhysicsRigidBodyProto> bodies, ExpandedChains expanded, Map<String, Integer> bodyIndexByName,
        Set<String> duplicateBodyNames, PhysicsRawSources sources, int explicitDistances) throws IOException {
        if (linkSources.isEmpty()) {
            return List.of();
        }
        var result = new ArrayList<PhysicsDistanceJointProto>();
        var usedNames = new HashMap<String, Integer>();
        for (var source : linkSources) {
            expandLinkGroup(source, pose, bodies, expanded, bodyIndexByName, duplicateBodyNames, usedNames, result,
                sources, explicitDistances);
        }
        return result;
    }

    private static void expandLinkGroup(Json source, PhysicsBindPose pose, List<PhysicsRigidBodyProto> bodies,
        ExpandedChains expanded, Map<String, Integer> bodyIndexByName, Set<String> duplicateBodyNames,
        Map<String, Integer> usedNames, List<PhysicsDistanceJointProto> out, PhysicsRawSources sources,
        int explicitDistances) throws IOException {
        source.fields("active", "chains", "loop", "start_depth", "end_depth", "shear", "pairs", "stretch", "compress",
            "pull", "spring", "hard_limit", "anchor", "disable_collisions");
        boolean hasChains = source.has("chains");
        boolean hasPairs = source.has("pairs");
        if (hasChains == hasPairs) {
            throw source.invalid("expected exactly one of chains or pairs");
        }
        if (hasPairs
            && (source.has("loop") || source.has("start_depth") || source.has("end_depth") || source.has("shear"))) {
            throw source.invalid("loop, start_depth, end_depth, and shear are only valid with chains");
        }
        var anchorMode = source.has("anchor") ? source.require("anchor").choice(LinkAnchor.class) : LinkAnchor.CENTER;
        boolean hardLimit = source.has("hard_limit") && source.require("hard_limit").bool();
        var preset = new LinkPreset(sources.active(source),
            Parameter.read(sources, source, "stretch", STRETCH, 0.15f, !hasPairs),
            Parameter.read(sources, source, "compress", COMPRESS, 0.5f, !hasPairs),
            hardLimit ? null : Parameter.read(sources, source, "pull", LINK_PULL, 0.5f, !hasPairs),
            hardLimit ? null : Parameter.read(sources, source, "spring", LINK_SPRING, 0.2f, !hasPairs));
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
                int maxDepth =
                    Math.min(endDepth, Math.min(chainA.bodiesByDepth().size(), chainB.bodiesByDepth().size()) - 1);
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
                    out.add(buildDistanceLink(source, pose, bodies, bodyA, bodyB, anchorMode, t, preset,
                        explicitDistances + out.size(), disableCollisions, "link.", usedNames, expanded.budget()));
                    if (shear && d + 1 <= maxDepth) {
                        int bodyANext = chainA.bodiesByDepth().get(d + 1).get(0);
                        int bodyBNext = chainB.bodiesByDepth().get(d + 1).get(0);
                        double tMid = maxDepth == startDepth ? 0.0 : (d + 0.5 - startDepth) / (maxDepth - startDepth);
                        out.add(buildDistanceLink(source, pose, bodies, bodyA, bodyBNext, anchorMode, tMid, preset,
                            explicitDistances + out.size(), disableCollisions, "link.shear.", usedNames,
                            expanded.budget()));
                        out.add(buildDistanceLink(source, pose, bodies, bodyANext, bodyB, anchorMode, tMid, preset,
                            explicitDistances + out.size(), disableCollisions, "link.shear.", usedNames,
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
                int bodyA = PhysicsRawParser.namedBody(ends.get(0), bodyIndexByName, duplicateBodyNames);
                int bodyB = PhysicsRawParser.namedBody(ends.get(1), bodyIndexByName, duplicateBodyNames);
                if (bodyA == bodyB) {
                    throw pair.invalid("distance link endpoints must be distinct");
                }
                if (anchorMode != LinkAnchor.PIVOT && (PhysicsRawParser.variableCenter(bodies.get(bodyA))
                    || PhysicsRawParser.variableCenter(bodies.get(bodyB)))) {
                    throw pair.invalid("a variable local_position requires anchor PIVOT for both ends");
                }
                out.add(buildDistanceLink(pair, pose, bodies, bodyA, bodyB, anchorMode, 0.0, preset,
                    explicitDistances + out.size(), disableCollisions, "link.", usedNames, expanded.budget()));
            }
        }
    }

    private record LinkPreset(Choice<Boolean> active, Parameter stretch, Parameter compress, @Nullable Parameter pull,
        @Nullable Parameter spring) {
    }

    private static PhysicsDistanceJointProto buildDistanceLink(Json source, PhysicsBindPose pose,
        List<PhysicsRigidBodyProto> bodies, int bodyAIndex, int bodyBIndex, LinkAnchor anchorMode, double depth,
        LinkPreset preset, int index, boolean disableCollisions, String namePrefix, Map<String, Integer> usedNames,
        ExpansionBudget budget) throws IOException {
        budget.reserveJoint();
        var bodyA = bodies.get(bodyAIndex);
        var bodyB = bodies.get(bodyBIndex);
        var pointA = linkAnchorPoint(pose, bodyA, anchorMode);
        var pointB = linkAnchorPoint(pose, bodyB, anchorMode);
        var anchorA = vec(pointA);
        var anchorB = vec(pointB);
        // Preserve the static trajectory. Only windows recomputed after serialization need the rounded anchors.
        double rest = preset.stretch().expression() == null && preset.compress().expression() == null
            ? pointA.distance(pointB) : PhysicsParameters.restLength(anchorA, anchorB);
        if (rest < MIN_REST_DISTANCE) {
            throw source.invalid(
                "coincident link endpoints between " + label(bodyA, bodyAIndex) + " and " + label(bodyB, bodyBIndex));
        }
        String baseName = namePrefix + label(bodyA, bodyAIndex) + "." + label(bodyB, bodyBIndex);
        int count = usedNames.merge(baseName, 1, Integer::sum);
        String name = count == 1 ? baseName : baseName + "." + count;
        var builder = PhysicsDistanceJointProto.newBuilder().setName(name).setBodyA(bodyAIndex).setBodyB(bodyBIndex)
            .setAnchorA(anchorA).setAnchorB(anchorB).setDisableCollisions(disableCollisions);
        preset.active().write(DISTANCE, index, builder::setActive);
        preset.compress().write(DISTANCE, index, depth, rest, builder::setMinDistance);
        preset.stretch().write(DISTANCE, index, depth, rest, builder::setMaxDistance);
        if (preset.pull() != null) {
            var frequency = PhysicsDistanceFrequencySpringProto.newBuilder();
            preset.pull().write(DISTANCE, index, depth, rest, frequency::setFrequencyHz);
            preset.spring().write(DISTANCE, index, depth, rest, frequency::setDampingRatio);
            builder.setFrequency(frequency.build());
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

    private static PhysicsRigidBodyProto collider(Json collider, Map<String, Integer> unnamedCollidersByBone,
        PhysicsRawSources sources, int index, PhysicsGroupNames groups) throws IOException {
        collider.fields("active", "name", "bone", "shape", "local_position", "local_rotation", "collision_group",
            "non_collision_mask", "ignore_groups", "collide_groups", "non_collision_set", "restitution", "friction",
            "disable_when_hidden");
        var boneName = collider.require("bone").string();
        var result = body(PhysicsMode.MODE_0_BONE, boneName, groups.group(collider, COLLIDER_GROUP),
            groups.mask(collider), collider.optionalBoolean("disable_when_hidden"));
        PhysicsRawParser.shape(result, collider.require("shape"), false, sources, index);
        result.setLocalPosition(sources.vector(collider, "local_position", LOCAL_POSITION, index));
        sources.active(collider).write(BODY, index, result::setActive);
        sources.scalar(collider, "friction", FRICTION, BODY, index, 0.5f, result::setFriction);
        sources.scalar(collider, "restitution", RESTITUTION, BODY, index, 0f, result::setRestitution);
        if (collider.has("name")) {
            result.setName(collider.require("name").string());
        } else {
            int count = unnamedCollidersByBone.merge(boneName, 1, Integer::sum);
            result.setName(count == 1 ? boneName + ".collider" : boneName + ".collider." + count);
        }
        if (collider.has("non_collision_set"))
            result.setNonCollisionSet(collider.require("non_collision_set").integer());
        if (collider.has("local_rotation"))
            result.setLocalRotation(collider.require("local_rotation").rotation());
        return result.build();
    }

    private static void readChains(PhysicsBindPose pose, Json chain, ExpansionBudget budget, PhysicsRawSources sources,
        PhysicsGroupNames groups, Set<Integer> roots, PhysicsChainGeometry tree, List<Chain> chains)
        throws IOException {
        chain.fields("active", "root_bone", "root_bones", "ignore_bones", "endpoint_offset", "endpoint_space", "mode",
            "radius", "pull", "spring", "immobile", "immobile_type", "gravity", "gravity_falloff", "target_pose",
            "limit_pose", "limit_angle", "swing_limit", "twist_limit", "mass", "linear_damping", "angular_damping",
            "max_pull_frequency_hz", "restitution", "friction", "collision_group", "collide_with_body",
            "self_collision", "inter_chain_collision", "non_collision_mask", "ignore_groups", "collide_groups",
            "disable_when_hidden");
        var ignored = new HashSet<Integer>();
        for (var ref : chain.list("ignore_bones"))
            ignored.add(resolve(pose, ref));

        var policy = new PhysicsCollisionGroups.Policy(groups.group(chain, -1), enabled(chain, "collide_with_body"),
            enabled(chain, "self_collision"), enabled(chain, "inter_chain_collision"));
        int extraMask = groups.mask(chain);
        var preset = ChainPreset.read(chain, sources);
        var references = chain.has("root_bone") ? List.of(chain.require("root_bone")) : chain.list("root_bones");
        for (var ref : references) {
            int root = resolve(pose, ref);
            var name = pose.bone(root).name();
            if (name.isEmpty() || !roots.add(root))
                throw ref.invalid("empty or duplicate chain root " + name);
            int parent = pose.bone(root).parentIndex();
            if (parent < 0)
                throw ref.invalid("model root " + name
                    + " has no animation parent; start the chain at a child bone that should swing");
            for (int ancestor = root; ancestor >= 0; ancestor = pose.bone(ancestor).parentIndex()) {
                if (ignored.contains(ancestor))
                    throw ref.invalid("ignore_bones cuts the chain root " + name + " at " + pose.bone(ancestor).name());
            }
            var segments = tree.retain(root, ignored, budget, preset.endpoint());
            chains.add(new Chain(ref, parent, segments, preset, policy, extraMask));
        }
    }

    private static void expandChain(List<PhysicsRigidBodyProto> bodies, List<PhysicsJointProto> joints,
        Map<String, ExpandedChain> chainsByRoot, PhysicsBindPose pose, PhysicsChainGeometry tree, Chain chain,
        PhysicsCollisionGroups.Assignment collision, int nonCollisionSet, int explicitJoints) throws IOException {
        var segments = chain.segments();
        int maxDepth = segments.stream().mapToInt(Segment::depth).max().orElseThrow();
        var parent = pose.bone(chain.parent());
        var root = pose.bone(segments.get(0).bone());
        var preset = chain.preset();
        var masses = new float[segments.size()];
        for (int i = 0; i < segments.size(); ++i)
            masses[i] = preset.mass().sample(segments.get(i).fraction(maxDepth));
        var inertias = tree.inertias(segments, masses, chain.reference());
        var normal = preset.swing() == null ? null : preset.swing().normal(root, parent);
        var anchor = body(PhysicsMode.MODE_0_BONE, parent.name(), collision.group(), 0, preset.disableWhenHidden())
            .setName(root.name() + ".anchor").setNone(PhysicsNoneProto.newBuilder().build()).setRestitution(0)
            .setFriction(0.5f);
        preset.active().write(BODY, bodies.size(), anchor::setActive);
        bodies.add(anchor.build());
        int firstBody = bodies.size();
        var bodiesByDepth = new ArrayList<List<Integer>>(maxDepth + 1);
        for (int d = 0; d <= maxDepth; ++d)
            bodiesByDepth.add(new ArrayList<>());
        // Extra vetoes belong to individual chains, even when their base policies share one assignment.
        int mask = collision.mask() | chain.extraMask();
        for (int i = 0; i < segments.size(); ++i) {
            var segment = segments.get(i);
            var bone = pose.bone(segment.bone());
            int bodyIndex = bodies.size();
            double depth = segment.fraction(maxDepth);
            var body = body(preset.mode(), bone.name(), collision.group(), mask, preset.disableWhenHidden())
                .setName(bone.name()).setMass(masses[i]).setAdditionalInertia(inertias[i]);
            if (nonCollisionSet > 0)
                body.setNonCollisionSet(nonCollisionSet);
            if (preset.immobileType() == ImmobileType.ALL_MOTION)
                body.setImmobileRefBone(parent.name());
            preset.writeBody(body, bodyIndex, depth, bone, segment);
            bodies.add(body.build());
            bodiesByDepth.get(segment.depth()).add(bodyIndex);

            var ancestor = pose.bone(bone.parentIndex());
            var rotation = PhysicsChainGeometry.frame(bone, ancestor, segment.direction(), normal, chain.reference());
            var joint = PhysicsJointProto.newBuilder().setName(ancestor.name() + "." + bone.name())
                .setBodyA(firstBody + segment.parent()).setBodyB(bodyIndex)
                .setAnchorPosition(vec(bone.positionMeters())).setAnchorRotation(quat(rotation))
                .setTranslationLimitMin(ZERO).setTranslationLimitMax(ZERO).setDisableCollisions(true);
            preset.writeJoint(joint, explicitJoints + joints.size(), depth);
            joints.add(joint.build());
        }
        chainsByRoot.put(root.name(), new ExpandedChain(root.name(), bodiesByDepth));
    }

    private static PhysicsRigidBodyProto.Builder body(PhysicsMode mode, String bone, int group, int mask,
        Optional<Boolean> disableWhenHidden) {
        var result = PhysicsRigidBodyProto.newBuilder().setMode(mode).setBone(bone).setLocalPosition(ZERO)
            .setLocalRotation(quat(new Quaterniond())).setCollisionGroup(group).setNonCollisionMask(mask);
        if (mode == PhysicsMode.MODE_0_BONE)
            result.setLinearDamping(0).setAngularDamping(0);
        disableWhenHidden.ifPresent(result::setDisableWhenHidden);
        return result;
    }

    private static int resolve(PhysicsBindPose pose, Json reference) throws IOException {
        var name = reference.string();
        int index = pose.indexOf(name);
        if (index < 0) {
            throw reference.invalid("unknown bone " + name);
        }
        return index;
    }

    private static boolean enabled(Json source, String field) throws IOException {
        return !source.has(field) || source.require(field).bool();
    }

    private record CurveKey(double position, float value) {
    }

    private record ScalarCurve(List<CurveKey> keys) {
        static ScalarCurve constant(float value) {
            return new ScalarCurve(List.of(new CurveKey(0, value)));
        }

        static ScalarCurve parse(Json field, DoublePredicate valid) throws IOException {
            if (field.value().isJsonPrimitive()) {
                return constant(bounded(field, valid));
            }
            var items = field.array();
            if (items.isEmpty()) {
                throw field.invalid("expected at least one curve key");
            }
            if (items.size() == 2 && items.get(0).value().isJsonPrimitive()) {
                return new ScalarCurve(List.of(new CurveKey(0, bounded(items.get(0), valid)),
                    new CurveKey(1, bounded(items.get(1), valid))));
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
                keys.add(new CurveKey(position, bounded(pair.get(1), valid)));
                previous = position;
            }
            return new ScalarCurve(keys);
        }

        private static float bounded(Json field, DoublePredicate valid) throws IOException {
            float value = field.number();
            // Reject out-of-domain author values even when rounding to F32 lands on a legal endpoint.
            if (!valid.test(field.decimal()) || !valid.test(value))
                throw field.invalid("value outside the parameter domain");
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

    private record Chain(Json reference, int parent, List<Segment> segments, ChainPreset preset,
        PhysicsCollisionGroups.Policy collision, int extraMask) {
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

    private record Parameter(PhysicsQuantity quantity, @Nullable ScalarCurve curve, @Nullable Source expression) {
        static Parameter read(PhysicsRawSources sources, Json item, String name, PhysicsQuantity quantity,
            float fallback, boolean curves) throws IOException {
            if (!item.has(name))
                return new Parameter(quantity, ScalarCurve.constant(fallback), null);
            return readValue(sources, item.require(name), quantity, curves);
        }

        static Parameter readValue(PhysicsRawSources sources, Json field, PhysicsQuantity quantity, boolean curves)
            throws IOException {
            if (field.isString())
                return new Parameter(quantity, null, sources.declare(quantity, field));
            if (!curves && !field.value().isJsonPrimitive()) {
                throw field.invalid("expected a scalar; depth curves require a chain parameter");
            }
            var authored = quantity == RADIUS && field.value().isJsonObject() ? CHAIN_RADIUS : quantity;
            Source multiplier = null;
            if (field.value().isJsonObject()) {
                field.fields("curve", "multiplier");
                multiplier = sources.declare(authored, field.require("multiplier"));
                field = field.require("curve");
                if (!field.value().isJsonArray() && authored != CHAIN_RADIUS && quantity != LINEAR_DAMPING
                    && quantity != ANGULAR_DAMPING)
                    throw field.invalid("expected a curve array");
            }
            DoublePredicate valid = switch (authored) {
                case RADIUS -> value -> value > 0;
                case FRICTION -> value -> value >= 0;
                case RESTITUTION -> value -> value >= 0 && value <= 1;
                default -> value -> PhysicsParameters.validBase(authored, value);
            };
            return new Parameter(authored, ScalarCurve.parse(field, valid), multiplier);
        }

        void write(PhysicsObject object, int index, double depth, double rest, Consumer<Float> setter) {
            if (expression == null)
                setter.accept(PhysicsParameters.expand(quantity, curve.sample(depth), rest));
            else
                expression.target(object, index, -1, curve == null ? null : curve.sample(depth));
        }

        PhysicsVec3Proto angular(int index, double depth, float maxPullFrequency) {
            if (expression == null) {
                float value = PhysicsParameters.expand(quantity, curve.sample(depth), 0, maxPullFrequency);
                return vec(value, value, value);
            }
            Float base = curve == null ? null : curve.sample(depth);
            for (int axis = 0; axis < 3; axis++)
                expression.target(JOINT, index, axis, base);
            return PhysicsVec3Proto.newBuilder().build();
        }
    }

    private record Swing(@Nullable Vector3d outwardNormal, ScalarCurve inward, ScalarCurve outward, ScalarCurve side) {
        static Swing read(Json source) throws IOException {
            var field = source.require("swing_limit");
            field.fields("normal", "inward", "outward", "side");
            if (source.has("limit_angle"))
                throw field.invalid("cannot be combined with limit_angle");
            Vector3d normal = null;
            if (field.has("normal")) {
                var value = field.require("normal");
                if (!value.isString())
                    normal = PhysicsChainGeometry.vector(value);
                else if (!value.string().equals("radial"))
                    throw value.invalid("expected radial or a model-space direction");
            }
            DoublePredicate angle = v -> v >= 0 && v <= 180;
            return new Swing(normal, ScalarCurve.parse(field.require("inward"), angle),
                ScalarCurve.parse(field.require("outward"), angle), ScalarCurve.parse(field.require("side"), angle));
        }

        Vector3d normal(PhysicsBindPose.Bone root, PhysicsBindPose.Bone parent) {
            if (outwardNormal != null)
                return outwardNormal;
            var radial = new Vector3d(root.positionMeters()).sub(parent.positionMeters());
            radial.y = 0;
            return radial;
        }
    }

    private record ChainPreset(PhysicsMode mode, Endpoint endpoint, Parameter radius, Choice<Boolean> active,
        Parameter pull, Parameter spring, Parameter immobile, ImmobileType immobileType, Parameter gravity,
        Parameter gravityFalloff, Parameter friction, Parameter restitution, Choice<PhysicsTargetPose> targetPose,
        PhysicsTargetPose limitPose, @Nullable Swing swing, Parameter limitAngle, Choice<Float> twistMin,
        Choice<Float> twistMax, ScalarCurve mass, Parameter linearDamping, Parameter angularDamping,
        float maxPullFrequency, Optional<Boolean> disableWhenHidden) {
        static ChainPreset read(Json source, PhysicsRawSources sources) throws IOException {
            var mode =
                source.has("mode") ? source.require("mode").choice(PhysicsMode.class) : PhysicsMode.MODE_2_PHYSICS_BONE;
            if (mode == PhysicsMode.MODE_0_BONE)
                throw source.require("mode").invalid("a chain must use Mode 1 or Mode 2");
            var immobileType = source.has("immobile_type") ? source.require("immobile_type").choice(ImmobileType.class)
                : ImmobileType.WORLD;
            var mass =
                source.has("mass") ? ScalarCurve.parse(source.require("mass"), v -> v > 0) : ScalarCurve.constant(0.1f);
            float maxFrequency = PhysicsParameters.DEFAULT_MAX_PULL_FREQUENCY_HZ;
            if (source.has("max_pull_frequency_hz")) {
                var field = source.require("max_pull_frequency_hz");
                if (!PhysicsParameters.validMaxPullFrequencyHz(field.decimal()))
                    throw field.invalid("expected a positive frequency up to 15 Hz");
                maxFrequency = field.number();
            }
            var limitPose = source.has("limit_pose") ? source.require("limit_pose").choice(PhysicsTargetPose.class)
                : PhysicsTargetPose.REST_POSE;
            var swing = source.has("swing_limit") ? Swing.read(source) : null;

            var radius = Parameter.readValue(sources, source.require("radius"), RADIUS, true);
            var twistMin = new Choice<>((float)-Math.PI, null);
            var twistMax = new Choice<>((float)Math.PI, null);
            if (source.has("twist_limit")) {
                var twist = source.require("twist_limit");
                var bounds = twist.array();
                if (bounds.size() != 2)
                    throw twist.invalid("expected [min, max]");
                twistMin = twist(sources, bounds.get(0), TWIST_MIN);
                twistMax = twist(sources, bounds.get(1), TWIST_MAX);
            }
            var active = sources.active(source);
            var pull = Parameter.read(sources, source, "pull", CHAIN_PULL, 0.35f, true);
            if (pull.expression() != null && source.has("max_pull_frequency_hz"))
                pull.expression().builder().setMaxPullFrequencyHz(maxFrequency);
            return new ChainPreset(mode, Endpoint.read(source), radius, active, pull,
                Parameter.read(sources, source, "spring", CHAIN_SPRING, 0.25f, true),
                Parameter.read(sources, source, "immobile", IMMOBILE, 0f, true), immobileType,
                Parameter.read(sources, source, "gravity", GRAVITY_SCALE, 1f, true),
                Parameter.read(sources, source, "gravity_falloff", GRAVITY_FALLOFF, 0f, true),
                Parameter.read(sources, source, "friction", FRICTION, 0.5f, false),
                Parameter.read(sources, source, "restitution", RESTITUTION, 0f, false),
                sources.targetPose(source, PhysicsTargetPose.REST_POSE), limitPose, swing,
                Parameter.read(sources, source, "limit_angle", CONE_HALF_ANGLE, 45f, true), twistMin, twistMax, mass,
                Parameter.read(sources, source, "linear_damping", LINEAR_DAMPING, 0.05f, true),
                Parameter.read(sources, source, "angular_damping", ANGULAR_DAMPING, 0.12f, true), maxFrequency,
                source.optionalBoolean("disable_when_hidden"));
        }

        private static Choice<Float> twist(PhysicsRawSources sources, Json bound, PhysicsQuantity quantity)
            throws IOException {
            return bound.isString() ? new Choice<>(null, sources.declare(quantity, bound))
                : new Choice<>(bound.radians(-180, 180), null);
        }

        void writeBody(PhysicsRigidBodyProto.Builder body, int index, double depth, PhysicsBindPose.Bone bone,
            Segment segment) {
            active.write(BODY, index, body::setActive);
            immobile.write(BODY, index, depth, 0, body::setImmobile);
            gravity.write(BODY, index, depth, 0, body::setGravityScale);
            gravityFalloff.write(BODY, index, depth, 0, body::setGravityFalloff);
            friction.write(BODY, index, depth, 0, body::setFriction);
            restitution.write(BODY, index, depth, 0, body::setRestitution);
            linearDamping.write(BODY, index, depth, 0, body::setLinearDamping);
            angularDamping.write(BODY, index, depth, 0, body::setAngularDamping);
            if (segment.direction().lengthSquared() > 0) {
                var local = bone.rotation().transformInverse(segment.direction(), new Vector3d());
                var capsule = PhysicsCapsuleProto.newBuilder().setHalfHeight((float)segment.halfHeight());
                radius.write(BODY, index, depth, 0, capsule::setRadius);
                body.setCapsule(capsule.build()).setLocalPosition(vec(local.mul(0.5)))
                    .setLocalRotation(quat(new Quaterniond().rotationTo(new Vector3d(0, 1, 0), local.normalize())));
            } else {
                var sphere = PhysicsSphereProto.newBuilder();
                radius.write(BODY, index, depth, 0, sphere::setRadius);
                body.setSphere(sphere.build());
            }
        }

        void writeJoint(PhysicsJointProto.Builder joint, int index, double depth) {
            active.write(JOINT, index, joint::setActive);
            targetPose.write(JOINT, index, joint::setTargetPose);
            joint.setLimitPose(limitPose);
            if (swing == null) {
                var cone = PhysicsConeLimitProto.newBuilder();
                twistMin.write(JOINT, index, cone::setTwistMin);
                twistMax.write(JOINT, index, cone::setTwistMax);
                limitAngle.write(JOINT, index, depth, 0, cone::setConeHalfAngle);
                joint.setCone(cone.build());
            } else {
                float side = (float)Math.toRadians(swing.side().sample(depth));
                var limit = PhysicsSwingTwistLimitProto.newBuilder().setSwingYMin(-side).setSwingYMax(side)
                    .setSwingZMin((float)-Math.toRadians(swing.inward().sample(depth)))
                    .setSwingZMax((float)Math.toRadians(swing.outward().sample(depth)));
                twistMin.write(JOINT, index, limit::setTwistMin);
                twistMax.write(JOINT, index, limit::setTwistMax);
                joint.setSwingTwist(limit.build());
            }
            joint.setFrequency(PhysicsFrequencySpringProto.newBuilder().setLinearFrequencyHz(ZERO)
                .setAngularFrequencyHz(pull.angular(index, depth, maxPullFrequency)).setLinearDampingRatio(ZERO)
                .setAngularDampingRatio(spring.angular(index, depth, maxPullFrequency)).build());
        }
    }
}
