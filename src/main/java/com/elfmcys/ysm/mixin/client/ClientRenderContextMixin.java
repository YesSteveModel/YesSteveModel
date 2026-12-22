package com.elfmcys.ysm.mixin.client;

import com.elfmcys.ysm.client.ClientRenderContext;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public class ClientRenderContextMixin {
    @Inject(method = "runTick", at = @At("HEAD"))
    private void ysm$checkRenderContext(boolean renderLevel, CallbackInfo ci) {
        if (ClientRenderContext.generation() != 0)
            ClientRenderContext.check();
    }
}
