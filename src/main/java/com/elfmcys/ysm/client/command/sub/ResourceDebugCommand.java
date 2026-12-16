package com.elfmcys.ysm.client.command.sub;

import com.elfmcys.ysm.util.ResourceDiagnostics;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

import java.util.Locale;

public final class ResourceDebugCommand {
    private ResourceDebugCommand() {}

    public static LiteralArgumentBuilder<CommandSourceStack> get() {
        var dump = Commands.literal("dump");
        for (var kind : ResourceDiagnostics.Kind.values()) {
            dump.then(Commands.literal(kind.name().toLowerCase(Locale.ROOT)).executes(context -> {
                var count = ResourceDiagnostics.dump(kind);
                context.getSource().sendSuccess(() -> Component.literal("YSM resource dump "
                    + kind.name().toLowerCase(Locale.ROOT) + ": " + count + " live resources; see log"), false);
                return Command.SINGLE_SUCCESS;
            }));
        }
        return Commands.literal("resource").then(dump);
    }
}
