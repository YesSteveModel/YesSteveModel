package com.elfmcys.ysm.client.command;

import com.elfmcys.ysm.client.renderer.trace.RenderTrace;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider;
import com.elfmcys.ysm.client.command.sub.ClientModelCommand;
import com.elfmcys.ysm.client.command.sub.DebugCommand;
import com.elfmcys.ysm.client.command.sub.MolangCommand;
import com.elfmcys.ysm.client.command.sub.PhysicsCommand;
import com.elfmcys.ysm.client.command.sub.ResourceDebugCommand;
import com.elfmcys.ysm.client.command.sub.SimpleWatchCommand;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.client.gui.overlay.DebugAnimationScreen;
import com.elfmcys.ysm.client.gui.overlay.TraceOverlay;
import com.elfmcys.ysm.command.sub.TraceCommand;
import com.elfmcys.ysm.expression.host.RoamingMember;
import com.elfmcys.ysm.geckolib3.core.controller.IAnimationController;
import com.elfmcys.ysm.util.CommandUtil;
import com.google.common.collect.Sets;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.synchronization.SuggestionProviders;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.fml.loading.FMLEnvironment;

import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@SuppressWarnings("removal")
public class ClientRootCommand {
    private static final String ROOT_NAME = "ysmclient";

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        LiteralArgumentBuilder<CommandSourceStack> root =
            Commands.literal(ROOT_NAME).requires(source -> CommandUtil.isLocalPlayer(source.getEntity()));
        root.then(ResourceDebugCommand.get());
        if (com.elfmcys.ysm.natives.NativeProfiler.available())
            root.then(
                Commands.literal("gpu").then(Commands.literal("start").executes(ctx -> capture(ctx.getSource(), 0)))
                    .then(Commands.literal("detail").executes(ctx -> capture(ctx.getSource(), 120)))
                    .then(Commands.literal("stop").executes(ctx -> capture(ctx.getSource(), -1))));
        root.then(MolangCommand.get());
        root.then(SimpleWatchCommand.get());
        root.then(DebugCommand.get());
        root.then(ClientModelCommand.get());
        root.then(com.elfmcys.ysm.client.command.sub.RoamingCommand.get());
        root.then(com.elfmcys.ysm.client.command.sub.ClientCacheCommand.get());
        root.then(TraceCommand.client(DebugAnimationScreen::traceTargetName));
        root.then(PhysicsCommand.get());
        root.then(Commands.literal("overlay").executes(ctx -> overlayReply(ctx.getSource()))
            .then(Commands.argument("visible", BoolArgumentType.bool()).executes(ctx -> {
                TraceOverlay.get().setManualVisible(BoolArgumentType.getBool(ctx, "visible"));
                return overlayReply(ctx.getSource());
            })));
        dispatcher.register(root);
    }

    private static int capture(CommandSourceStack source, int frames) {
        if (frames < 0) {
            RenderTrace.stop();
            source.sendSystemMessage(Component.literal("YSM GPU capture stopped"));
            return 1;
        }
        var path = java.nio.file.Path.of("logs", "ysm-gpu-" + System.currentTimeMillis() + ".csv");
        boolean started = RenderTrace.start(path, frames);
        source.sendSystemMessage(Component.literal(started ? "YSM GPU capture: " + path : "YSM GPU capture busy"));
        return started ? 1 : 0;
    }

    private static int overlayReply(CommandSourceStack source) {
        source.sendSystemMessage(Component.literal("YSM client overlay: manual=" + TraceOverlay.get().manualVisible()
            + ", visible=" + TraceOverlay.get().isVisible()));
        return Command.SINGLE_SUCCESS;
    }

    public static final SuggestionProvider<CommandSourceStack> ALL_VARS =
        SuggestionProviders.register(new ResourceLocation(YesSteveModel.MOD_ID, "vars"), (source, builder) -> {
            if (source.getSource() instanceof SharedSuggestionProvider && FMLEnvironment.dist == Dist.CLIENT) {
                return getTarget().map(cap -> {
                    cap.waitForAsyncUpdate();
                    var target = cap.getModelRenderTarget();
                    if (target == null)
                        return Suggestions.empty();
                    Set<String> vars = Sets.newHashSet();
                    // v.roaming 变量
                    if (cap.getExpressionRuntime().roamingState().isPresent()) {
                        for (var member : RoamingMember.values()) {
                            vars.add(String.format("v.roaming.%s", member.memberName()));
                        }
                    }

                    // 其他上下文变量
                    for (var symbol : cap.getExpressionRuntime().metadata()
                        .map(com.elfmcys.ysm.model.resource.client.AnimationStore.Metadata::publishedSymbols)
                        .orElse(java.util.List.of())) {
                        var sourceName = sourceName(symbol);
                        if (sourceName != null) {
                            vars.add(sourceName);
                        }
                    }

                    // 自定义函数
                    for (var name : target.animationStore().functions().keySet()) {
                        vars.add(String.format("fn.%s", name));
                    }

                    return SharedSuggestionProvider.suggest(vars, builder);
                }).orElseGet(Suggestions::empty);
            }
            return Suggestions.empty();
        });

    public static final SuggestionProvider<CommandSourceStack> ALL_CONTROLLERS =
        SuggestionProviders.register(new ResourceLocation(YesSteveModel.MOD_ID, "controllers"), (source, builder) -> {
            if (source.getSource() instanceof SharedSuggestionProvider && FMLEnvironment.dist == Dist.CLIENT) {
                return getTarget().map(target -> {
                    target.waitForAsyncUpdate();
                    if (target.getModelRenderTarget() == null)
                        return Suggestions.empty();
                    Set<String> vars = target.animation.data().getAnimationControllers().stream()
                        .map(IAnimationController::getName).collect(Collectors.toSet());
                    return SharedSuggestionProvider.suggest(vars, builder);
                }).orElseGet(Suggestions::empty);
            }
            return Suggestions.empty();
        });

    private static Optional<AnimatableEntity<?>> getTarget() {
        var target = DebugAnimationScreen.getTarget();
        if (target == null) {
            LocalPlayer player = Minecraft.getInstance().player;
            if (player != null) {
                target = player.getCapability(PlayerAnimatableCapabilityProvider.CAP).orElse(null);
            }
        }
        return Optional.ofNullable(target);
    }

    static String sourceName(String stableId) {
        if (stableId.startsWith("query:")) {
            return "q." + stableId.substring("query:".length());
        }
        var delimiter = stableId.indexOf(':');
        if (delimiter < 0)
            return null;
        var root = stableId.substring(0, delimiter);
        var member = stableId.substring(delimiter + 1);
        return root.equals("global") ? member : root + '.' + member;
    }
}
