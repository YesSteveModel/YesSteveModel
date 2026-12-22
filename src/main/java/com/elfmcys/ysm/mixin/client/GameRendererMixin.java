package com.elfmcys.ysm.mixin.client;

import com.elfmcys.ysm.client.renderer.trace.RenderTrace;
import com.elfmcys.ysm.client.animation.AnimationParallelTicker;
import com.elfmcys.ysm.client.ClientRenderContext;
import com.elfmcys.ysm.client.renderer.effects.EffectsDevice;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameCoordinator;
import com.elfmcys.ysm.natives.NativeProfiler;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public class GameRendererMixin {
    @Unique
    private static boolean ysm$rendering;

    @WrapMethod(method = "render(FJZ)V")
    private void ysm$renderFrame(float partialTicks, long nanoTime, boolean renderLevel, Operation<Void> original) {
        // Even a nested menu render shares the caller's animation clock and upload budget.
        if (ysm$rendering) {
            original.call(partialTicks, nanoTime, renderLevel);
            return;
        }
        ysm$rendering = true;
        try {
            AnimationParallelTicker.beginFrame();
            boolean profile = false;
            try {
                RenderTrace.frame();
                EffectsDevice.beginFrame();
                profile = NativeProfiler.beginFrame();
                original.call(partialTicks, nanoTime, renderLevel);
            } finally {
                RenderTrace.leaveFrame();
                NativeProfiler.endFrame(profile);
            }
        } finally {
            ysm$rendering = false;
        }
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void ysm$shutdownEffects(CallbackInfo ci) {
        ClientRenderContext.shutdown();
    }

    @WrapOperation(method = {"render", "renderZoomed"}, require = 2, at = @At(value = "INVOKE",
        target = "Lnet/minecraft/client/renderer/GameRenderer;renderLevel(FJLcom/mojang/blaze3d/vertex/PoseStack;)V"))
    private void ysm$renderLevel(GameRenderer renderer, float partialTick, long time, PoseStack pose,
        Operation<Void> original) {
        try (var scope = EffectsFrameCoordinator.open()) {
            original.call(renderer, partialTick, time, pose);
        }
    }
}
