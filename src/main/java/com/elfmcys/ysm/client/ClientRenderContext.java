package com.elfmcys.ysm.client;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.renderer.effects.EffectsDevice;
import com.elfmcys.ysm.model.resource.client.ModelTextureLimit;
import com.elfmcys.ysm.model.service.ClientModelService;
import org.lwjgl.opengl.GL11C;
import com.elfmcys.ysm.model.storage.ShaderSourceStore;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import org.jetbrains.annotations.Nullable;

/** Render owner only. Check before accepting host tasks, ticking models or dispatching frame readers. */
public final class ClientRenderContext {
    private static EffectsDevice device;
    private static long published;
    private static boolean stopped;
    private static long generation;

    private ClientRenderContext() {}

    public static long generation() {
        return generation;
    }

    public static void initialize(@Nullable ShaderSourceStore store, Executor requiredWorkers, Executor workers,
        Executor main, ScheduledExecutorService timer) {
        if (device != null || stopped || !check())
            throw new IllegalStateException("Cannot initialize render device");
        device = new EffectsDevice(store, requiredWorkers, workers, main, timer);
    }

    public static @Nullable EffectsDevice device() {
        return device;
    }

    public static void shutdown() {
        GlOwner.current();
        if (stopped)
            return;
        stopped = true;
        var closing = device;
        device = null;
        try {
            EffectsDevice.shutdown(closing);
        } finally {
            long unconfirmed = GlOwner.stop();
            if (unconfirmed != 0)
                YesSteveModel.LOGGER.warn("GL objects without confirmed disposal at shutdown: {}", unconfirmed);
        }
    }

    /** Host rollback can run before the next opportunity to refresh device facts. */
    public static boolean current(long expected) {
        return current() && generation == expected;
    }

    public static boolean current() {
        return GlOwner.current() != null && published == GlOwner.changes() && !stopped;
    }

    public static boolean check() {
        var owner = GlOwner.current();
        if (owner == null || stopped)
            return false;
        if (published == GlOwner.changes())
            return true;
        published = GlOwner.changes();
        generation++;
        int reported = queryTextureLimit();
        if (reported <= 0)
            YesSteveModel.LOGGER.warn("Invalid GL_MAX_TEXTURE_SIZE ({}), applying fixed model limits only", reported);
        boolean changed = ModelTextureLimit.publish(reported);
        if (device != null)
            device.reset(true);
        if (changed && generation > 1)
            ClientModelService.current().ifPresent(ClientModelService::textureLimitChanged);
        return true;
    }

    /** Host texture loads also run outside the model write window. Do not reenter the service there. */
    public static boolean allowsUpload(int edge) {
        if (GlOwner.current() == null || stopped)
            return false;
        if (published == GlOwner.changes())
            return ModelTextureLimit.allows(edge);
        int limit = queryTextureLimit();
        return limit <= 0 || edge <= limit;
    }

    private static int queryTextureLimit() {
        try {
            return GL11C.glGetInteger(GL11C.GL_MAX_TEXTURE_SIZE);
        } catch (RuntimeException failure) {
            YesSteveModel.LOGGER.warn("Could not query GL_MAX_TEXTURE_SIZE", failure);
            return 0;
        }
    }
}
