package com.elfmcys.ysm.format.schema.model.physics;

import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import it.unimi.dsi.fastutil.floats.FloatList;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.joml.Quaterniond;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;

/**
 * Model-space binding transforms shared by physics expansion, admission, and asset compilation.
 * All indices refer to the original geometry declaration order.
 */
public final class PhysicsBindPose {
    private static final int MAX_BONES = 65536;
    private static final double METERS_PER_PIXEL = 1.0 / 16.0;

    private final Bone[] bones;
    private final Map<String, Integer> indices;
    private final List<List<Integer>> children;
    private final List<Integer> preorder;

    private PhysicsBindPose(Bone[] bones, Map<String, Integer> indices, List<List<Integer>> children,
        List<Integer> preorder) {
        this.bones = bones;
        this.indices = indices;
        this.children = children;
        this.preorder = preorder;
    }

    public static PhysicsBindPose from(GeoModelProto geometry) throws IOException {
        var source = geometry.bones();
        int size = source.size();
        if (size > MAX_BONES) {
            throw new IOException("Too many bones in physics geometry");
        }

        var indices = new HashMap<String, Integer>();
        var children = new ArrayList<List<Integer>>(size);
        for (int index = 0; index < size; index++) {
            String name = source.get(index).name();
            if (indices.putIfAbsent(name, index) != null) {
                throw new IOException("Duplicate bone in physics geometry: " + name);
            }
            children.add(new ArrayList<>());
        }

        var parents = new int[size];
        var roots = new ArrayList<Integer>();
        for (int index = 0; index < size; index++) {
            String parentName = source.get(index).parent().orElse("");
            if (parentName.isEmpty()) {
                parents[index] = -1;
                roots.add(index);
            } else {
                Integer parent = indices.get(parentName);
                if (parent == null) {
                    throw new IOException("Unknown parent bone in physics geometry: " + parentName);
                }
                parents[index] = parent;
                children.get(parent).add(index);
            }
        }

        var bones = new Bone[size];
        var preorder = new ArrayList<Integer>(size);
        // A valid geometry can have a hierarchy deeper than the JVM call stack.
        var pending = new ArrayDeque<Integer>();
        pushInReverseOrder(pending, roots);
        while (!pending.isEmpty()) {
            int index = pending.pop();
            var input = source.get(index);
            var pivot = readVector(input.pivot(), input.name(), "pivot");
            var euler = readVector(input.rotate(), input.name(), "rotation");
            var rotation = new Quaterniond().rotationZYX(euler.z, euler.y, euler.x);
            int parentIndex = parents[index];
            var position = new Vector3d(pivot);
            if (parentIndex < 0) {
                position.mul(METERS_PER_PIXEL);
            } else {
                var parent = bones[parentIndex];
                // Geometry pivots are absolute before any of the ancestors' bind rotations.
                position.sub(parent.geometryPivotPixels).mul(METERS_PER_PIXEL);
                parent.rotation.transform(position).add(parent.positionMeters);
                rotation.premul(parent.rotation).normalize();
            }
            bones[index] = new Bone(input.name(), parentIndex, pivot, position, rotation);
            preorder.add(index);
            pushInReverseOrder(pending, children.get(index));
        }
        // Each bone has at most one parent. Any unvisited component therefore contains a cycle.
        if (preorder.size() != size) {
            throw new IOException("Cyclic bone hierarchy in physics geometry");
        }
        return new PhysicsBindPose(bones, indices, children.stream().map(List::copyOf).toList(),
            List.copyOf(preorder));
    }

    private static Vector3d readVector(FloatList values, String bone, String field) throws IOException {
        if (values.size() == 3) {
            var vector = new Vector3d(values.getFloat(0), values.getFloat(1), values.getFloat(2));
            if (vector.isFinite()) {
                return vector;
            }
        }
        throw new IOException("Invalid " + field + " for physics bone: " + bone);
    }

    private static void pushInReverseOrder(ArrayDeque<Integer> pending, List<Integer> indices) {
        for (int index = indices.size() - 1; index >= 0; index--) {
            pending.push(indices.get(index));
        }
    }

    /** Returns the declaration index, or -1 if the named bone is absent. */
    public int indexOf(String name) {
        return indices.getOrDefault(name, -1);
    }

    public int size() {
        return bones.length;
    }

    public Bone bone(int index) {
        return bones[index];
    }

    /** Direct children in geometry declaration order. */
    public List<Integer> children(int index) {
        return children.get(index);
    }

    /** Declaration indices in forest preorder, with roots and siblings in declaration order. */
    public List<Integer> preorder() {
        return preorder;
    }

    public static final class Bone {
        private final String name;
        private final int parentIndex;
        private final Vector3d geometryPivotPixels;
        private final Vector3d positionMeters;
        private final Quaterniond rotation;

        private Bone(String name, int parentIndex, Vector3d geometryPivotPixels, Vector3d positionMeters,
            Quaterniond rotation) {
            this.name = name;
            this.parentIndex = parentIndex;
            this.geometryPivotPixels = geometryPivotPixels;
            this.positionMeters = positionMeters;
            this.rotation = rotation;
        }

        public String name() {
            return name;
        }

        /** Returns -1 for a root bone. */
        public int parentIndex() {
            return parentIndex;
        }

        public Vector3dc geometryPivotPixels() {
            return new Vector3d(geometryPivotPixels);
        }

        public Vector3dc positionMeters() {
            return new Vector3d(positionMeters);
        }

        public Quaterniondc rotation() {
            return new Quaterniond(rotation);
        }
    }
}
