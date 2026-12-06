package com.elfmcys.ysm.mixin.client;

import com.elfmcys.ysm.model.service.ClientModelService;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public abstract class ClientEntityPairingMixin {
    @Shadow
    private ClientLevel level;

    @Inject(method = "handleRemoveEntities", at = @At("TAIL"))
    private void ysm$closePairings(ClientboundRemoveEntitiesPacket packet, CallbackInfo ci) {
        // A cancelled or missing spawn may leave no entity to produce a leave event.
        ClientModelService.current().flatMap(ClientModelService::playerState).ifPresent(owner -> {
            packet.getEntityIds().forEach((int entityId) -> owner.entityRemoved(level, entityId));
        });
    }
}
