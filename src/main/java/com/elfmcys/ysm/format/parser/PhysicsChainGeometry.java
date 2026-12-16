package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.format.parser.PhysicsRawParser.Json;
import com.elfmcys.ysm.format.parser.PhysicsSimpleExpander.ExpansionBudget;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsBindPose;
import com.elfmcys.ysm.proto.mixel.asset.model.data.CubesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3d;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import us.hebi.quickbuf.ProtoSource;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Indices within each retained tree are in body order, with -1 denoting the animation anchor. */
final class PhysicsChainGeometry {
    private static final double REFERENCE_LENGTH = 0.10;
    private final PhysicsBindPose pose;
    private final Map<Integer, Vector3d> automaticLeaves = new HashMap<>();

    PhysicsChainGeometry(PhysicsBindPose pose) {
        this.pose = pose;
    }

    private enum Space {
        LOCAL, MODEL
    }

    record Endpoint(Space space, @Nullable Vector3d offset) {
        static Endpoint read(Json chain) throws IOException {
            var field = chain.has("endpoint_offset") ? chain.require("endpoint_offset") : null;
            if (field == null || field.isString()) {
                if (chain.has("endpoint_space"))
                    throw chain.require("endpoint_space").invalid("requires a vector endpoint_offset");
                if (field != null && !field.string().equals("auto"))
                    throw field.invalid("expected a vector or auto");
                return new Endpoint(Space.LOCAL, field == null ? new Vector3d() : null);
            }
            var space = chain.has("endpoint_space") ? chain.require("endpoint_space").choice(Space.class) : Space.LOCAL;
            return new Endpoint(space, vector(field));
        }
    }

    static Vector3d vector(Json field) throws IOException {
        var v = field.vec3();
        return new Vector3d(v.xUnsafe(), v.yUnsafe(), v.zUnsafe());
    }

    record Segment(int bone, int depth, int parent, Vector3d direction) {
        double fraction(int maxDepth) {
            return maxDepth == 0 ? 0 : (double)depth / maxDepth;
        }

        double halfHeight() {
            return direction.length() * 0.5;
        }
    }

    List<Segment> retain(int root, Set<Integer> ignored, ExpansionBudget budget, Endpoint endpoint) throws IOException {
        var segments = new ArrayList<Segment>();
        var pending = new ArrayDeque<Segment>();
        budget.reserveSegment();
        pending.push(new Segment(root, 0, -1, new Vector3d()));
        while (!pending.isEmpty()) {
            var segment = pending.pop();
            int index = segments.size();
            segments.add(segment);
            int boneIndex = segment.bone();
            var bone = pose.bone(boneIndex);
            var children = pose.children(boneIndex);
            int count = 0;
            for (int i = children.size() - 1; i >= 0; --i) {
                int child = children.get(i);
                if (!ignored.contains(child)) {
                    budget.reserveSegment();
                    pending.push(new Segment(child, segment.depth() + 1, index, new Vector3d()));
                    ++count;
                }
            }
            var direction = segment.direction();
            if (count == 1) {
                direction.set(pose.bone(pending.peek().bone()).positionMeters()).sub(bone.positionMeters());
            } else if (count == 0) {
                if (endpoint.offset() == null)
                    automaticLeaves.put(boneIndex, direction);
                else if (endpoint.space() == Space.LOCAL)
                    bone.rotation().transform(endpoint.offset(), direction);
                else
                    direction.set(endpoint.offset());
            }
        }
        return segments;
    }

    void resolveEndpoints(GeoModelProto geometry) throws IOException {
        if (automaticLeaves.isEmpty())
            return;
        var cubes = CubesProto.parseFrom(ProtoSource.newInstance(geometry.cubes())).cubesLegacy();
        int start = 0;
        for (int i = 0; i < pose.size(); i++) {
            int end = start + geometry.bones().get(i).cubeCount().orElse(0);
            var direction = automaticLeaves.get(i);
            if (direction != null) {
                int count = 0;
                for (int cube = start; cube < end; ++cube) {
                    var pos = cubes.get(cube).pos();
                    for (int p = 0; p < pos.size(); p += 3) {
                        direction.add(pos.getFloat(p), pos.getFloat(p + 1), pos.getFloat(p + 2));
                        ++count;
                    }
                }
                if (count != 0) {
                    var bone = pose.bone(i);
                    // Translation cancels at the pivot. Cube rotations are already baked into the positions.
                    direction.div(count).sub(new Vector3d(bone.geometryPivotPixels()).div(16));
                    if (direction.length() <= 0.0001)
                        direction.zero();
                    else
                        bone.rotation().transform(direction.mul(2));
                }
            }
            start = end;
        }
    }

    float[] inertias(List<Segment> segments, float[] masses, Json root) throws IOException {
        var subtreeMass = new double[segments.size()];
        var load = new double[segments.size()];
        var result = new float[segments.size()];
        // Each edge adds its full length to every downstream center, even along a folded branch.
        for (int i = segments.size() - 1; i >= 0; --i) {
            var segment = segments.get(i);
            var bone = pose.bone(segment.bone());
            subtreeMass[i] += masses[i];
            load[i] += masses[i] * segment.halfHeight();
            result[i] = (float)(REFERENCE_LENGTH * load[i]);
            if (!Float.isFinite(result[i]) || result[i] == 0 && load[i] != 0)
                throw root.invalid("additional inertia outside float range for bone " + bone.name());
            int parent = segment.parent();
            if (parent >= 0) {
                double length = bone.positionMeters().distance(pose.bone(bone.parentIndex()).positionMeters());
                subtreeMass[parent] += subtreeMass[i];
                load[parent] += load[i] + subtreeMass[i] * length;
            }
        }
        return result;
    }

    static Quaterniond frame(PhysicsBindPose.Bone bone, PhysicsBindPose.Bone parent, Vector3d direction,
        @Nullable Vector3d normal, Json root) throws IOException {
        var x = new Vector3d(direction);
        if (x.lengthSquared() == 0) {
            x.set(bone.positionMeters()).sub(parent.positionMeters());
            if (x.lengthSquared() == 0)
                bone.rotation().transform(x.set(0, -1, 0));
        }
        x.normalize();
        if (normal == null && x.x >= -0.9999)
            return new Quaterniond().rotationTo(new Vector3d(1, 0, 0), x);

        // A cone near -X needs a stable roll reference, too.
        var y = normal == null ? new Vector3d(0, 1, 0) : new Vector3d(normal);
        if (y.lengthSquared() > 0)
            y.normalize();
        y.fma(-x.dot(y), x);
        if (y.length() <= 1e-6)
            throw root.invalid("degenerate swing_limit.normal at bone " + bone.name()
                + ", specify an explicit non-parallel normal vector");
        y.normalize();
        var z = x.cross(y, new Vector3d());
        return new Quaterniond().setFromNormalized(new Matrix3d(x, y, z));
    }
}
