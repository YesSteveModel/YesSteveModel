package com.elfmcys.ysm.mixin.client;

import com.elfmcys.ysm.client.renderer.effects.EffectsFrameCoordinator;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Minecraft.class)
public class PanoramaMixin {
    @WrapOperation(method = "grabPanoramixScreenshot", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/GameRenderer;renderLevel(FJLcom/mojang/blaze3d/vertex/PoseStack;)V"))
    private void ysm$renderFace(GameRenderer renderer, float partialTick, long time, PoseStack pose,
        Operation<Void> original, @Local RenderTarget target) {
        try (var scope = EffectsFrameCoordinator.open(target)) {
            original.call(renderer, partialTick, time, pose);
        }
    }
}
