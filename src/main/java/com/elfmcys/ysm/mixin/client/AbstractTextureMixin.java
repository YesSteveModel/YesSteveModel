package com.elfmcys.ysm.mixin.client;

import com.elfmcys.ysm.model.resource.client.render.BaseTexture;
import net.minecraft.client.renderer.texture.AbstractTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AbstractTexture.class)
public class AbstractTextureMixin implements BaseTexture.Host {
    @Shadow
    protected int id;
    @Unique
    private volatile long ysm$revision;

    // Releasing and reloading one texture may recycle its numeric name before the world finishes.
    @Inject(method = "releaseId", at = @At("HEAD"))
    private void ysm$invalidateTexture(CallbackInfo ci) {
        ysm$revision++;
    }

    @Override
    public int ysm$textureName() {
        return id;
    }

    @Override
    public long ysm$textureRevision() {
        return ysm$revision;
    }
}
