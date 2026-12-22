package com.elfmcys.ysm.model.resource.client.data;

import com.elfmcys.ysm.format.schema.model.views.ModelInfoView;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.NotNull;

import java.util.Objects;

public record ModelRenderTargetBuildInput(String renderTargetId, RenderTargetData target, CommonAssetData assets,
    AnimationStore animationStore, @NotNull ModelInfoView info, CommonAssetData armAssets,
    AnimationStore armAnimationStore, AutoCloseable preparedOwner,
    java.util.Map<String, com.elfmcys.ysm.model.resource.client.render.DefaultAnimationRuntime.Source> defaultSources,
    com.elfmcys.ysm.model.resource.client.ModelRenderTarget.StateIdentity stateIdentity,
    @Nullable ModelRenderTarget.Physics physics, ModelRenderTarget.Effects effects) {
    public ModelRenderTargetBuildInput(String targetId, RenderTargetData target, CommonAssetData assets,
        AnimationStore animationStore, ModelInfoView info) {
        this(targetId, target, assets, animationStore, info, null, null, animationStore, java.util.Map.of(), null, null,
            ModelRenderTarget.Effects.EMPTY);
    }

    public ModelRenderTargetBuildInput {
        if (Objects.requireNonNull(renderTargetId, "renderTargetId").isBlank()) {
            throw new IllegalArgumentException("Render target id cannot be blank");
        }
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(assets, "assets");
        Objects.requireNonNull(animationStore, "animationStore");
        Objects.requireNonNull(info, "info");
        Objects.requireNonNull(preparedOwner, "preparedOwner");
        defaultSources = java.util.Map.copyOf(defaultSources);
    }
}
