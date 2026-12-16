package com.elfmcys.ysm.client.event;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController;
import com.elfmcys.ysm.model.service.ClientModelService;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.ClientPlayerNetworkEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

@Mod.EventBusSubscriber(value = Dist.CLIENT)
public class ClientLoggedEvent {

    @SubscribeEvent
    public static void onPlayerLoggedIn(ClientPlayerNetworkEvent.LoggingIn event) {
        var connection = event.getConnection();
        if (!YesSteveModel.isAvailable()) {
            YesSteveModel.sendUnavailableMessage();
            return;
        }
        ClientTrace.beginWorld((ClientLevel)event.getPlayer().level());
        ClientModelService.instance().beginConnection(connection);
    }

    @SubscribeEvent
    public static void onPlayerLoggedOut(ClientPlayerNetworkEvent.LoggingOut event) {
        var connection = event.getConnection();
        PhysicsDebugController.disconnected(connection);
        var player = event.getPlayer();
        if (player != null)
            ClientTrace.endWorld((ClientLevel)player.level());
        ClientModelService.current().ifPresent(service -> service.disconnect(connection));
    }
}
