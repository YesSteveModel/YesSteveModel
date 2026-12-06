package com.elfmcys.ysm.client;

import com.elfmcys.ysm.client.animation.debug.CustomDebugSource;
import com.elfmcys.ysm.client.animation.debug.DebugSource;
import com.elfmcys.ysm.client.gui.overlay.DebugAnimationScreen;
import com.elfmcys.ysm.client.gui.overlay.TraceOverlay;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.diagnostics.TraceScope;
import com.elfmcys.ysm.diagnostics.TraceSubject;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

/** The client thread coordinates HUD and panel cleanup when the active level changes. */
public final class ClientTrace {
    private static final TraceScope SCOPE = RuntimeTrace.client();
    private static final DebugSource DEBUG_SOURCE = new CustomDebugSource(SCOPE.context());
    private static volatile @Nullable ClientLevel world;

    private ClientTrace() {}

    public static void start() {
        SCOPE.setDisplay(TraceOverlay.get()::accept);
    }

    public static TraceContext context() {
        return SCOPE.context();
    }

    /** @see TraceScope#mayTraceAnimation(TraceSubject) */
    public static boolean mayTraceAnimation(TraceSubject subject) {
        return SCOPE.mayTraceAnimation(subject);
    }

    public static DebugSource debugSource() {
        return DEBUG_SOURCE;
    }

    public static @Nullable DebugSource debugSource(Level sourceWorld) {
        return world == sourceWorld ? DEBUG_SOURCE : null;
    }

    public static void beginWorld(ClientLevel next) {
        if (world != next) {
            clearWorld();
            world = next;
        }
    }

    public static void endWorld(ClientLevel ended) {
        if (world == ended) {
            clearWorld();
            world = null;
        }
    }

    private static void clearWorld() {
        DebugAnimationScreen.disable();
        SCOPE.clearPending();
        TraceOverlay.get().clear();
    }
}
