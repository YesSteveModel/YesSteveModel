package com.elfmcys.ysm.client.command.sub;

import com.elfmcys.ysm.command.sub.ModelCommand;
import com.elfmcys.ysm.model.service.ClientModelService;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

public final class ClientModelCommand {
    private ClientModelCommand() {}

    public static LiteralArgumentBuilder<CommandSourceStack> get() {
        return Commands.literal("model").then(Commands.literal("reload").executes(ctx -> reload()))
            .then(Commands.literal("errors").executes(ctx -> {
                ModelCommand.reportErrors("Local", ClientModelService.instance().lastLocalReport(),
                    line -> ctx.getSource().sendSystemMessage(Component.literal(line)));
                return Command.SINGLE_SUCCESS;
            }));
    }

    private static int reload() {
        var minecraft = Minecraft.getInstance();
        var player = minecraft.player;
        if (player == null) {
            return 0;
        }
        var connection = player.connection;
        if (connection.getConnection().isMemoryConnection()) {
            // The server command also invalidates the integrated server's previews on its own tick.
            return connection.sendUnsignedCommand("ysm model reload") ? Command.SINGLE_SUCCESS : 0;
        }

        player.sendSystemMessage(Component.literal("Reloading local model catalog..."));
        ClientModelService.instance().reloadLocalCatalog().thenAccept(result -> {
            var currentPlayer = minecraft.player;
            if (currentPlayer != null && currentPlayer.connection == connection) {
                ModelCommand.reportReload(result, "/ysmclient model errors", currentPlayer::sendSystemMessage);
            }
        });
        return Command.SINGLE_SUCCESS;
    }
}
