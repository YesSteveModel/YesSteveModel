package com.elfmcys.ysm.client.command.sub;

import com.elfmcys.ysm.command.sub.ModelCommand;
import com.elfmcys.ysm.diagnostics.TraceText;
import com.elfmcys.ysm.format.schema.model.TextureDimensions;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.ModelScanReport;
import com.elfmcys.ysm.model.domain.ModelScanWarning;
import com.elfmcys.ysm.model.resource.client.ModelTextureLimit;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.session.client.state.ActivationSnapshot;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.function.Consumer;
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
                var service = ClientModelService.instance();
                Consumer<String> feedback = line -> ctx.getSource().sendSystemMessage(Component.literal(line));
                reportLocal(service.catalogProjection().localState().snapshot(), feedback);
                service.modelSession().flatMap(ClientModelSession::activationSnapshot)
                    .ifPresent(remote -> reportRemote(remote, feedback));
                return Command.SINGLE_SUCCESS;
            }));
    }

    static void reportLocal(CatalogSnapshot catalog, Consumer<String> feedback) {
        var rejected = new HashSet<String>();
        var errors = new ArrayList<String>();
        for (var record : catalog.byModelId().values()) {
            var view = record.binding().content().modelFile();
            if (!ModelTextureLimit.allows(view)) {
                var source = record.location().value();
                rejected.add(source);
                errors.add(deviceError(source, view.largestTexture()));
            }
        }
        var report = catalog.report();
        if (!rejected.isEmpty()) {
            var warnings = report.warnings().stream()
                .filter(w -> w.kind() != ModelScanWarning.Kind.LARGE_TEXTURE || !rejected.contains(w.source()))
                .toList();
            report = new ModelScanReport(report.startedAt(), report.completedAt(), report.errors(), warnings);
        }
        ModelCommand.reportErrors("Local", report, feedback);
        feedback.accept("Local device: " + errors.size() + " error(s).");
        errors.forEach(feedback);
    }

    static void reportRemote(ActivationSnapshot remote, Consumer<String> feedback) {
        var errors = new ArrayList<String>();
        var warnings = new ArrayList<String>();
        for (var state : remote.entries().values()) {
            if (!(state instanceof ActivationSnapshot.Ready ready) || !ready.publication().runtimeContentAllowed())
                continue;
            var view = ready.record().binding().content().modelFile();
            var path = ready.publication().path().value();
            if (!ModelTextureLimit.allows(view)) {
                errors.add(deviceError(path, view.largestTexture()));
            } else {
                for (var texture : view.largeTextures())
                    warnings.add(describe(path, texture) + ": Texture edge exceeds " + TextureDimensions.WARNING_EDGE);
            }
        }
        feedback.accept("Remote models: " + errors.size() + " error(s), " + warnings.size() + " warning(s).");
        errors.forEach(feedback);
        warnings.forEach(feedback);
    }

    private static String deviceError(String path, TextureDimensions texture) {
        return describe(path, texture) + ": Model unavailable, texture edge exceeds device limit "
            + ModelTextureLimit.maximum();
    }

    private static String describe(String path, TextureDimensions texture) {
        return TraceText.field(path, 2048) + " / " + texture.location() + " " + texture.width() + "x"
            + texture.height();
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
