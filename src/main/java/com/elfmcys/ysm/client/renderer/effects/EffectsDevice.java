package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.client.renderer.trace.RenderTrace;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.ClientRenderContext;
import com.elfmcys.ysm.client.renderer.effects.gl.GlCapabilityProbe;
import com.elfmcys.ysm.client.renderer.effects.gl.GlEffectTextures;
import com.elfmcys.ysm.client.renderer.effects.gl.GlStateGuard;
import com.elfmcys.ysm.client.renderer.effects.gl.ShaderProgramManager;
import com.elfmcys.ysm.client.renderer.effects.gl.EffectPreparation;
import com.elfmcys.ysm.model.storage.ShaderSourceStore;
import com.elfmcys.ysm.util.Closeable;
import com.elfmcys.ysm.util.ResourceTransaction;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executor;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.client.event.RegisterClientReloadListenersEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;
import org.jetbrains.annotations.Nullable;
import com.elfmcys.ysm.client.GlOwner;

import static com.elfmcys.ysm.client.ClientRenderContext.device;

import static com.elfmcys.ysm.util.CleanupFailures.attemptCleanup;
import static com.elfmcys.ysm.util.CleanupFailures.throwCleanupFailure;

/**
 * Render-thread owner for FULL candidates and targets. Advance once per outer frame, independent of world views.
 * Required startup uses the same submission path while the host is pumping tasks before the first frame.
 * <p>
 * Seam: [world submissions](docs/architecture/integration/overview.md#世界特效交接).
 */
@Mod.EventBusSubscriber(value = Dist.CLIENT, bus = Mod.EventBusSubscriber.Bus.MOD)
public final class EffectsDevice {
    GlCapabilityProbe capabilities = GlCapabilityProbe.query();
    private static final EffectPreparation.Budget BUDGET = new EffectPreparation.Budget();
    private final EffectPreparation queue;
    final ShaderProgramManager programs;
    private final EffectTargets.Pool pool = new EffectTargets.Pool();
    private EffectStreams streams = new EffectStreams();
    final GlEffectTextures textures;

    private final Thread renderThread = Thread.currentThread();
    private final Executor main;
    private final ScheduledExecutorService timer;
    private final LinkedHashSet<EffectResources> live = new LinkedHashSet<>();
    final LinkedHashSet<EffectResources> pending = new LinkedHashSet<>();
    private final ArrayDeque<EffectResources> finished = new ArrayDeque<>();
    private Object generation = new Object();
    private boolean startup = true;
    private boolean scheduled;
    private int preparing;

    public EffectsDevice(@Nullable ShaderSourceStore store, Executor requiredWorkers, Executor decoder, Executor main,
        ScheduledExecutorService timer) {
        this.main = main;
        this.timer = timer;
        queue = new EffectPreparation(command -> (startup ? requiredWorkers : decoder).execute(command), BUDGET);
        programs = new ShaderProgramManager(store, queue);
        textures = new GlEffectTextures(queue);
    }

    public void started() {
        startup = false;
    }

    static EffectsDevice current() {
        if (!ClientRenderContext.check() || device() == null)
            throw new IllegalStateException("Effect preparation is closed");
        return device();
    }

    static long frame() {
        return BUDGET.frame();
    }

    boolean currentGeneration(Object expected) {
        return this == device() && expected == generation && ClientRenderContext.current();
    }

    public static GlCapabilityProbe capabilities() {
        return current().capabilities;
    }

    void register(EffectResources target) {
        live.add(target);
        preparing++;
        try {
            target.begin();
            if (startup)
                schedule();
        } catch (RuntimeException | Error failure) {
            release(target);
            throw failure;
        }
    }

    void completed(EffectResources target) {
        pending.remove(target);
        finished.addLast(target);
    }

    void release(EffectResources target) {
        if (Thread.currentThread() != renderThread) {
            main.execute(() -> release(target));
            return;
        }
        GlOwner.current();
        if (device() != this || !live.remove(target))
            return;
        if (!target.complete())
            preparing--;
        pending.remove(target);
        finished.remove(target);
        target.reset(true);
    }

    private void schedule() {
        if (!scheduled && preparing != 0) {
            scheduled = true;
            timer.schedule(() -> main.execute(this::startupBatch), 2, TimeUnit.MILLISECONDS);
        }
    }

    private void startupBatch() {
        scheduled = false;
        GlOwner.current();
        if (device() != this || !startup || preparing == 0)
            return;
        if (!ClientRenderContext.check()) {
            schedule();
            return;
        }
        BUDGET.beginFrame();
        if (RenderTrace.enabled())
            RenderTrace.budget(frame());
        try (var cold = RenderTrace.begin("Startup", false)) {
            advance();
        }
        schedule();
    }

    public static void beginFrame() {
        BUDGET.beginFrame();
        if (RenderTrace.enabled())
            RenderTrace.budget(frame());
        EffectsFrame.trim(false);
        if (!ClientRenderContext.check())
            return;
        var current = device();
        if (current != null && !current.startup && current.preparing != 0) {
            try (var cold = RenderTrace.begin("Cold", false)) {
                current.advance();
            }
        }
    }

    private void advance() {
        textures.harvest();
        programs.harvest();
        programs.accept();
        // A full waiting set preserves the cursor and the head's place. New candidates always join at the tail.
        for (int i = 0; i < 128 && !pending.isEmpty(); i++) {
            var head = pending.iterator().next();
            if (!head.step())
                break;
        }
        queue.dispatch();
        boolean links = programs.hasPending();
        boolean uploads = textures.hasPending();
        if (links || uploads) {
            try (var guard = GlStateGuard.cold()) {
                boolean first = queue.imagesFirst(links, uploads);
                if (first)
                    textures.advance(guard);
                if (links)
                    programs.advance();
                if (!first && uploads)
                    textures.advance(guard);
            } catch (RuntimeException failure) {
                YesSteveModel.LOGGER.error("Failed to prepare model effects", failure);
            }
        }
        // Callbacks may release a target or begin another generation. Never invoke one under a GL guard.
        while (!finished.isEmpty()) {
            var target = finished.removeFirst();
            preparing--;
            target.finish();
        }
    }

    @SubscribeEvent
    public static void onRegisterReload(RegisterClientReloadListenersEvent event) {
        event.registerReloadListener((ResourceManagerReloadListener)manager -> {
            RenderTrace.reset();
            long before = ClientRenderContext.generation();
            if (device() != null && ClientRenderContext.check() && before == ClientRenderContext.generation())
                device().reset(false);
        });
    }

    public static void shutdown(@Nullable EffectsDevice device) {
        var failure = attemptCleanup(null, RenderTrace::stop);
        failure = attemptCleanup(failure, () -> EffectsFrame.trim(true));
        if (device != null)
            failure = attemptCleanup(failure, () -> device.reset(false, true));
        throwCleanupFailure(failure);
    }

    public void reset(boolean changed) {
        reset(changed, false);
    }

    private void reset(boolean changed, boolean terminal) {
        generation = new Object();
        pending.clear();
        finished.clear();
        preparing = 0;
        var failure =
            attemptCleanup(null, terminal ? programs::close : changed ? programs::contextDestroyed : programs::reload);
        failure = attemptCleanup(failure, terminal ? textures::close : textures::reload);
        failure = attemptCleanup(failure, pool::reset);
        failure = attemptCleanup(failure, streams::reset);
        if (changed) {
            streams = new EffectStreams();
            capabilities = GlCapabilityProbe.query();
        }
        for (var target : live) {
            target.reset(terminal);
            if (!terminal) {
                preparing++;
                target.begin();
            }
        }
        if (terminal)
            live.clear();
        else if (startup)
            schedule();
        throwCleanupFailure(failure);
    }

    /** The caller takes ownership even if a later stage is skipped. */
    interface StageB extends Closeable {
        void render(EffectMainTarget target);
    }

    static @Nullable StageB stageA(EffectsFrameInputs inputs, EffectMainTarget target) {
        return device().render(inputs, target);
    }

    @Nullable
    StageB render(EffectsFrameInputs inputs, EffectMainTarget target) {
        try (var rollback = new ResourceTransaction(); var a = new ResourceTransaction()) {
            var targets = rollback.own(pool.acquire(target));
            var b = rollback.own(new ResourceTransaction());
            EffectsFramePlan plan;
            try (var selection = RenderTrace.begin("Select", false)) {
                plan = new EffectSelection(inputs, target.guard(), targets, a, b).select();
            }
            if (plan.drawsInA())
                new GlEffectsRenderer(target, targets, streams, inputs.view(), inputs.firstPersonNoBody()).renderA(plan,
                    inputs.settings());
            if (plan.afterHand.empty())
                return null;
            targets.finishA();
            var after = new GlEffectsRenderer.AfterHand(plan.afterHand, targets, streams, inputs.view(),
                inputs.firstPersonNoBody(), plan.zeroMask, b);
            rollback.commit();
            return after;
        }
    }

    static Object generation() {
        return device().generation;
    }

}
