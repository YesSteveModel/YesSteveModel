package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.client.GlOwner;
import com.elfmcys.ysm.client.renderer.trace.RenderTrace;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.animation.AnimationParallelTicker;
import com.elfmcys.ysm.client.compat.IrisCompat;
import com.elfmcys.ysm.client.entity.EffectSettings;
import com.elfmcys.ysm.client.renderer.effects.gl.GlCapabilityProbe;
import com.elfmcys.ysm.client.renderer.effects.gl.GlStateGuard;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4fc;

/**
 * Execution: render thread only. The protected caller owns the scope and closes it even on cancellation or host
 * failure. The callee claims it once at entry and retains it in a method local, never through a return hook.
 * <p>
 * Seam: [world rendering windows](docs/architecture/client-frame.md#世界特效窗口).
 */
@Mod.EventBusSubscriber(value = Dist.CLIENT)
public final class EffectsFrameCoordinator implements AutoCloseable {
    private static EffectsFrameCoordinator pending;
    private static EffectsFrameCoordinator collecting;

    private final EffectsFrameCoordinator previous = pending;
    private final RenderTarget panorama;
    private final RenderTrace.Span call;
    private ClientLevel world;
    private EffectView view;
    private EffectsFrame frame;
    private GlCapabilityProbe.Main selected;

    private EffectsFrameCoordinator(@Nullable RenderTarget panorama) {
        this.panorama = panorama;
        if (RenderTrace.enabled())
            RenderTrace.budget(EffectsDevice.frame());
        call = RenderTrace.world();
    }

    public static EffectsFrameCoordinator open() {
        return open(null);
    }

    /** The screenshot owner keeps the face target alive until the last face returns. */
    public static EffectsFrameCoordinator open(@Nullable RenderTarget panorama) {
        return pending = new EffectsFrameCoordinator(panorama);
    }

    public static @Nullable EffectsFrameCoordinator claim() {
        var scope = pending;
        pending = null;
        return scope;
    }

    /** A borrowed collector, unavailable outside the protected world update and its final drain. */
    public static @Nullable EffectsFrame current() {
        return collecting == null || !AnimationParallelTicker.isInvocationActive() ? null : collecting.frame;
    }

    public static void renderWorld(@Nullable EffectsFrameCoordinator scope, Matrix4fc view, Matrix4fc projection,
        Camera camera, float far, float partialTick, Runnable render) {
        if (AnimationParallelTicker.isInvocationActive()) {
            // Let the scheduler reject recursion before changing either frame's settings.
            AnimationParallelTicker.renderWorld(partialTick, render);
            return;
        }

        boolean shaders = IrisCompat.isShaderPackInUse();
        EffectSettings.observeShaders(shaders);
        var previous = collecting;
        collecting = scope;
        try {
            if (scope != null)
                scope.begin(view, projection, camera, far, partialTick, shaders);
            AnimationParallelTicker.renderWorld(partialTick, render);
        } finally {
            collecting = previous;
        }
        if (scope != null)
            scope.stage(true);
    }

    private void begin(Matrix4fc matrix, Matrix4fc projection, Camera camera, float far, float partialTick,
        boolean shaders) {
        var pos = camera.getPosition();
        world = Minecraft.getInstance().level;
        view = new EffectView(matrix, projection, pos.x, pos.y, pos.z, camera.getLookVector(),
            GameRenderer.PROJECTION_Z_NEAR, far, partialTick, shaders, AnimationParallelTicker.worldFrame());
        frame = new EffectsFrame(view, !camera.isDetached());
    }

    @SubscribeEvent
    public static void onRenderStage(RenderLevelStageEvent event) {
        if (event.getStage() == RenderLevelStageEvent.Stage.AFTER_ENTITIES && current() != null
            && !IrisCompat.isRenderingShadow()) {
            collecting.view.terrainFog(RenderSystem.getShaderFogColor(), RenderSystem.getShaderFogStart(),
                RenderSystem.getShaderFogEnd());
        }
    }

    public void stageB() {
        if (selected != null)
            stage(false);
    }

    private void stage(boolean first) {
        boolean retain = false;
        try {
            var client = Minecraft.getInstance();
            if (client.level != world || (first && !frame.hasInputs()))
                return;
            var caps = EffectsDevice.capabilities();
            if (!caps.available())
                return;
            var target = panorama != null ? panorama : client.getMainRenderTarget();
            long generation = ((EffectMainTarget.Storage)target).ysm$storageGeneration();
            try (var stage = RenderTrace.begin(first ? "A" : "B", false);
                var guard = first ? GlStateGuard.stageA() : GlStateGuard.stageB()) {
                var main = caps.inspectMain(guard, generation, target.frameBufferId, target.getColorTextureId(),
                    target.getDepthTextureId());
                if (main == null)
                    return;
                if (first) {
                    // Fabulous overwrites main depth during the final fullscreen pass. Its translucent terrain
                    // target retained this world's depth, including entities, without an extra copy.
                    var terrain =
                        panorama == null && !view.shaderPack() ? client.levelRenderer.getTranslucentTarget() : null;
                    var scene = terrain == null ? main
                        : caps.inspectWorldDepth(guard, main,
                            ((EffectMainTarget.Storage)terrain).ysm$storageGeneration(), terrain.frameBufferId,
                            terrain.getDepthTextureId());
                    if (frame.stageA(new EffectMainTarget(caps, scene, guard)))
                        selected = main;
                } else if (selected.equals(main)) {
                    frame.stageB(new EffectMainTarget(caps, main, guard));
                }
            }
            retain = first && selected != null;
        } catch (RuntimeException failure) {
            YesSteveModel.LOGGER.error("Failed to render model effects", failure);
        } finally {
            if (!retain)
                release();
        }
    }

    private void release() {
        GlOwner.current();
        var owned = frame;
        frame = null;
        selected = null;
        if (owned != null) {
            try {
                owned.close();
            } catch (RuntimeException failure) {
                YesSteveModel.LOGGER.error("Failed to release model effects", failure);
            }
        }
    }

    @Override
    public void close() {
        pending = previous;
        try (call) {
            release();
        }
    }
}
