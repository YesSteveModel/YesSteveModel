package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.format.schema.model.physics.PhysicsBindPose;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoModel;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;

/** One slot per shared player preparation. Every builder must hold its own preparation pin. */
final class PreparedPhysics implements AutoCloseable {
    private final PhysicsModelProto definition;
    private final String definitionHash;
    private PhysicsBindPose bindPose;
    private PhysicsParameterPlan.Binding plans;
    private ModelRenderTarget.Physics physics;

    PreparedPhysics(PhysicsModelProto definition, PhysicsBindPose bindPose, AnimationProtoMapper.ProgramBinder binder,
        String definitionHash) {
        this.definition = definition;
        this.bindPose = bindPose;
        this.definitionHash = definitionHash;
        plans = PhysicsParameterPlan.bind(definition, binder);
    }

    synchronized ModelRenderTarget.Physics borrow(GeoModel main) {
        var bones = main.sortedBones();
        if (physics == null) {
            physics = new ModelRenderTarget.Physics(PhysicsSpecCompiler.compile(definition, bindPose, bones, plans),
                plans.initial(), plans.sample(), definitionHash);
            // Only failed attempts need the full declaration-order bone forest for a retry.
            bindPose = null;
            plans = null;
        } else {
            var binding = physics.binding();
            if (bones.size() != binding.boneCount())
                throw new IllegalArgumentException("Incompatible physics bone count");
            for (int slot = 0; slot < bones.size(); slot++)
                if (!bones.get(slot).name().equals(binding.boneName(slot)))
                    throw new IllegalArgumentException("Expected physics bone " + binding.boneName(slot)
                        + ", found " + bones.get(slot).name());
        }
        return physics;
    }

    @Override
    public void close() {
        // The cache releases the preparation only after all builders and published targets have returned their pins.
        if (physics != null)
            physics.binding().close();
    }
}
