package com.elfmcys.ysm.client.command.sub;

import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.command.sub.CacheCommand;
import com.elfmcys.ysm.model.service.ClientModelService;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;

/** Uses the local-player boundary of ClientRootCommand, independently of server permissions. */
public final class ClientCacheCommand {
    private ClientCacheCommand() {}

    public static LiteralArgumentBuilder<CommandSourceStack> get() {
        return CacheCommand.tree("ysmclient", (source, all) -> {
            var minecraft = Minecraft.getInstance();
            var player = minecraft.player;
            if (player == null)
                return 0;
            try (var ignored = StorageTrace.use(ClientTrace.context())) {
                return ClientModelService.instance().cacheCommands().schedule(all, () -> minecraft.player == player,
                    player::sendSystemMessage, player::sendSystemMessage);
            } catch (RuntimeException failure) {
                if (minecraft.player == player)
                    player.sendSystemMessage(Component.translatable("commands.ysm.cache.failure", "cache",
                        com.elfmcys.ysm.model.domain.PublicFailure.summary(failure)));
                return 0;
            }
        });
    }
}
