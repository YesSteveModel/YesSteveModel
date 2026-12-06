package com.elfmcys.ysm.network.forge;

import net.minecraft.server.level.ServerPlayer;

/** The server game listener counts the vanilla player bindings on its connection. */
public interface ServerPlayerBinding {
    long ysm$playerInstanceId();

    static long instanceId(ServerPlayer player) {
        return ((ServerPlayerBinding)player.connection).ysm$playerInstanceId();
    }
}
