package com.elfmcys.ysm.client.command.sub;

import com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController.Kind;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController.Layer;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController.Selection;
import com.elfmcys.ysm.client.physics.recording.PhysicsRecordings;
import com.elfmcys.ysm.model.service.ClientModelService;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.DynamicCommandExceptionType;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;

public final class PhysicsCommand {
    private static final String TARGET = "target";
    private static final String FIRST = "id";
    private static final String SECOND = "other";
    private static final String PAGE = "page";
    private static final String PREFIX = "commands.ysmclient.physics.";
    private static final String RECORD = PREFIX + "record.";
    private static final String SAMPLES = "samples";
    private static final Pattern INDEX = Pattern.compile("[+-]?[0-9]+");
    private static final SimpleCommandExceptionType PLAYER_NOT_FOUND =
        new SimpleCommandExceptionType(Component.translatable("argument.entity.notfound.player"));
    private static final SimpleCommandExceptionType DEBUG_DISABLED =
        new SimpleCommandExceptionType(Component.translatable(PREFIX + "debug_disabled"));
    private static final DynamicCommandExceptionType NO_INSTALLATION =
        new DynamicCommandExceptionType(target -> Component.translatable(PREFIX + "no_installation", target));
    private static final DynamicCommandExceptionType UNKNOWN_ID =
        new DynamicCommandExceptionType(id -> Component.translatable(PREFIX + "unknown_id", id));
    private static final DynamicCommandExceptionType INVALID_INDEX =
        new DynamicCommandExceptionType(id -> Component.translatable(PREFIX + "invalid_index", id));
    private static final DynamicCommandExceptionType AMBIGUOUS_NAME =
        new DynamicCommandExceptionType(id -> Component.translatable(PREFIX + "ambiguous_name", id));

    private PhysicsCommand() {}

    public static LiteralArgumentBuilder<CommandSourceStack> get() {
        var debug = Commands.literal("debug").executes(ctx -> debug(ctx.getSource(), "@s", false))
            .then(Commands.literal("@s").executes(ctx -> debug(ctx.getSource(), "@s", false)))
            .then(Commands.literal("off").executes(ctx -> off(ctx.getSource())))
            .then(Commands.argument(TARGET, StringArgumentType.string()).suggests(PhysicsCommand::suggestTargets)
                .executes(
                    ctx -> debug(ctx.getSource(), StringArgumentType.getString(ctx, TARGET), quoted(ctx, TARGET))));
        var layers = Commands.literal("layers");
        for (var layer : Layer.values()) {
            layers.then(Commands.literal(layer.name().toLowerCase(Locale.ROOT)).executes(ctx -> {
                requireDefinition();
                PhysicsDebugController.setLayer(layer);
                return Command.SINGLE_SUCCESS;
            }));
        }
        return Commands.literal("physics").then(debug).then(recording())
            .then(Commands.literal("select")
                .then(Commands.literal("node")
                    .then(Commands.argument(FIRST, StringArgumentType.string()).suggests(ids(false))
                        .executes(ctx -> select(ctx, Kind.NODE))))
                .then(Commands.literal("pair")
                    .then(Commands.argument(FIRST, StringArgumentType.string()).suggests(ids(false))
                        .then(Commands.argument(SECOND, StringArgumentType.string()).suggests(ids(false))
                            .executes(ctx -> select(ctx, Kind.PAIR)))))
                .then(
                    Commands.literal("constraint")
                        .then(
                            Commands.argument(FIRST, StringArgumentType.string()).suggests(ids(true))
                                .executes(ctx -> select(ctx, Kind.CONSTRAINT)))))
            .then(layers)
            .then(Commands.literal(PAGE).then(Commands.literal("next").executes(ctx -> stepPage(1)))
                .then(Commands.literal("prev").executes(ctx -> stepPage(-1)))
                .then(Commands.argument(PAGE, IntegerArgumentType.integer(1))
                    .suggests((ctx, builder) -> SharedSuggestionProvider.suggest(
                        IntStream.rangeClosed(1, PhysicsDebugController.pageCount()).mapToObj(Integer::toString),
                        builder))
                    .executes(ctx -> setPage(IntegerArgumentType.getInteger(ctx, PAGE)))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> recording() {
        var start = Commands.literal("start").executes(ctx -> start(ctx, false, false))
            .then(Commands.literal("@s").executes(ctx -> start(ctx, false, false))
                .then(Commands.argument(SAMPLES, IntegerArgumentType.integer(1, 1200))
                    .executes(ctx -> start(ctx, false, true))))
            .then(Commands.argument(TARGET, StringArgumentType.string()).suggests(PhysicsCommand::suggestTargets)
                .executes(ctx -> start(ctx, true, false)).then(Commands
                    .argument(SAMPLES, IntegerArgumentType.integer(1, 1200)).executes(ctx -> start(ctx, true, true))));
        return Commands.literal("record").executes(ctx -> {
            ctx.getSource().sendSuccess(() -> Component.translatable(RECORD + "help"), false);
            return Command.SINGLE_SUCCESS;
        }).then(start).then(Commands.literal("stop").executes(ctx -> report(ctx.getSource(), true)))
            .then(Commands.literal("status").executes(ctx -> report(ctx.getSource(), false)));
    }

    private static int start(CommandContext<CommandSourceStack> ctx, boolean explicit, boolean counted)
        throws CommandSyntaxException {
        var owner =
            explicit ? player(StringArgumentType.getString(ctx, TARGET), quoted(ctx, TARGET)) : player("@s", false);
        int limit = counted ? IntegerArgumentType.getInteger(ctx, SAMPLES) : 600;
        var result = ClientModelService.instance().physicsRecordings().start(owner, limit);
        if (result instanceof PhysicsRecordings.Refusal refusal)
            throw new SimpleCommandExceptionType(
                Component.translatable(RECORD + refusal.name().toLowerCase(Locale.ROOT))).create();
        var destination = (PhysicsRecordings.Destination)result;
        ctx.getSource().sendSuccess(() -> Component.translatable(RECORD + "started", destination.id().toString(),
            owner.getEntity().getName(), limit, destination.file().toString()), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int report(CommandSourceStack source, boolean stop) {
        var recordings = ClientModelService.instance().physicsRecordings();
        if (stop)
            recordings.stop();
        var status = recordings.status();
        source.sendSuccess(() -> {
            if (status == null)
                return Component.translatable(RECORD + "idle");
            String id = status.id().toString();
            if (status.reason() == null)
                return Component.translatable(RECORD + "active", id, status.samples(), status.events());
            var reason = Component.translatable(RECORD + "reason." + status.reason().toLowerCase(Locale.ROOT));
            if (status.writing())
                return Component.translatable(RECORD + "writing", id, status.samples(), status.events(), reason);
            return Component.translatable(RECORD + (status.error() == null ? "saved" : "failed"), id, status.samples(),
                status.events(), reason, status.error() == null ? status.file().toString() : status.error());
        }, false);
        return Command.SINGLE_SUCCESS;
    }

    private static int debug(CommandSourceStack source, String target, boolean nameOnly) throws CommandSyntaxException {
        var owner = player(target, nameOnly);
        var name = owner.getEntity().getName();
        if (!PhysicsDebugController.enable(owner))
            throw NO_INSTALLATION.create(name);
        source.sendSuccess(() -> Component.translatable(PREFIX + "enabled", name), false);
        return Command.SINGLE_SUCCESS;
    }

    private static int off(CommandSourceStack source) {
        PhysicsDebugController.disable();
        source.sendSuccess(() -> Component.translatable(PREFIX + "disabled"), false);
        return Command.SINGLE_SUCCESS;
    }

    private static AnimatableEntity<?> player(String target, boolean nameOnly) throws CommandSyntaxException {
        var minecraft = Minecraft.getInstance();
        if (minecraft.level == null || minecraft.player == null)
            throw PLAYER_NOT_FOUND.create();
        if (!nameOnly && target.equals("@s")) {
            return minecraft.player.getCapability(PlayerAnimatableCapabilityProvider.CAP)
                .orElseThrow(PLAYER_NOT_FOUND::create);
        }
        if (!nameOnly) {
            for (var player : minecraft.level.players()) {
                if (target.equalsIgnoreCase(player.getStringUUID())
                    || target.equals(Integer.toString(player.getId()))) {
                    return player.getCapability(PlayerAnimatableCapabilityProvider.CAP)
                        .orElseThrow(PLAYER_NOT_FOUND::create);
                }
            }
        }
        for (var player : minecraft.level.players()) {
            if (target.equalsIgnoreCase(player.getGameProfile().getName())) {
                return player.getCapability(PlayerAnimatableCapabilityProvider.CAP)
                    .orElseThrow(PLAYER_NOT_FOUND::create);
            }
        }
        throw PLAYER_NOT_FOUND.create();
    }

    private static CompletableFuture<Suggestions> suggestTargets(CommandContext<CommandSourceStack> context,
        SuggestionsBuilder builder) {
        var level = Minecraft.getInstance().level;
        if (level == null)
            return Suggestions.empty();
        var suggestions = new ArrayList<String>();
        String remaining = builder.getRemainingLowerCase();
        boolean singleQuote = remaining.startsWith("'");
        boolean quoted = singleQuote || remaining.startsWith("\"");
        for (var player : level.players()) {
            String name = player.getGameProfile().getName();
            if (quoted) {
                suggestions.add(quote(name, singleQuote ? '\'' : '"'));
            } else {
                if (name.toLowerCase(Locale.ROOT).startsWith(remaining))
                    builder.suggest(name.equals("off") || INDEX.matcher(name).matches() ? quote(name, '"')
                        : StringArgumentType.escapeIfRequired(name));
                suggestions.add(player.getStringUUID());
                suggestions.add(Integer.toString(player.getId()));
            }
        }
        return SharedSuggestionProvider.suggest(suggestions, builder);
    }

    private static PhysicsModelProto requireDefinition() throws CommandSyntaxException {
        var definition = PhysicsDebugController.definition();
        if (definition == null)
            throw DEBUG_DISABLED.create();
        return definition;
    }

    private static int select(CommandContext<CommandSourceStack> context, Kind kind) throws CommandSyntaxException {
        var names = names(requireDefinition(), kind == Kind.CONSTRAINT);
        int first = resolve(context, FIRST, names);
        int second = kind == Kind.PAIR ? resolve(context, SECOND, names) : -1;
        PhysicsDebugController.setSelection(new Selection(kind, first, second));
        return Command.SINGLE_SUCCESS;
    }

    private static int resolve(CommandContext<CommandSourceStack> context, String argument, List<String> names)
        throws CommandSyntaxException {
        String id = StringArgumentType.getString(context, argument);
        // Quoting keeps even a numeric asset name addressable without reserving any index.
        if (!quoted(context, argument) && INDEX.matcher(id).matches()) {
            try {
                int index = Integer.parseInt(id);
                if (index >= 0 && index < names.size())
                    return index;
            } catch (NumberFormatException ignored) {
                // Out-of-range integer text has the same diagnostic as an out-of-range index.
            }
            throw INVALID_INDEX.create(id);
        }
        int match = id.isEmpty() ? -1 : names.indexOf(id);
        if (match < 0)
            throw UNKNOWN_ID.create(id);
        if (match != names.lastIndexOf(id))
            throw AMBIGUOUS_NAME.create(id);
        return match;
    }

    private static boolean quoted(CommandContext<CommandSourceStack> context, String argument) {
        var node = context.getNodes().stream().filter(parsed -> parsed.getNode().getName().equals(argument)).findFirst()
            .orElseThrow();
        char first = context.getInput().charAt(node.getRange().getStart());
        return first == '"' || first == '\'';
    }

    private static SuggestionProvider<CommandSourceStack> ids(boolean joints) {
        return (context, builder) -> {
            var definition = PhysicsDebugController.definition();
            if (definition == null)
                return Suggestions.empty();
            String remaining = builder.getRemainingLowerCase();
            boolean singleQuote = remaining.startsWith("'");
            boolean quoted = singleQuote || remaining.startsWith("\"");
            var names = names(definition, joints);
            for (int i = 0; i < names.size(); i++) {
                String index = Integer.toString(i);
                if (index.startsWith(remaining))
                    builder.suggest(index);
                String name = names.get(i);
                if (name.isEmpty())
                    continue;
                String suggestion =
                    quoted ? quote(name, singleQuote ? '\'' : '"') : StringArgumentType.escapeIfRequired(name);
                if (!quoted && INDEX.matcher(suggestion).matches())
                    suggestion = quote(name, '"');
                if (suggestion.toLowerCase(Locale.ROOT).startsWith(remaining)
                    || (!quoted && name.toLowerCase(Locale.ROOT).startsWith(remaining))) {
                    builder.suggest(suggestion);
                }
            }
            return builder.buildFuture();
        };
    }

    private static String quote(String value, char quote) {
        String delimiter = Character.toString(quote);
        return delimiter + value.replace("\\", "\\\\").replace(delimiter, "\\" + delimiter) + delimiter;
    }

    private static List<String> names(PhysicsModelProto definition, boolean joints) {
        if (!joints) {
            return definition.rigidBodies().stream().map(body -> body.name().orElse("")).toList();
        }
        var result = new ArrayList<String>(definition.joints().size() + definition.distanceJoints().size());
        for (var joint : definition.joints()) {
            result.add(joint.name().orElse(""));
        }
        for (var joint : definition.distanceJoints()) {
            result.add(joint.name().orElse(""));
        }
        return result;
    }

    private static int stepPage(int delta) throws CommandSyntaxException {
        requireDefinition();
        PhysicsDebugController.stepPage(delta);
        return Command.SINGLE_SUCCESS;
    }

    private static int setPage(int page) throws CommandSyntaxException {
        requireDefinition();
        PhysicsDebugController.setPage(page);
        return Command.SINGLE_SUCCESS;
    }
}
