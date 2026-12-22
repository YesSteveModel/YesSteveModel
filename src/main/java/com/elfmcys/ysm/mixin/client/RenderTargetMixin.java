package com.elfmcys.ysm.mixin.client;

import com.elfmcys.ysm.client.renderer.effects.EffectMainTarget;
import com.mojang.blaze3d.pipeline.RenderTarget;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(RenderTarget.class)
public class RenderTargetMixin implements EffectMainTarget.Storage {
    @Unique
    private static long ysm$nextGeneration;
    @Unique
    private long ysm$generation;

    // A same-size resize can recycle every GL name. Assign generations only to inspected storage.
    @Inject(method = "destroyBuffers", at = @At("HEAD"))
    private void ysm$invalidateStorage(CallbackInfo ci) {
        ysm$generation = 0;
    }

    @Override
    public long ysm$storageGeneration() {
        if (ysm$generation == 0)
            ysm$generation = ++ysm$nextGeneration;
        return ysm$generation;
    }
}
