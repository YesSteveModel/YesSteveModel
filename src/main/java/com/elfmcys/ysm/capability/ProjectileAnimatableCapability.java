package com.elfmcys.ysm.capability;

import com.elfmcys.ysm.client.entity.CustomProjectileEntity;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import it.unimi.dsi.fastutil.ints.Int2FloatMaps;
import it.unimi.dsi.fastutil.ints.Int2FloatOpenHashMap;
import java.util.Objects;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import org.jetbrains.annotations.Nullable;

@OnlyIn(Dist.CLIENT)
public class ProjectileAnimatableCapability extends CustomProjectileEntity {
    // These values belong to the selected operation even while another model runs.
    private @Nullable Int2FloatOpenHashMap roamingValues;

    public ProjectileAnimatableCapability(Projectile projectile) {
        super(projectile);
    }

    @Override
    protected boolean worldSubjectSamplePublisher(Projectile subject) {
        return true;
    }

    void assignModel(@Nullable ModelId model, Int2FloatOpenHashMap initialValues) {
        world.join();
        var operation = isAssigned() && Objects.equals(getModelHash(), model) ? selectionOperation() : new Object();
        selectModel(model, "", operation);
        roamingValues = initialValues;
        if (installedForSelection(operation)) {
            var fields = getExpressionRuntime().metadata().orElseThrow().roamingFields();
            getExpressionRuntime().applyRoamingFull(RoamingPayloads.fromNetwork(initialValues, fields));
        }
    }

    void revokeModel() {
        try {
            revokeAssignment();
        } finally {
            roamingValues = null;
        }
    }

    @Override
    protected @Nullable Runnable prepareRoleInstallation(ModelRenderTarget target,
        EntityExpressionRuntime.PreparedInstallation prepared) {
        prepared.initializeRoaming(
            RoamingPayloads.fromNetwork(roamingValues == null ? Int2FloatMaps.EMPTY_MAP : roamingValues,
                animationStore(target).metadata().roamingFields()));
        return null;
    }
}
