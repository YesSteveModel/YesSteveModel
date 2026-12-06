package com.elfmcys.ysm.client.gui.overlay;

import com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider;
import com.elfmcys.ysm.capability.ProjectileAnimatableCapabilityProvider;
import com.elfmcys.ysm.capability.VehicleAnimatableCapabilityProvider;
import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.expression.aot.ExpressionWarning;
import com.elfmcys.ysm.geckolib3.core.controller.IAnimationController;
import com.elfmcys.ysm.geckolib3.core.processor.DebugInfo;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraftforge.client.gui.overlay.ForgeGui;
import net.minecraftforge.client.gui.overlay.IGuiOverlay;
import net.minecraftforge.common.util.LazyOptional;
import org.jetbrains.annotations.Nullable;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.function.Predicate;

public class DebugAnimationScreen {
    private static final DebugInfo DEBUG_INFO = new DebugInfo();
    private static final ReferenceArrayList<String> DEBUG_CONTROLLERS = new ReferenceArrayList<>();
    private static final WarningTracker MAIN_WARNINGS = new WarningTracker();
    private static final WarningTracker ARM_WARNINGS = new WarningTracker();
    private static volatile WeakReference<AnimatableEntity<?>> TARGET = null;
    private static boolean manualOverlay;

    public static IGuiOverlay getGuiOverlay() {
        return (ForgeGui gui, GuiGraphics graphics, float partialTick, int screenWidth, int screenHeight) -> {
            renderCustom(gui, graphics, screenWidth, screenHeight);
        };
    }

    public static DebugInfo getDebugInfo() {
        return DEBUG_INFO;
    }

    public static boolean isEnabled() {
        return getTarget() != null;
    }

    public static boolean enable() {
        if (Minecraft.getInstance().hitResult instanceof EntityHitResult result) {
            return enable(result.getEntity());
        }
        return enableForLocalPlayer();
    }

    public static boolean enableForLocalPlayer() {
        var player = Minecraft.getInstance().player;
        return player != null && enable(player);
    }

    public static boolean enable(Entity entity) {
        LazyOptional<? extends AnimatableEntity<?>> opt;
        if (entity instanceof Player) {
            opt = entity.getCapability(PlayerAnimatableCapabilityProvider.CAP);
        } else if (entity instanceof Projectile) {
            opt = entity.getCapability(ProjectileAnimatableCapabilityProvider.CAP);
        } else {
            opt = entity.getCapability(VehicleAnimatableCapabilityProvider.CAP);
        }
        return opt.map(DebugAnimationScreen::select).orElse(false);
    }

    private static boolean select(AnimatableEntity<?> customEntity) {
        if (!customEntity.isActive())
            return false;
        retireInvalidTarget();
        var previous = getTarget();
        if (previous == customEntity)
            return true;
        customEntity.setDebugInfo(DEBUG_INFO);
        if (previous != null)
            previous.setDebugInfo(null);
        MAIN_WARNINGS.reset();
        ARM_WARNINGS.reset();
        TARGET = new WeakReference<>(customEntity);
        RuntimeTrace.client().panelTarget(customEntity.traceSubject());
        if (previous == null)
            TraceOverlay.get().setVisible(true);
        var entity = customEntity.getEntity();
        var action = previous == null ? "panel entered" : "panel target changed";
        ClientTrace.context().debug(action + " target=" + entity.getStringUUID() + " id=" + entity.getId() + " name="
            + entity.getDisplayName().getString());
        return true;
    }

    public static void disable() {
        endVisit(true);
    }

    private static void endVisit(boolean detachWatch) {
        var selected = TARGET;
        if (selected == null)
            return;
        TARGET = null;
        RuntimeTrace.client().panelTarget(null);
        TraceOverlay.get().setVisible(manualOverlay);
        MAIN_WARNINGS.reset();
        ARM_WARNINGS.reset();
        var target = selected.get();
        if (detachWatch && target != null)
            target.setDebugInfo(null);
        ClientTrace.context().debug("panel exited");
    }

    public static void retire(AnimatableEntity<?> retired) {
        var selected = TARGET;
        if (selected != null && selected.get() == retired)
            endVisit(false);
    }

    public static void retireInvalidTarget() {
        if (TARGET != null && getTarget() == null)
            disable();
    }

    public static String traceTargetName() {
        var target = getTarget();
        if (target == null)
            return "unavailable";
        var entity = target.getEntity();
        return entity.getDisplayName().getString() + " (#" + entity.getId() + ")";
    }

    public static void setManualOverlay(boolean visible) {
        manualOverlay = visible;
        TraceOverlay.get().setVisible(visible);
    }

    public static boolean manualOverlay() {
        return manualOverlay;
    }

    public static boolean overlayVisible() {
        return TraceOverlay.get().isVisible();
    }

    public static void addDebugController(String controllerName) {
        DEBUG_CONTROLLERS.add(0, controllerName);
    }

    public static void clearDebugController() {
        DEBUG_CONTROLLERS.clear();
    }

    @Nullable
    public static AnimatableEntity<?> getTarget() {
        var selected = TARGET;
        if (selected != null) {
            var entity = selected.get();
            if (entity != null && entity.isActive()) {
                return entity;
            }
        }
        return null;
    }

    @SuppressWarnings("all")
    private static void renderCustom(ForgeGui gui, GuiGraphics graphics, int screenWidth, int screenHeight) {
        AnimatableEntity<?> target = getTarget();
        if (target == null)
            return;

        target.waitForAsyncUpdate();
        observeWarnings(target);

        int[] y = {5};

        DebugInfo debugInfo = DEBUG_INFO;
        debugInfo.enumerate((name, result) -> {
            renderCustomText(gui, graphics, y, name, result, screenWidth, screenHeight);
        });

        // 渲染状态机信息
        if (!target.hasInstalledModel())
            return;
        DEBUG_CONTROLLERS.forEach(name -> {
            IAnimationController controller = target.getAnimationData().getAnimationController(name);
            renderCustomText(gui, graphics, y, name, controller != null ? controller.getStateName() : "(N/A)",
                screenWidth, screenHeight);
        });
    }

    private static void observeWarnings(AnimatableEntity<?> target) {
        var renderTarget = target.getModelRenderTarget();
        if (renderTarget == null) {
            MAIN_WARNINGS.reset();
            ARM_WARNINGS.reset();
            return;
        }
        if (!RuntimeTrace.client().panelTracks(target.traceSubject()))
            return;
        observeStore(target, renderTarget.animationStore(), MAIN_WARNINGS);
        var arm = renderTarget.armAnimationStoreOrNull();
        if (arm == null)
            ARM_WARNINGS.reset();
        else
            observeStore(target, arm, ARM_WARNINGS);
    }

    private static void observeStore(AnimatableEntity<?> target, AnimationStore store, WarningTracker tracker) {
        tracker.observe(store.metadata().executionGeneration(), store.statementWarnings(), warning -> {
            if (getTarget() != target || !RuntimeTrace.client().panelTracks(target.traceSubject())
                || Minecraft.getInstance().player == null)
                return false;
            ClientTrace.debugSource()
                .print(
                    Component
                        .translatable("message.yes_steve_model.model.debug_animation.statement_warning",
                            target.getModelRenderTarget().modelHash() + "/" + store.metadata().set().id() + "/"
                                + warning.sourceLocation(),
                            warning.nodePath(), warning.reason().name(), warning.detail()));
            return true;
        });
    }

    static final class WarningTracker {
        private Object generation;
        private int delivered;

        void observe(Object current, List<ExpressionWarning> warnings, Predicate<ExpressionWarning> sender) {
            if (generation != current) {
                generation = current;
                delivered = 0;
            }
            // GUI appends warnings after first use. AOT exposes one immutable ordered list.
            while (delivered < warnings.size() && sender.test(warnings.get(delivered)))
                delivered++;
        }

        void reset() {
            generation = null;
            delivered = 0;
        }
    }

    private static void renderCustomText(ForgeGui gui, GuiGraphics graphics, int[] y, String name, String result,
        int screenWidth, int screenHeight) {
        Font font = gui.getFont();
        if ((y[0] - 5) % 20 == 0) {
            graphics.fill(2, y[0] - 1, screenWidth, y[0] + 9, 0xc0505050);
        } else {
            graphics.fill(2, y[0] - 1, screenWidth, y[0] + 9, 0xc0506050);
        }
        graphics.drawString(font, name, 5, y[0], 0xffffff);
        graphics.drawString(font, result, screenWidth / 2, y[0], 0xffffff);
        y[0] = y[0] + 10;
    }
}
