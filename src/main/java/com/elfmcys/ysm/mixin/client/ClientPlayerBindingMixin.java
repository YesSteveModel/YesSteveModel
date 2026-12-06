package com.elfmcys.ysm.mixin.client;

import com.elfmcys.ysm.network.forge.ClientNetworkIngress;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public abstract class ClientPlayerBindingMixin {
    @Shadow
    @Final
    private Minecraft minecraft;

    @Shadow
    @Final
    private Connection connection;

    @Inject(method = {"handleLogin", "handleRespawn"}, at = @At("HEAD"))
    private void ysm$awaitPlayerBinding(CallbackInfo ci) {
        if (!minecraft.isSameThread())
            ClientNetworkIngress.awaitPlayerBinding(connection);
    }

    @Inject(method = {"handleLogin", "handleRespawn"}, at = @At("RETURN"))
    private void ysm$applyPlayerBinding(CallbackInfo ci) {
        ClientNetworkIngress.applyPlayerBinding(connection, minecraft.player);
    }
}
