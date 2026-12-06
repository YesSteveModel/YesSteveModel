package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.model.service.ServerModelService;
import com.elfmcys.ysm.model.session.server.ServerModelSession;
import com.elfmcys.ysm.network.NetworkTrace;
import com.elfmcys.ysm.network.protocol.MessageDirection;
import java.util.UUID;
import java.util.function.Consumer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;
import org.jetbrains.annotations.Nullable;
import us.hebi.quickbuf.ProtoMessage;

/** Keeps state and control actions tied to the session that received their frame. */
final class ServerGameplayIngress {
    private ServerGameplayIngress() {}

    static void enqueue(NetworkEvent.Context context, ServerPlayer sender, @Nullable TraceContext trace,
        @Nullable UUID peer, ProtoMessage<?> message, Consumer<ServerModelSession> action) {
        var connection = context.getNetworkManager();
        var service = ServerModelService.current().orElse(null);
        var session = service == null ? null : service.session(sender, connection).orElse(null);
        if (session == null) {
            dropped(trace, peer, message, "missing-session");
            return;
        }
        context.enqueueWork(() -> {
            if (!service.runIfCurrent(sender, connection, session, () -> {
                if (sender.connection.player != sender)
                    dropped(trace, peer, message, "retired-subject");
                else if (session.active())
                    action.accept(session);
                else
                    dropped(trace, peer, message, "inactive-session");
            }))
                dropped(trace, peer, message, "retired-connection");
        });
    }

    static void dropped(@Nullable TraceContext trace, @Nullable UUID peer, ProtoMessage<?> message, String reason) {
        NetworkTrace.dropped(trace, MessageDirection.CLIENT_TO_SERVER, message, reason, peer);
    }
}
