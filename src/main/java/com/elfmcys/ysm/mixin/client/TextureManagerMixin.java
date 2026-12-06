package com.elfmcys.ysm.mixin.client;

import com.elfmcys.ysm.client.texture.ResourceTexture;
import com.elfmcys.ysm.diagnostics.TextureTrace;
import com.elfmcys.ysm.util.ResourceDiagnostics;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.ResourceLocation;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;

@Mixin(TextureManager.class)
public class TextureManagerMixin {
    @Shadow
    @Final
    private Map<ResourceLocation, AbstractTexture> byPath;

    @Inject(
        method = "register(Lnet/minecraft/resources/ResourceLocation;Lnet/minecraft/client/renderer/texture/AbstractTexture;)V",
        at = @At("RETURN"))
    private void afterRegister(ResourceLocation id, AbstractTexture texture, CallbackInfo ci) {
        if ("ysm".equals(id.getNamespace())) {
            var installed = byPath.get(id);
            if (installed != null && installed != MissingTextureAtlasSprite.getTexture()) {
                ResourceDiagnostics.track(ResourceDiagnostics.Kind.TEXTURE, installed, id.toString());
                if (installed == texture && texture instanceof ResourceTexture resource)
                    resource.report(TextureTrace.REGISTERED);
            }
        }
    }

    @Inject(method = "safeClose", at = @At("RETURN"))
    private void afterClose(ResourceLocation id, AbstractTexture texture, CallbackInfo ci) {
        if ("ysm".equals(id.getNamespace())) {
            ResourceDiagnostics.untrack(ResourceDiagnostics.Kind.TEXTURE, texture);
            if (texture instanceof ResourceTexture resource)
                resource.report(TextureTrace.HOST_CLOSED);
        }
    }
}
