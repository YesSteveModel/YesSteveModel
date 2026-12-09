package com.elfmcys.ysm.mixin.client;

import com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ClientPacketListener.class)
abstract class ClientPlayerPhysicsPacketsMixin {
    @WrapOperation(method = "handleMovePlayer",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/player/Player;setPos(DDD)V"))
    private void ysm$acceptLocalTeleport(Player player, double x, double y, double z, Operation<Void> original) {
        original.call(player, x, y, z);
        player.getCapability(PlayerAnimatableCapabilityProvider.CAP).ifPresent(owner -> owner.physicsLocalTeleport());
    }

    @WrapOperation(method = {"handleMoveEntity", "handleTeleportEntity"},
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/Entity;lerpTo(DDDFFIZ)V"))
    private void ysm$acceptRemoteTarget(Entity entity, double x, double y, double z, float yaw, float pitch, int steps,
        boolean teleport, Operation<Void> original) {
        if (!(entity instanceof RemotePlayer player)) {
            original.call(entity, x, y, z, yaw, pitch, steps, teleport);
            return;
        }
        var owner = player.getCapability(PlayerAnimatableCapabilityProvider.CAP).orElse(null);
        var target = owner == null ? null : owner.physicsDiscontinuityTarget(x, y, z);
        original.call(entity, x, y, z, yaw, pitch, steps, teleport);
        if (target != null)
            owner.physicsRemoteTargetAccepted(target);
    }
}
