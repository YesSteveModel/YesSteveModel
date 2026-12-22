package com.elfmcys.ysm.client.event;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.event.api.SpecialPlayerRenderEvent;
import com.elfmcys.ysm.model.catalog.builtin.BuiltinPlayerSkin;
import com.mojang.authlib.minecraft.MinecraftProfileTexture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.Map;

@Mod.EventBusSubscriber(value = Dist.CLIENT)
@SuppressWarnings("removal")
public class VanillaPlayerRenderEvent {
    private static final ResourceLocation STEVE_SKIN_LOCATION =
        new ResourceLocation("textures/entity/player/wide/steve.png");
    private static final ResourceLocation ALEX_SKIN_LOCATION =
        new ResourceLocation("textures/entity/player/slim/alex.png");

    @SubscribeEvent
    public static void onRenderPlayer(SpecialPlayerRenderEvent event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }
        Player player = event.getPlayer();
        var skin = BuiltinPlayerSkin.select(event.getModelId());
        if (skin != null && player instanceof AbstractClientPlayer) {
            AbstractClientPlayer clientPlayer = (AbstractClientPlayer)player;
            ResourceLocation location;
            Minecraft minecraft = Minecraft.getInstance();
            Map<MinecraftProfileTexture.Type, MinecraftProfileTexture> map =
                minecraft.getSkinManager().getInsecureSkinInformation(clientPlayer.getGameProfile());
            if (map.containsKey(MinecraftProfileTexture.Type.SKIN)) {
                location = minecraft.getSkinManager().registerTexture(map.get(MinecraftProfileTexture.Type.SKIN),
                    MinecraftProfileTexture.Type.SKIN);
            } else {
                location = skin == BuiltinPlayerSkin.STEVE ? STEVE_SKIN_LOCATION : ALEX_SKIN_LOCATION;
            }
            event.setTextureLocationOverride(location);
        }
    }

}
