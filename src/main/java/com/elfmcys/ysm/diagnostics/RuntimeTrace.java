package com.elfmcys.ysm.diagnostics;

import com.elfmcys.ysm.YesSteveModel;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.jetbrains.annotations.Nullable;

/** Process composition for the three logical trace owners and their single summary scheduler. */
public final class RuntimeTrace {
    private static final TraceRuntime RUNTIME =
        new TraceRuntime(YesSteveModel.LOGGER, System::nanoTime, System.getenv());

    static {
        var executor = Executors.newSingleThreadScheduledExecutor(task -> {
            var thread = new Thread(task, "YSM Trace");
            thread.setDaemon(true);
            return thread;
        });
        executor.scheduleWithFixedDelay(RUNTIME::flushDue, 100, 100, TimeUnit.MILLISECONDS);
    }

    private RuntimeTrace() {}

    public static TraceScope startup() {
        return RUNTIME.startup;
    }

    public static TraceScope client() {
        return RUNTIME.client(System.getenv());
    }

    /** The client scope created by the client owner, or null before any client owner starts. */
    public static @Nullable TraceScope clientIfStarted() {
        return RUNTIME.clientIfStarted();
    }

    public static TraceScope startServer() {
        return RUNTIME.startServer(System.getenv());
    }

    public static void stopServer(TraceScope scope) {
        RUNTIME.stopServer(scope);
    }
}
