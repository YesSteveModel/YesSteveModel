package com.elfmcys.ysm.diagnostics;

import java.io.IOError;
import java.util.StringJoiner;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.Logger;

final class TraceHostLog {
    static final int BODY_BYTES = TraceText.LINE_BYTES - 64;
    private static final TraceCategory[] CATEGORIES = TraceCategory.values();
    private final Logger logger;

    TraceHostLog(Logger logger) {
        this.logger = logger;
    }

    void write(TraceScope.Display display, Level level, String scope, String content) {
        if (display != null) {
            try {
                display.accept(System.currentTimeMillis(), level, scope, content);
            } catch (RuntimeException | LinkageError | AssertionError failure) {
                // The HUD is optional even when a local report reaches it.
            }
        }
        try {
            if (level == Level.ERROR)
                logger.error("[{}] {}", scope, content);
            else
                logger.info("[{}] {}", scope, content);
        } catch (RuntimeException | IOError | LinkageError | AssertionError failure) {
            // A host logging failure must not escape through a business operation or the summary task.
        }
    }

    static String scopeNames(int mask) {
        var scopes = new StringJoiner("/");
        for (var value : CATEGORIES) {
            if ((mask & value.bit) != 0)
                scopes.add(value.name());
        }
        return scopes.toString();
    }
}
