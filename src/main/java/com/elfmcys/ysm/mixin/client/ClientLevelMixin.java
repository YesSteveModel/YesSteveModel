package com.elfmcys.ysm.mixin.client;

import com.elfmcys.ysm.client.event.EntityLoadEvent;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
public abstract class ClientLevelMixin {
    @Inject(method = "addEntity(ILnet/minecraft/world/entity/Entity;)V", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/entity/Entity;onAddedToWorld()V", shift = At.Shift.AFTER, remap = false))
    private void ysm$joined(int entityId, Entity entity, CallbackInfo ci) {
        EntityLoadEvent.joined((ClientLevel)(Object)this, entity);
    }

    @Inject(method = "addEntity(ILnet/minecraft/world/entity/Entity;)V", at = @At(value = "RETURN", ordinal = 0))
    private void ysm$joinCancelled(int entityId, Entity entity, CallbackInfo ci) {
        EntityLoadEvent.joinCancelled((ClientLevel)(Object)this, entityId);
    }
}
