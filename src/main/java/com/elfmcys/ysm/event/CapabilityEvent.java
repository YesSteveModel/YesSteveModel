package com.elfmcys.ysm.event;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.capability.AuthModelsCapability;
import com.elfmcys.ysm.capability.AuthModelsCapabilityProvider;
import com.elfmcys.ysm.capability.ClientLazyCapabilityProvider;
import com.elfmcys.ysm.capability.EntityModelInfoCapability;
import com.elfmcys.ysm.capability.ModelInfoCapability;
import com.elfmcys.ysm.capability.ModelInfoCapabilityProvider;
import com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider;
import com.elfmcys.ysm.capability.ProjectileAnimatableCapabilityProvider;
import com.elfmcys.ysm.capability.ProjectileModelInfoCapabilityProvider;
import com.elfmcys.ysm.capability.VehicleAnimatableCapabilityProvider;
import com.elfmcys.ysm.capability.VehicleModelInfoCapabilityProvider;
import com.elfmcys.ysm.config.ServerConfig;
import com.elfmcys.ysm.model.ModelRuntime;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.service.ServerModelService;
import com.elfmcys.ysm.network.NetworkHandler;
import com.elfmcys.ysm.network.forge.PlayerStateHandler;
import com.elfmcys.ysm.network.forge.SessionProtocolHandler;

import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.event.AttachCapabilitiesEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.EntityJoinLevelEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;

@Mod.EventBusSubscriber
@SuppressWarnings("removal")
public final class CapabilityEvent {
    private static final ResourceLocation MODEL_INFO_CAP = new ResourceLocation(YesSteveModel.MOD_ID, "model_id");
    private static final ResourceLocation PROJECTILE_MODEL_INFO_CAP =
        new ResourceLocation(YesSteveModel.MOD_ID, "projectile_model_id");
    private static final ResourceLocation VEHICLE_MODEL_INFO_CAP =
        new ResourceLocation(YesSteveModel.MOD_ID, "vehicle_model_id");
    private static final ResourceLocation AUTH_MODELS_CAP = new ResourceLocation(YesSteveModel.MOD_ID, "own_models");
    private static final ResourceLocation ANIMATABLE_CAP = new ResourceLocation(YesSteveModel.MOD_ID, "animatable");
    private static final ResourceLocation PROJECTILE_ANIMATABLE_CAP =
        new ResourceLocation(YesSteveModel.MOD_ID, "projectile_animatable");
    private static final ResourceLocation VEHICLE_ANIMATABLE_CAP =
        new ResourceLocation(YesSteveModel.MOD_ID, "vehicle_animatable");
    private static final ResourceLocation CLIENT_LAZY_CAP = new ResourceLocation(YesSteveModel.MOD_ID, "client_lazy");

    @SubscribeEvent
    @SuppressWarnings("resource")
    public static void onAttachCapabilityEvent(AttachCapabilitiesEvent<Entity> event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }

        Entity entity = event.getObject();
        if (entity instanceof Player player) {
            if (!entity.level().isClientSide()
                && !player.getCapability(ModelInfoCapabilityProvider.MODEL_INFO_CAP).isPresent()
                && !event.getCapabilities().containsKey(MODEL_INFO_CAP)) {
                event.addCapability(MODEL_INFO_CAP, new ModelInfoCapabilityProvider());
            }
            if (!player.getCapability(AuthModelsCapabilityProvider.AUTH_MODELS_CAP).isPresent()
                && !event.getCapabilities().containsKey(AUTH_MODELS_CAP)) {
                event.addCapability(AUTH_MODELS_CAP, new AuthModelsCapabilityProvider());
            }

        } else if (entity instanceof Projectile) {
            if (!entity.level().isClientSide()
                && !entity.getCapability(ProjectileModelInfoCapabilityProvider.CAP).isPresent()
                && !event.getCapabilities().containsKey(PROJECTILE_MODEL_INFO_CAP)) {
                event.addCapability(PROJECTILE_MODEL_INFO_CAP, new ProjectileModelInfoCapabilityProvider());
            }
        } else {
            if (!entity.level().isClientSide()
                && !entity.getCapability(VehicleModelInfoCapabilityProvider.CAP).isPresent()
                && !event.getCapabilities().containsKey(VEHICLE_MODEL_INFO_CAP)) {
                event.addCapability(VEHICLE_MODEL_INFO_CAP, new VehicleModelInfoCapabilityProvider());
            }
        }

        if (FMLEnvironment.dist == Dist.CLIENT && entity.level().isClientSide()) {
            // 客户端玩家
            if (entity instanceof AbstractClientPlayer clientPlayer
                && !clientPlayer.getCapability(PlayerAnimatableCapabilityProvider.CAP).isPresent()
                && !event.getCapabilities().containsKey(ANIMATABLE_CAP)) {
                event.addCapability(ANIMATABLE_CAP, new PlayerAnimatableCapabilityProvider(clientPlayer));
                return;
            }

            // 客户端懒加载 cap
            if (!entity.getCapability(ClientLazyCapabilityProvider.CAP).isPresent()
                && !event.getCapabilities().containsKey(CLIENT_LAZY_CAP)) {
                var vehicleAnimatable = new VehicleAnimatableCapabilityProvider(entity);
                event.addCapability(VEHICLE_ANIMATABLE_CAP, vehicleAnimatable);

                ProjectileAnimatableCapabilityProvider projectileAnimatable = null;
                if (entity instanceof Projectile projectile) {
                    projectileAnimatable = new ProjectileAnimatableCapabilityProvider(projectile);
                    event.addCapability(PROJECTILE_ANIMATABLE_CAP, projectileAnimatable);
                }

                event.addCapability(CLIENT_LAZY_CAP,
                    new ClientLazyCapabilityProvider(vehicleAnimatable, projectileAnimatable));
            }
        }
    }

    @SubscribeEvent
    public static void onPlayerCloned(PlayerEvent.Clone event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }
        event.getOriginal().reviveCaps();
        try {
            getModelInfoCap(event.getEntity())
                .ifPresent(target -> getModelInfoCap(event.getOriginal()).ifPresent(target::moveFrom));
            getAuthModelsCap(event.getEntity())
                .ifPresent(target -> getAuthModelsCap(event.getOriginal()).ifPresent(target::copyFrom));
        } finally {
            event.getOriginal().invalidateCaps();
        }
    }

    @SubscribeEvent
    public static void onTrackingPlayer(PlayerEvent.StartTracking event) {
        if (!YesSteveModel.isAvailable() || !(event.getEntity() instanceof ServerPlayer observer)
            || !(event.getTarget() instanceof ServerPlayer subject))
            return;
        ServerModelService.current().ifPresent(service -> service.startPlayerTracking(subject, observer));
    }

    @SubscribeEvent
    public static void onStopTracking(PlayerEvent.StopTracking event) {
        if (YesSteveModel.isAvailable() && event.getEntity() instanceof ServerPlayer observer)
            ServerModelService.current().ifPresent(service -> service.stopModelTracking(event.getTarget(), observer));
    }

    @SubscribeEvent
    public static void onEntityJoinWorld(EntityJoinLevelEvent event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }
        if (event.getEntity() instanceof ServerPlayer serverPlayer) {
            getModelInfoCap(serverPlayer).ifPresent(modelInfoCap -> {
                if (!NetworkHandler.isPlayerChannelPresent(serverPlayer) && !modelInfoCap.isMandatory()) {
                    modelInfoCap.consumeDirty();
                    return;
                }
                modelInfoCap.stopAnimation(serverPlayer);
                PlayerStateHandler.sendEntityInitial(serverPlayer);
                PlayerStateHandler.sendFlags(serverPlayer, serverPlayer);
            });
        }
    }

    public static void onServerEntityTick(Entity entity) {
        if (!YesSteveModel.isAvailable())
            return;
        if (entity instanceof ServerPlayer player) {
            SessionProtocolHandler.onPlayerEntityTick(player);
            return;
        }
        var capability = EntityModelInfoCapability.find(entity);
        if (capability == null || !(capability.getOwnerModelId() instanceof PublishedModelId.Model))
            return;
        ServerModelService.current().ifPresent(service -> {
            if (capability.recover(service.catalog().orElseThrow().catalog()))
                service.broadcastEntityModel(entity);
        });
    }

    /**
     * 同步客户端服务端数据
     */
    @SubscribeEvent
    public static void onServerTick(TickEvent.ServerTickEvent event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }
        if (event.phase == TickEvent.Phase.END) {
            var players = event.getServer().getPlayerList().getPlayers();
            var lowBandwidthUsage = ServerConfig.LOW_BANDWIDTH_USAGE.get();
            for (ServerPlayer player : players) {
                getModelInfoCap(player).ifPresent(cap -> {
                    if (!NetworkHandler.isPlayerChannelPresent(player) && !cap.isMandatory()) {
                        cap.consumeDirty();
                        return;
                    }
                    if (cap.consumeDirty())
                        PlayerStateHandler.publishSelection(player);
                    if (cap.consumeFlagsDirty())
                        PlayerStateHandler.broadcastFlags(player);
                    cap.getPropertiesTracker().tick(player, true, lowBandwidthUsage);
                });
            }
            ServerModelService.current().ifPresent(service -> {
                if (FMLEnvironment.dist == Dist.DEDICATED_SERVER) {
                    var system = ModelRuntime.system();
                    system.tickCatalog();
                    system.tickStorage();
                    system.tickServerRuntime();
                }
                service.tick();
            });
        }
    }

    public static void onProjectileSetOwner(Projectile projectile, ServerPlayer owner) {
        projectile.getCapability(ProjectileModelInfoCapabilityProvider.CAP)
            .ifPresent(capability -> assignEntityModel(projectile, owner, capability));
    }

    public static void onVehicleSetModel(Entity vehicle, ServerPlayer owner) {
        vehicle.getCapability(VehicleModelInfoCapabilityProvider.CAP)
            .ifPresent(capability -> assignEntityModel(vehicle, owner, capability));
    }

    private static void assignEntityModel(Entity entity, ServerPlayer owner, EntityModelInfoCapability capability) {
        var service = ServerModelService.current().orElse(null);
        var source = getModelInfoCap(owner).orElse(null);
        if (service == null || source == null || source.selection() == null
            || !NetworkHandler.isPlayerChannelPresent(owner) && !source.isMandatory())
            return;
        var model = source.getModelId();
        CatalogLocation location = null;
        if (model instanceof PublishedModelId.Model ordinary) {
            var record = service.catalog().orElseThrow().catalog().byModelId().get(ordinary.hash());
            // A published removal can precede the owner's next entity tick.
            location = record == null ? source.selectionLocation() : record.location();
        }
        if (capability.assign(model, location, source.getMolangVars().orElseThrow()))
            service.broadcastEntityModel(entity);
    }

    private static LazyOptional<ModelInfoCapability> getModelInfoCap(Player player) {
        return player.getCapability(ModelInfoCapabilityProvider.MODEL_INFO_CAP);
    }

    private static LazyOptional<AuthModelsCapability> getAuthModelsCap(Player player) {
        return player.getCapability(AuthModelsCapabilityProvider.AUTH_MODELS_CAP);
    }

}
