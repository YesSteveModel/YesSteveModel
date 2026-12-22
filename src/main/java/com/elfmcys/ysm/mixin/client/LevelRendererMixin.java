package com.elfmcys.ysm.mixin.client;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameCoordinator;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.LevelRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Slice;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;

@Mixin(GameRenderer.class)
public class LevelRendererMixin {
    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void ysm$claimWorld(CallbackInfo ci, @Share("effects") LocalRef<EffectsFrameCoordinator> scope) {
        scope.set(EffectsFrameCoordinator.claim());
    }

    @WrapOperation(method = "renderLevel", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/LevelRenderer;renderLevel(Lcom/mojang/blaze3d/vertex/PoseStack;FJZLnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/GameRenderer;Lnet/minecraft/client/renderer/LightTexture;Lorg/joml/Matrix4f;)V"))
    private void renderWorld(LevelRenderer level, PoseStack pose, float partialTicks, long finishTime, boolean outline,
        Camera camera, GameRenderer renderer, LightTexture light, Matrix4f projection, Operation<Void> original,
        @Share("effects") LocalRef<EffectsFrameCoordinator> scope) {
        if (!YesSteveModel.isAvailable()) {
            original.call(level, pose, partialTicks, finishTime, outline, camera, renderer, light, projection);
            return;
        }
        EffectsFrameCoordinator.renderWorld(scope.get(), pose.last().pose(), projection, camera, renderer.getDepthFar(),
            partialTicks,
            () -> original.call(level, pose, partialTicks, finishTime, outline, camera, renderer, light, projection));
    }

    // Both hand paths join here. A TAIL injection would race Oculus' color conversion.
    @Inject(method = "renderLevel", slice = @Slice(from = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/GameRenderer;renderItemInHand(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/Camera;F)V")),
        at = @At(value = "INVOKE", target = "Lnet/minecraft/util/profiling/ProfilerFiller;pop()V"), allow = 1)
    private void ysm$afterHand(CallbackInfo ci, @Share("effects") LocalRef<EffectsFrameCoordinator> scope) {
        if (scope.get() != null)
            scope.get().stageB();
    }
}
