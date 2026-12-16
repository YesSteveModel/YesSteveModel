package com.elfmcys.ysm.client.physics.debug;

import com.elfmcys.ysm.geckolib3.core.controller.PlaybackCapture;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.natives.render.BonePhysicsDelta;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.Action;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.InvalidInputDiagnostic;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.Quat;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.Vec3;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;

/**
 * Detached data for one [world observation](docs/architecture/rendering/overview.md#穿戴物理调试叠加).
 *
 * <p>
 * Invariant: every index refers to the same header, including disabled bodies and constraints. Missing indices use -1.
 * Positions are metres, angles are radians and rotations are XYZW.
 *
 * <p>
 * Ownership: consumers may retain the header and updates after the installation ends. They contain no live models,
 * scripts, absolute world coordinates or borrowed buffers.
 */
public final class PhysicsObservation {
    private PhysicsObservation() {}

    public interface Receiver {
        /**
         * Runs on the main thread at handoff. Return false to end reception without a recursive stop or wait. A
         * terminal failure always ends reception itself. Neither case calls {@link #ended}.
         */
        boolean accept(Update update);

        /** Only unsolicited termination, on the main thread. Both callbacks must be nonblocking. */
        void ended(UUID id, End reason);
    }

    public enum End {
        DEBUG_OFF, TARGET_CHANGED, REPLACED, RETIRED, LEFT_WORLD, INCOMPLETE
    }

    public record Header(PublishedModelId.Role role, String modelId, String targetId, String definitionHash,
        List<Bone> bones, List<Integer> slots, List<Body> bodies, List<Joint> joints, List<Distance> distances) {
        /** The caller owns the installation while projecting its verified layout, even before the first world. */
        public static Header read(ModelRenderTarget target) {
            var physics = target.physics();
            var binding = physics.binding();
            var definition = Objects.requireNonNull(binding.debugDefinition());
            var layout = binding.readLayout();
            var bones = new ArrayList<Bone>(binding.boneCount());
            for (int i = 0; i < binding.boneCount(); i++)
                bones.add(new Bone(Objects.requireNonNull(binding.boneName(i)), layout.parent(i), layout.pivot(i)));
            var slots = new ArrayList<Integer>(layout.slotCount());
            for (int i = 0; i < layout.slotCount(); i++)
                slots.add(layout.boneIndex(i));
            var bodies = new ArrayList<Body>(definition.rigidBodies().size());
            for (int i = 0; i < definition.rigidBodies().size(); i++) {
                var body = definition.rigidBodies().get(i);
                bodies.add(new Body(body.name().orElse(null), layout.bodyBone(i), layout.immobileReferenceBone(i),
                    body.modeUnsafe().getNumber(), body.shapeCase().name(), body.collisionGroupUnsafe(),
                    body.nonCollisionMaskUnsafe(), body.nonCollisionSet().orElse(0),
                    body.additionalInertia().orElse(0f)));
            }
            var joints = new ArrayList<Joint>(definition.joints().size());
            for (int i = 0; i < definition.joints().size(); i++) {
                var joint = definition.joints().get(i);
                joints.add(new Joint(joint.name().orElse(null), joint.bodyAUnsafe(), joint.bodyBUnsafe(),
                    joint.disableCollisions().orElse(false), layout.hardLimitChild(i), joint.rotationLimitCase().name(),
                    joint.limitPose().orElse(PhysicsTargetPose.REST_POSE), joint.springCase().name()));
            }
            var distances = new ArrayList<Distance>(definition.distanceJoints().size());
            for (var joint : definition.distanceJoints())
                distances.add(new Distance(joint.name().orElse(null), joint.bodyAUnsafe(), joint.bodyBUnsafe(),
                    joint.disableCollisions().orElse(false), joint.springCase().name()));
            return new Header(target.publishedId().role(), target.modelHash().toString(), target.renderTargetId(),
                Objects.requireNonNull(physics.definitionHash()), List.copyOf(bones), List.copyOf(slots),
                List.copyOf(bodies), List.copyOf(joints), List.copyOf(distances));
        }
    }

    public record Bone(String name, int parent, Vec3 pivot) {
    }

    public record Body(@Nullable String name, int bone, int referenceBone, int mode, String shape, int group, int mask,
        int nonCollisionSet, float additionalInertia) {
    }

    public record Joint(@Nullable String name, int bodyA, int bodyB, boolean disableCollisions, int hardLimitChild,
        String limit, PhysicsTargetPose limitPose, String spring) {
    }

    public record Distance(@Nullable String name, int bodyA, int bodyB, boolean disableCollisions, String spring) {
    }

    public record Update(UUID id, long frame, double timeSeconds, Result result) {
    }

    public sealed interface Result permits Sample, Failure {}

    public enum Reason {
        INVALID_INPUT, INITIAL_VALUES, CONFIGURATION, WORLD_CREATION, SOLVER_FAULT
    }

    public record Failure(Reason reason, @Nullable InvalidInputDiagnostic diagnostic) implements Result {
        public boolean terminal() {
            return reason != Reason.INVALID_INPUT;
        }
    }

    /** A null playback list means a pose sampled from existing queues without advancing controllers. */
    public record Sample(Action action, double dtSeconds, Quat rotation, @Nullable Vec3 displacement,
        @Nullable List<PlaybackCapture.Sample> animations, Pose pose, Delta delta,
        PhysicsDebugSnapshot snapshot) implements Result {
    }

    /** The work array contains the final local Euler angles, including the bind rotation. */
    public static final class Pose {
        private final float[] transforms;
        private final byte[] hidden;

        public Pose(float[] attributes) {
            int count = attributes.length / AnimatedGeoModel.BONE_ATTRIBUTE_COUNT;
            transforms = new float[count * 10];
            hidden = new byte[count];
            var rotation = new Quaternionf();
            for (int i = 0; i < count; i++) {
                int p = i * AnimatedGeoModel.BONE_ATTRIBUTE_COUNT;
                int t = i * 10;
                transforms[t] = -attributes[p + 3] / 16;
                transforms[t + 1] = attributes[p + 4] / 16;
                transforms[t + 2] = attributes[p + 5] / 16;
                rotation.rotationZYX(attributes[p + 2], attributes[p + 1], attributes[p]).normalize();
                transforms[t + 3] = rotation.x;
                transforms[t + 4] = rotation.y;
                transforms[t + 5] = rotation.z;
                transforms[t + 6] = rotation.w;
                transforms[t + 7] = attributes[p + 6];
                transforms[t + 8] = attributes[p + 7];
                transforms[t + 9] = attributes[p + 8];
                hidden[i] = (byte)((attributes[p + 9] != 0 ? 1 : 0) | (attributes[p + 10] != 0 ? 2 : 0));
            }
        }

        public int size() {
            return hidden.length;
        }

        public Vec3 translation(int bone) {
            return vector(transforms, bone * 10);
        }

        public Quat rotation(int bone) {
            return quaternion(transforms, bone * 10 + 3);
        }

        public Vec3 scale(int bone) {
            return vector(transforms, bone * 10 + 7);
        }

        public boolean cubesHidden(int bone) {
            return (hidden[bone] & 1) != 0;
        }

        public boolean childrenHidden(int bone) {
            return (hidden[bone] & 2) != 0;
        }
    }

    /** Only the values need detaching. The slot map is part of the header. */
    public static final class Delta {
        private final float[] values;

        public Delta(BonePhysicsDelta delta) {
            values = new float[delta.size() * 7];
            for (int slot = 0; slot < delta.size(); slot++)
                for (int field = 0; field < 7; field++)
                    values[slot * 7 + field] = delta.component(slot, field);
        }

        public int size() {
            return values.length / 7;
        }

        public Vec3 translation(int slot) {
            return vector(values, slot * 7);
        }

        public Quat rotation(int slot) {
            return quaternion(values, slot * 7 + 3);
        }
    }

    private static Vec3 vector(float[] values, int p) {
        return new Vec3(values[p], values[p + 1], values[p + 2]);
    }

    private static Quat quaternion(float[] values, int p) {
        return new Quat(values[p], values[p + 1], values[p + 2], values[p + 3]);
    }
}
