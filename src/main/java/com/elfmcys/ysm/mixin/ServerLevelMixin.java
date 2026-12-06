package com.elfmcys.ysm.mixin;

import com.elfmcys.ysm.event.CapabilityEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerLevel.class)
public abstract class ServerLevelMixin {
    @Inject(method = "tickNonPassenger",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;tick()V"))
    private void beforeEntityTick(Entity entity, CallbackInfo callback) {
        CapabilityEvent.onServerEntityTick(entity);
    }

    @Inject(method = "tickPassenger",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;rideTick()V"))
    private void beforePassengerTick(Entity vehicle, Entity passenger, CallbackInfo callback) {
        CapabilityEvent.onServerEntityTick(passenger);
    }
}
