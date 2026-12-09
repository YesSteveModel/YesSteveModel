package com.elfmcys.ysm.diagnostics;

import java.util.Map;
import java.util.function.LongSupplier;
import org.apache.logging.log4j.Logger;
import org.jetbrains.annotations.Nullable;

/** Startup, client and current logical server settings and summary windows. */
final class TraceRuntime {
    static final long WINDOW_NANOS = 1_000_000_000;
    final TraceHostLog host;
    final TraceScope startup;
    private final LongSupplier clock;
    private volatile TraceScope client;
    private volatile TraceScope server;

    TraceRuntime(Logger logger, LongSupplier clock, Map<String, String> environment) {
        host = new TraceHostLog(logger);
        this.clock = clock;
        startup = new TraceScope(this, "startup", 0, TraceCategory.CLIENT_MASK, false, environment);
    }

    TraceScope client(Map<String, String> environment) {
        var current = client;
        if (current != null)
            return current;
        synchronized (this) {
            if (client == null) {
                client = new TraceScope(this, "client", TraceCategory.CLIENT_MASK, TraceCategory.CLIENT_MASK, true,
                    environment);
            }
            return client;
        }
    }

    /** Returns the client scope only when this process has already started a client owner. */
    synchronized @Nullable TraceScope clientIfStarted() {
        return client;
    }

    synchronized TraceScope startServer(Map<String, String> environment) {
        if (server != null)
            throw new IllegalStateException("A logical server trace scope is still registered");
        server =
            new TraceScope(this, "server", TraceCategory.SERVER_MASK, TraceCategory.SERVER_MASK, false, environment);
        return server;
    }

    synchronized void stopServer(TraceScope expected) {
        expected.seal();
        if (server == expected)
            server = null;
    }

    long now() {
        return clock.getAsLong();
    }

    void flushDue() {
        long now = now();
        startup.flushDue(now);
        var clientScope = client;
        if (clientScope != null)
            clientScope.flushDue(now);
        var serverScope = server;
        if (serverScope != null)
            serverScope.flushDue(now);
    }
}
