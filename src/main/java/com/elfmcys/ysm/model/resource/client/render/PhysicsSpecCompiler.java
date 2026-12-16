package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.format.schema.model.physics.PhysicsBindPose;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoBone;
import com.elfmcys.ysm.natives.render.NativePhysicsBinding;
import com.elfmcys.ysm.proto.baked.physics.CompiledBoneProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledDistanceJointProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledJointProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledPhysicsSpecProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledQuatProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledRigidBodyProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledVec3Proto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsAxisDampingProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsDistanceJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsMode;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuatProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsRigidBodyProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto;
import java.util.List;
import org.joml.Quaterniond;
import org.joml.Quaterniondc;
import org.joml.Vector3d;
import org.joml.Vector3dc;

/** Compiles an admitted definition against the exact render slots produced by the main bake. */
final class PhysicsSpecCompiler {
    private PhysicsSpecCompiler() {}

    static NativePhysicsBinding compile(PhysicsModelProto definition, PhysicsBindPose pose, List<GeoBone> sortedBones,
        PhysicsParameterPlan.Binding binding) {
        var spec = compileSpec(definition, pose, sortedBones, binding);
        var boneNames = new String[sortedBones.size()];
        for (int i = 0; i < sortedBones.size(); i++) {
            boneNames[i] = sortedBones.get(i).name();
        }
        return NativePhysicsBinding.create(spec, definition, boneNames);
    }

    static CompiledPhysicsSpecProto compileSpec(PhysicsModelProto definition, PhysicsBindPose pose,
        List<GeoBone> sortedBones, PhysicsParameterPlan.Binding binding) {
        int boneCount = pose.size();
        if (sortedBones.size() != boneCount)
            throw new IllegalArgumentException("Baked bone count differs from physics bind pose");
        var renderSlot = new int[boneCount];
        var declaration = new int[boneCount];
        for (int slot = 0; slot < boneCount; slot++) {
            int index = pose.indexOf(sortedBones.get(slot).name());
            declaration[slot] = index;
            renderSlot[index] = slot;
        }

        var uniformScale = new boolean[boneCount];
        int dynamicBones = 0;
        for (var body : definition.rigidBodies()) {
            if (body.hasBone()) {
                uniformScale[pose.indexOf(body.boneUnsafe())] = true;
                if (body.modeUnsafe() != PhysicsMode.MODE_0_BONE)
                    dynamicBones++;
            }
        }
        for (int slot = boneCount - 1; slot >= 0; slot--) {
            int bone = declaration[slot];
            int parent = pose.bone(bone).parentIndex();
            if (uniformScale[bone] && parent >= 0)
                uniformScale[parent] = true;
        }

        var spec = CompiledPhysicsSpecProto.newBuilder().setDynamicBoneCount(dynamicBones).addAllSlots(binding.slots())
            .addAllInitialSlots(binding.initialSlots()).setGravity(gravity(definition));

        for (int index : declaration) {
            var bone = pose.bone(index);
            var compiledBone = CompiledBoneProto.newBuilder().setGeomPivotPx(vec(bone.geometryPivotPixels()))
                .setBindPosM(vec(bone.positionMeters())).setBindRotQuat(quat(bone.rotation()))
                .setRequiresUniformScale(uniformScale[index]);
            if (bone.parentIndex() >= 0) {
                compiledBone.setParentIndex(renderSlot[bone.parentIndex()]);
            }
            spec.addBones(compiledBone.build());
        }

        var frames = new BodyFrame[definition.rigidBodies().size()];
        for (int i = 0; i < frames.length; i++) {
            var body = definition.rigidBodies().get(i);
            var compiled = compileBody(body, pose, renderSlot);
            spec.addBodies(compiled.proto());
            frames[i] = compiled.frame();
        }
        for (var joint : definition.joints()) {
            spec.addJoints(compileJoint(joint, frames));
        }
        for (var joint : definition.distanceJoints()) {
            spec.addDistanceJoints(compileDistanceJoint(joint, frames));
        }
        return spec.build();
    }

    private record BodyFrame(Vector3d position, Quaterniond inverseRotation) {
        Vector3d localPoint(Vector3dc modelPoint) {
            return inverseRotation.transform(new Vector3d(modelPoint).sub(position));
        }

        Quaterniond localRotation(Quaterniondc modelRotation) {
            return inverseRotation.mul(modelRotation, new Quaterniond());
        }
    }

    private record CompiledBodyResult(CompiledRigidBodyProto proto, BodyFrame frame) {
    }

    private static CompiledBodyResult compileBody(PhysicsRigidBodyProto body, PhysicsBindPose pose, int[] renderSlot) {
        int bone = body.hasBone() ? pose.indexOf(body.boneUnsafe()) : -1;
        int shape = switch (body.shapeCase()) {
            case NONE -> 0;
            case SPHERE -> 1;
            case BOX -> 2;
            case CAPSULE -> 3;
        };
        var shapeParams = switch (body.shapeCase()) {
            case NONE -> vec(0, 0, 0);
            case SPHERE -> vec(body.sphere().radius().orElse(0f), 0, 0);
            case BOX -> vec(body.box().halfExtents());
            case CAPSULE -> vec(body.capsule().radius().orElse(0f), body.capsule().halfHeight().orElse(0f), 0);
        };
        var offset = body.localPosition();
        var rotation = read(body.localRotation());
        var out = CompiledRigidBodyProto.newBuilder().setDisabled(!body.active().orElse(true))
            .setMode(body.modeUnsafe().getNumber()).setShapeType(shape).setCollisionGroup(body.collisionGroupUnsafe())
            .setNonCollisionMask(body.nonCollisionMaskUnsafe()).setNonCollisionSet(body.nonCollisionSet().orElse(0))
            .setShapeParams(shapeParams).setLocalPos(vec(offset)).setLocalRot(quat(rotation))
            .setMass(body.mass().orElse(0f)).setLinearDecayRate(decayRate(body.linearDamping().orElse(0f)))
            .setAngularDecayRate(decayRate(body.angularDamping().orElse(0f)))
            .setRestitution(body.restitution().orElse(0f)).setFriction(body.friction().orElse(0f))
            .setGravityScale(body.gravityScale().orElse(1f)).setGravityFalloff(body.gravityFalloff().orElse(0f))
            .setImmobile(body.immobile().orElse(0f)).setDisableWhenHidden(body.disableWhenHidden().orElse(true));
        if (bone >= 0) {
            out.setBoneIndex(renderSlot[bone]);
        }
        if (body.hasImmobileRefBone()) {
            out.setImmobileRefBoneIndex(renderSlot[pose.indexOf(body.immobileRefBoneUnsafe())]);
        }
        if (body.hasAdditionalInertia())
            out.setAdditionalInertia(body.additionalInertiaUnsafe());

        // A partial offset keeps the anchor relative to the pivot. Resolution subtracts all three axes together.
        var position = offset.hasX() && offset.hasY() && offset.hasZ() ? read(offset) : new Vector3d();
        if (bone >= 0) {
            var bind = pose.bone(bone);
            var bindRotation = bind.rotation();
            bindRotation.transform(position).add(bind.positionMeters());
            rotation.premul(bindRotation);
        }
        return new CompiledBodyResult(out.build(), new BodyFrame(position, rotation.normalize().conjugate()));
    }

    static float decayRate(float damping) {
        return (float)-Math.log1p(-Math.min(damping, 0.9999));
    }

    private static CompiledJointProto compileJoint(PhysicsJointProto joint, BodyFrame[] frames) {
        int a = joint.bodyAUnsafe();
        int b = joint.bodyBUnsafe();
        var anchor = read(joint.anchorPosition());
        var rotation = read(joint.anchorRotation());
        var out = CompiledJointProto.newBuilder().setDisabled(!joint.active().orElse(true)).setBodyA(a).setBodyB(b)
            .setRotLimitType(joint.hasCone() ? 1 : 0).setSpringMode(joint.hasFrequency() ? 1 : 0)
            .setTargetPose(joint.targetPose().orElse(PhysicsTargetPose.REST_POSE).getNumber())
            .setLimitPose(joint.limitPose().orElse(PhysicsTargetPose.REST_POSE).getNumber())
            .setDisableCollisions(joint.disableCollisions().orElse(false))
            .setLocalAnchorA(vec(frames[a].localPoint(anchor))).setLocalAnchorB(vec(frames[b].localPoint(anchor)))
            .setLocalFrameA(quat(frames[a].localRotation(rotation)))
            .setLocalFrameB(quat(frames[b].localRotation(rotation))).setTransMin(vec(joint.translationLimitMin()))
            .setTransMax(vec(joint.translationLimitMax()));
        if (joint.hasCone()) {
            var limit = joint.cone();
            out.addRotLimit(limit.twistMin().orElse(0f), limit.twistMax().orElse(0f), limit.coneHalfAngle().orElse(0f), 0f, 0f,
                0f);
        } else {
            var limit = joint.swingTwist();
            out.addRotLimit(limit.twistMin().orElse(0f), limit.twistMax().orElse(0f), limit.swingYMin().orElse(0f),
                limit.swingYMax().orElse(0f), limit.swingZMin().orElse(0f), limit.swingZMax().orElse(0f));
        }
        if (joint.hasFrequency()) {
            var spring = joint.frequency();
            out.setLinSpringP1(vec(spring.linearFrequencyHz())).setLinSpringP2(vec(spring.linearDampingRatio()))
                .setAngSpringP1(vec(spring.angularFrequencyHz())).setAngSpringP2(vec(spring.angularDampingRatio()));
        } else {
            var spring = joint.stiffness();
            out.setLinSpringP1(vec(spring.linearStiffness())).setLinSpringP2(axisDamping(spring.linearDampingUnsafe()))
                .setAngSpringP1(vec(spring.angularStiffness()))
                .setAngSpringP2(axisDamping(spring.angularDampingUnsafe()));
        }
        return out.build();
    }

    private static CompiledDistanceJointProto compileDistanceJoint(PhysicsDistanceJointProto joint,
        BodyFrame[] frames) {
        int a = joint.bodyAUnsafe();
        int b = joint.bodyBUnsafe();
        var anchorA = read(joint.anchorA());
        var anchorB = read(joint.anchorB());
        var out = CompiledDistanceJointProto.newBuilder().setDisabled(!joint.active().orElse(true)).setBodyA(a)
            .setBodyB(b).setDisableCollisions(joint.disableCollisions().orElse(false))
            .setLocalAnchorA(vec(frames[a].localPoint(anchorA))).setLocalAnchorB(vec(frames[b].localPoint(anchorB)))
            .setMinDistance(joint.minDistance().orElse(0f)).setMaxDistance(joint.maxDistance().orElse(0f));
        switch (joint.springCase()) {
            case NONE -> out.setSpringMode(1).setSpringP1(0f).setSpringP2(0f);
            case STIFFNESS -> {
                var spring = joint.stiffness();
                out.setSpringMode(0).setSpringP1(spring.stiffness().orElse(0f))
                    .setSpringP2(spring.damping().orElse(0f));
            }
            case FREQUENCY -> {
                var spring = joint.frequency();
                out.setSpringMode(1).setSpringP1(spring.frequencyHz().orElse(0f))
                    .setSpringP2(spring.dampingRatio().orElse(0f));
            }
        }
        return out.build();
    }

    private static CompiledVec3Proto axisDamping(PhysicsAxisDampingProto damping) {
        if (damping == null) {
            return vec(0, 0, 0);
        }
        return vec(damping.x().orElse(0f), damping.y().orElse(0f), damping.z().orElse(0f));
    }

    private static Vector3d read(PhysicsVec3Proto v) {
        return new Vector3d(v.xUnsafe(), v.yUnsafe(), v.zUnsafe());
    }

    private static Quaterniond read(PhysicsQuatProto q) {
        return new Quaterniond(q.xUnsafe(), q.yUnsafe(), q.zUnsafe(), q.wUnsafe());
    }

    static CompiledVec3Proto gravity(PhysicsModelProto definition) {
        return definition.hasGravity() ? vec(definition.gravityUnsafe()) : vec(0, -9.81f, 0);
    }

    private static CompiledVec3Proto vec(PhysicsVec3Proto v) {
        return vec(v.x().orElse(0f), v.y().orElse(0f), v.z().orElse(0f));
    }

    private static CompiledVec3Proto vec(Vector3dc v) {
        return vec((float)v.x(), (float)v.y(), (float)v.z());
    }

    private static CompiledVec3Proto vec(float x, float y, float z) {
        return CompiledVec3Proto.newBuilder().setX(x).setY(y).setZ(z).build();
    }

    private static CompiledQuatProto quat(Quaterniondc q) {
        return CompiledQuatProto.newBuilder().setX((float)q.x()).setY((float)q.y()).setZ((float)q.z())
            .setW((float)q.w()).build();
    }
}
