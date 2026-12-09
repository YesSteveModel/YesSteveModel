package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.format.schema.model.physics.PhysicsBindPose;
import com.elfmcys.ysm.format.schema.model.views.RenderTargetView;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoModel;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.natives.render.NativePhysicsAsset;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import org.jetbrains.annotations.Nullable;

/** One slot per shared player preparation. Every builder must hold its own preparation pin. */
final class PreparedPhysics implements AutoCloseable {
    private final PhysicsModelProto definition;
    private PhysicsBindPose bindPose;
    private NativePhysicsAsset asset;

    private PreparedPhysics(PhysicsModelProto definition, PhysicsBindPose bindPose) {
        this.definition = definition;
        this.bindPose = bindPose;
    }

    static @Nullable PreparedPhysics forTarget(RenderTargetView.AdmittedDefinition admitted,
        ModelResourcePurpose purpose) {
        return purpose == ModelResourcePurpose.FULL && admitted.physicsBindPose() != null
            ? new PreparedPhysics(admitted.definition().physicsUnsafe(), admitted.physicsBindPose()) : null;
    }

    synchronized NativePhysicsAsset borrow(GeoModel main) {
        if (asset == null) {
            asset = PhysicsSpecCompiler.compile(definition, bindPose, main);
            // Only failed attempts need the full declaration-order bone forest for a retry.
            bindPose = null;
        }
        return asset;
    }

    @Override
    public void close() {
        // The cache releases the preparation only after all builders and published targets have returned their pins.
        if (asset != null)
            asset.close();
    }
}
