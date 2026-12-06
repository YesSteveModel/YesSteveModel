package com.elfmcys.ysm.diagnostics;

import com.elfmcys.ysm.expression.host.MolangContext.UserFunctionDepthExceeded;
import org.jetbrains.annotations.Nullable;

public final class SyncTrace {
    private static final TraceCategory CATEGORY = TraceCategory.ANIMATION;
    private static final TraceCounter EXECUTION_FAILURE = TraceCounter.error(CATEGORY, 96, "sync-handler");
    private static final TraceCounter LINKAGE_FAILURE = TraceCounter.error(CATEGORY, 97, "sync-linkage");
    private static final TraceCounter USER_DEPTH_FAILURE = TraceCounter.error(CATEGORY, 98, "sync-user-depth");

    public enum Stage {
        TRIGGER("sync-trigger"), ACCEPT("sync-accept"), WAIT("sync-wait"), DELIVER("sync-deliver"), DROP("sync-drop"),
        NO_HANDLER("sync-no-handler"), HAS_HANDLER("sync-has-handler"), CALL("sync-call"), RETURN("sync-return"),
        FAIL("sync-fail"), LOCAL_DELIVER("sync-local"), LOCAL_DROP("sync-local-drop");

        private final TraceCounter counter;

        Stage(String name) {
            counter = TraceCounter.info(CATEGORY, 40 + ordinal(), name);
        }
    }

    private SyncTrace() {}

    public static void event(@Nullable TraceContext trace, Stage stage, long count) {
        if (trace != null)
            trace.count(stage.counter, count);
    }

    public static void remote(@Nullable TraceContext trace, Stage stage, long count, int subject, long intent,
        String reason) {
        if (trace != null && trace.enabled(CATEGORY))
            trace.count(stage.counter, count, () -> "subject=" + subject + " intent=" + intent + " sync=" + reason);
    }

    public static void failed(@Nullable TraceContext trace, String target, String program, Throwable failure,
        boolean reportError) {
        if (trace == null)
            return;
        event(trace, Stage.FAIL, 1);
        if (reportError) {
            var column = failure instanceof LinkageError ? LINKAGE_FAILURE
                : failure instanceof UserFunctionDepthExceeded ? USER_DEPTH_FAILURE : EXECUTION_FAILURE;
            trace.countError(column, 1, failure,
                () -> "target=" + TraceText.field(target, 48) + " handler=" + TraceText.field(program, 48));
        }
    }
}
