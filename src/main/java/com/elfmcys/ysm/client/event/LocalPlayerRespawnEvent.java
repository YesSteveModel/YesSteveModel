package com.elfmcys.ysm.client.event;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider;
import com.elfmcys.ysm.client.ClientTrace;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

@Mod.EventBusSubscriber(value = Dist.CLIENT)
public class LocalPlayerRespawnEvent {
    @SubscribeEvent
    public static void onFire(ClientPlayerNetworkEvent.Clone event) {
        if (!YesSteveModel.isAvailable()) {
            return;
        }
        ClientTrace.beginWorld((ClientLevel)event.getNewPlayer().level());
        event.getOldPlayer().reviveCaps();
        try {
            event.getOldPlayer().getCapability(PlayerAnimatableCapabilityProvider.CAP).ifPresent(previous -> {
                previous.waitForAsyncUpdate();
                event.getNewPlayer().getCapability(PlayerAnimatableCapabilityProvider.CAP)
                    .ifPresent(next -> next.setDisabled(previous.isDisabled()));
            });
        } finally {
            event.getOldPlayer().invalidateCaps();
        }
    }
}
