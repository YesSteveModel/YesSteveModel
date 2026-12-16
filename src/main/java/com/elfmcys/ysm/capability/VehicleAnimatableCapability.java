package com.elfmcys.ysm.capability;

import com.elfmcys.ysm.client.entity.CustomVehicleEntity;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import dev.semaweave.RoamingPayload;
import it.unimi.dsi.fastutil.ints.Int2FloatMaps;
import it.unimi.dsi.fastutil.ints.Int2FloatOpenHashMap;
import java.util.List;
import java.util.Objects;
import net.minecraft.world.entity.Entity;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import org.jetbrains.annotations.Nullable;

@OnlyIn(Dist.CLIENT)
public class VehicleAnimatableCapability extends CustomVehicleEntity {
    // These values belong to the selected operation even while another model runs.
    private @Nullable Int2FloatOpenHashMap roamingValues;

    public VehicleAnimatableCapability(Entity entity) {
        super(entity);
    }

    @Override
    protected boolean worldSubjectSamplePublisher(Entity subject) {
        return !(subject instanceof net.minecraft.world.entity.player.Player
            || subject instanceof net.minecraft.world.entity.projectile.Projectile);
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

    /** Applies an export in its source model's namespace, retaining it only for the operation that owns it. */
    public void adoptRoamingChanges(RoamingPayload changes, List<String> sourceFields, PublishedModelId source) {
        waitForAsyncUpdate();
        var target = getModelRenderTarget();
        if (target == null || !target.publishedId().equals(source))
            return;
        var values = RoamingPayloads.toNetwork(changes, sourceFields);
        var metadata = getExpressionRuntime().metadata().orElseThrow();
        getExpressionRuntime().applyRoamingPatch(RoamingPayloads.fromNetwork(values, metadata.roamingFields()));
        if (roamingValues != null && installedForSelection(selectionOperation()))
            roamingValues.putAll(values);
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
