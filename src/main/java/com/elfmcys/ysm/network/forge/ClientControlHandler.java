package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.network.NetworkHandler;
import com.elfmcys.ysm.network.NetworkTrace;
import com.elfmcys.ysm.network.protocol.ExpressionProtocol;
import com.elfmcys.ysm.network.protocol.MessageDirection;
import com.elfmcys.ysm.proto.network.ConfigActionEventProto;
import java.util.function.Supplier;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraftforge.network.NetworkEvent;

/** Keeps client capability types out of common handler verification on dedicated servers. */
@OnlyIn(Dist.CLIENT)
final class ClientControlHandler {
    private ClientControlHandler() {}

    static void handleConfigAction(ConfigActionEventProto message, Supplier<NetworkEvent.Context> contextSupplier) {
        var context = contextSupplier.get();
        if (ExpressionProtocol.validConfigAction(message.action()))
            ClientNetworkIngress.submitState(context.getNetworkManager(), message,
                (protocol, owner, trace) -> owner.configAction(message, trace));
        else
            NetworkTrace.dropped(NetworkHandler.receiveTrace(context), MessageDirection.SERVER_TO_CLIENT, message,
                "invalid-config-action");
        context.setPacketHandled(true);
    }
}
