package com.elfmcys.ysm.client.event;

import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.client.animation.AnimationParallelTicker;
import com.elfmcys.ysm.client.gui.ModelScreen;
import com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider;
import com.elfmcys.ysm.capability.ProjectileAnimatableCapabilityProvider;
import com.elfmcys.ysm.capability.VehicleAnimatableCapabilityProvider;
import com.elfmcys.ysm.model.service.ClientModelService;
import com.elfmcys.ysm.util.AnimatableCacheUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.event.entity.EntityLeaveLevelEvent;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.event.level.LevelEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

@Mod.EventBusSubscriber(value = Dist.CLIENT)
public class EntityLoadEvent {
    public static void joined(ClientLevel level, Entity entity) {
        if (level.getEntity(entity.getId()) != entity)
            return;
        if (entity instanceof LocalPlayer player)
            player.getCapability(PlayerAnimatableCapabilityProvider.CAP).ifPresent(capability -> capability.joined());
        ClientModelService.current().flatMap(ClientModelService::playerState)
            .ifPresent(owner -> owner.joined(level, entity));
    }

    public static void joinCancelled(ClientLevel level, int entityId) {
        ClientModelService.current().flatMap(ClientModelService::playerState)
            .ifPresent(owner -> owner.joinCancelled(level, entityId));
    }

    @SubscribeEvent
    public static void onEntityLeaveWorld(final EntityLeaveLevelEvent event) {
        if (!(event.getLevel() instanceof ClientLevel level))
            return;
        var entity = event.getEntity();
        if (entity instanceof LocalPlayer player)
            RegisterEntityRenderersEvent.releaseFirstPersonArm(player);
        if (entity instanceof Player player)
            PlayerAnimatableCapabilityProvider.retireExisting(player);
        entity.getCapability(ProjectileAnimatableCapabilityProvider.CAP).ifPresent(capability -> capability.retire());
        entity.getCapability(VehicleAnimatableCapabilityProvider.CAP).ifPresent(capability -> capability.retire());
        ClientModelService.current().flatMap(ClientModelService::playerState)
            .ifPresent(owner -> owner.left(level, entity));
    }

    @SubscribeEvent
    public static void onClientLevelUnload(LevelEvent.Unload event) {
        if (!(event.getLevel() instanceof ClientLevel level))
            return;
        ClientTrace.endWorld(level);
        ModelScreen.unload(level);
        var player = Minecraft.getInstance().player;
        if (player != null && player.level() == level)
            RegisterEntityRenderersEvent.releaseFirstPersonArm(player);
        // Retire existing owners without resolving lazy capabilities for otherwise unused entities.
        AnimationParallelTicker.retireLevel(level);
        ClientModelService.current().flatMap(ClientModelService::playerState).ifPresent(owner -> owner.unload(level));
        AnimatableCacheUtil.ENTITIES_CACHE.invalidateAll();
    }

}
