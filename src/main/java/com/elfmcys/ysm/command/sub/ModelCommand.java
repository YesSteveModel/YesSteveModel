package com.elfmcys.ysm.command.sub;

import com.elfmcys.ysm.capability.AuthModelsCapabilityProvider;
import com.elfmcys.ysm.capability.ModelInfoCapabilityProvider;
import com.elfmcys.ysm.event.CommandRegistry;
import com.elfmcys.ysm.model.catalog.ReloadResult;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.command.ModelSelectorArgument;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.diagnostics.TraceText;
import com.elfmcys.ysm.model.domain.ModelScanReport;
import com.elfmcys.ysm.model.domain.ModelScanWarning;
import com.elfmcys.ysm.model.service.ServerModelService;
import com.elfmcys.ysm.model.catalog.ReloadStatus;
import com.elfmcys.ysm.model.session.server.state.Selection;
import com.elfmcys.ysm.network.forge.SessionProtocolHandler;
import com.elfmcys.ysm.util.CommandUtil;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import java.util.Collection;
import java.util.function.Consumer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

public final class ModelCommand {
    private static final String TARGETS = "targets";
    private static final String MODEL_PATH = "model_path";
    private static final String TEXTURE = "texture";

    private ModelCommand() {}

    public static LiteralArgumentBuilder<CommandSourceStack> get() {
        var model = Commands.literal("model").requires(source -> CommandUtil.hasPermission(source, 2));
        model.then(Commands.literal("reload").executes(ModelCommand::reload));
        model.then(Commands.literal("errors").executes(ModelCommand::errors));
        model.then(Commands.literal("gen-preview").requires(source -> source.hasPermission(2))
            .executes(ModelCommand::genPreview));
        model.then(Commands.literal("disable").then(Commands.argument(TARGETS, EntityArgument.players())
            .then(Commands.argument("value", BoolArgumentType.bool()).executes(ModelCommand::disable))));
        var set = Commands.literal("set")
            .then(Commands.argument(TARGETS, EntityArgument.players())
                .then(Commands.argument(MODEL_PATH, ModelSelectorArgument.selector())
                    .suggests(CommandRegistry.ALL_MODELS).then(Commands.argument(TEXTURE, StringArgumentType.string())
                        .suggests(CommandRegistry.ALL_TEXTURES).executes(ModelCommand::set))));
        model.then(set);
        return model;
    }

    private static int genPreview(CommandContext<CommandSourceStack> context) {
        var source = context.getSource();
        if (!source.hasPermission(2) || !(source.getEntity() instanceof ServerPlayer player)
            || !ServerModelService.instance().startGenPreview(player)) {
            source.sendFailure(Component.translatable("message.yes_steve_model.gen_preview.no_client"));
            return 0;
        }
        return Command.SINGLE_SUCCESS;
    }

    private static int set(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
        var path = StringArgumentType.getString(context, MODEL_PATH);
        var catalog = ServerModelService.instance().catalog().orElseThrow();
        var resolution = catalog.resolvePath(path);
        var model = resolution.found().flatMap(catalog::find);
        if (model.isEmpty()) {
            context.getSource().sendFailure(Component.literal(resolution.message()));
            return 0;
        }
        var handle = model.get();
        var texture = StringArgumentType.getString(context, TEXTURE);
        if ("-".equals(texture)) {
            var requested = handle.view().getMetadata().getSettings().defaultTexture().orElse("");
            texture = handle.view().getPlayer().getTextureNames().contains(requested) ? requested
                : handle.view().getPlayer().getTextureNames().stream().sorted().findFirst().orElse("");
        }
        if (!handle.view().getPlayer().getTextureNames().contains(texture)) {
            context.getSource().sendFailure(Component.literal("Unknown texture for " + path + ": " + texture));
            return 0;
        }

        var hash = handle.representation().modelId();
        var selectedTexture = texture;
        Collection<ServerPlayer> targets = EntityArgument.getPlayers(context, TARGETS);
        for (var player : targets) {
            player.getCapability(ModelInfoCapabilityProvider.MODEL_INFO_CAP).ifPresent(
                selection -> player.getCapability(AuthModelsCapabilityProvider.AUTH_MODELS_CAP).ifPresent(auth -> {
                    if (!resolution.found().orElseThrow().isIntrinsicDefault()
                        && catalog.catalog().byModelId().get(hash).entry().access() == CatalogAccess.AUTHORIZED
                        && !auth.containModel(hash)) {
                        context.getSource().sendFailure(
                            Component.literal(player.getScoreboardName() + " is not authorized for " + path));
                        return;
                    }
                    if (!SessionProtocolHandler.applyCommandSelection(player, selection,
                        resolution.found().orElseThrow().isIntrinsicDefault() ? new Selection.IntrinsicDefault()
                            : new Selection.Model(hash, selectedTexture))) {
                        context.getSource().sendFailure(
                            Component.literal(player.getScoreboardName() + " rejected the model selection"));
                        return;
                    }
                }));
        }
        return Command.SINGLE_SUCCESS;
    }

    private static int reload(CommandContext<CommandSourceStack> context) {
        var source = context.getSource();
        source.sendSuccess(() -> Component.literal("Reloading model catalog..."), true);
        ServerModelService.instance().reload().thenAccept(result -> reportReload(result, "/ysm model errors",
            message -> CommandUtil.sendAsyncFeedback(source, message, true)));
        return Command.SINGLE_SUCCESS;
    }

    public static void reportReload(ReloadResult result, String errorsCommand, Consumer<Component> feedback) {
        if (result.status() != ReloadStatus.COMMITTED) {
            feedback.accept(Component.literal("Model catalog reload failed: " + result.message()));
            return;
        }
        var warnings = visibleWarnings(result.warnings());
        var summary = "Model catalog reloaded: " + result.modelCount() + " model(s), " + result.errorCount()
            + " scan error(s), " + warnings + " warning(s).";
        feedback.accept(
            Component.literal(result.errorCount() > 0 || warnings > 0 ? summary + " " + errorsCommand : summary));
    }

    private static int visibleWarnings(Collection<ModelScanWarning> warnings) {
        return warnings.stream().filter(warning -> warning.kind() != ModelScanWarning.Kind.MOLANG_SYNTAX_DEGRADED)
            .mapToInt(ModelScanWarning::occurrences).sum();
    }

    private static int errors(CommandContext<CommandSourceStack> context) {
        reportErrors("Server", ServerModelService.instance().lastReport(),
            line -> context.getSource().sendSuccess(() -> Component.literal(line), false));
        return Command.SINGLE_SUCCESS;
    }

    /** Host exception text must stay out of the feedback sent to a remote operator. */
    public static void reportErrors(String owner, ModelScanReport report, Consumer<String> feedback) {
        int warnings = visibleWarnings(report.warnings());
        feedback.accept(owner + " model scan: " + report.errorCount() + " error(s), " + warnings + " warning(s).");
        for (var error : report.errors()) {
            var path = TraceText.field(error.source(), 2048);
            if (!error.member().isEmpty())
                path += " / " + TraceText.field(error.member(), 3072);
            feedback.accept(path + ": " + error.message());
            if (error.code().equals("RAW_MODEL") && !error.detail().isEmpty())
                logDetail(true, path, error.detail());
        }
        for (var warning : report.warnings()) {
            var summary = switch (warning.kind()) {
                case UNKNOWN_AUDIO -> "Skipped unsupported audio";
                case INVALID_AUDIO -> "Skipped invalid audio";
                case IMAGE_RECOMPRESSION_FAILED -> "Image recompression failed, kept the original";
                case LARGE_TEXTURE ->
                    "Texture edge exceeds " + com.elfmcys.ysm.format.schema.model.TextureDimensions.WARNING_EDGE;
                case PHYSICS_MODE2_UNANCHORED -> "Mode 2 physics bone has no anchor";
                case MOLANG_SYNTAX_DEGRADED -> null;
            };
            if (summary == null)
                continue;
            for (var detail : warning.details()) {
                var path = TraceText.field(warning.source(), 2048);
                var member = warning.kind() == ModelScanWarning.Kind.LARGE_TEXTURE ? detail.field()
                    : ModelScanReport.publicMember(detail.field());
                feedback
                    .accept(path + (member.isEmpty() ? "" : " / " + TraceText.field(member, 3072)) + ": " + summary);
                logDetail(false, path + " / " + TraceText.field(detail.field(), 3072), detail.reason());
            }
        }
    }

    private static void logDetail(boolean error, String path, String detail) {
        try {
            var reason = TraceText.field(detail, 2048);
            if (error)
                YesSteveModel.LOGGER.error("Model {}: {}", path, reason);
            else
                YesSteveModel.LOGGER.warn("Model {}: {}", path, reason);
        } catch (RuntimeException | java.io.IOError | LinkageError | AssertionError ignored) {
            // Command feedback remains available even if the local log cannot be written.
        }
    }

    private static int disable(CommandContext<CommandSourceStack> context) throws CommandSyntaxException {
        var disabled = BoolArgumentType.getBool(context, "value");
        for (var player : EntityArgument.getPlayers(context, TARGETS)) {
            player.getCapability(ModelInfoCapabilityProvider.MODEL_INFO_CAP)
                .ifPresent(capability -> capability.setDisabled(disabled));
        }
        return Command.SINGLE_SUCCESS;
    }
}
