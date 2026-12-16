package com.elfmcys.ysm.diagnostics;

import com.elfmcys.ysm.model.storage.CacheReadFailure;
import java.io.IOException;
import java.util.concurrent.CancellationException;

/** Resource operations borrow the same synchronous request as the storage calls they make. */
public final class ResourceTrace {
    private ResourceTrace() {}

    public static TraceContext current() {
        var trace = StorageTrace.current();
        return trace == null ? RuntimeTrace.startup().context() : trace;
    }

    public static void info(TraceContext trace, String action, Object identity, String result) {
        if (trace.enabled(TraceCategory.RESOURCE))
            trace.info(TraceCategory.RESOURCE, action + " resource=" + identity + " result=" + result);
    }

    public static void error(TraceContext trace, String action, Object identity, Throwable failure) {
        trace.error(TraceCategory.RESOURCE, action + " resource=" + identity + " result=failed", failure);
    }

    public static void cacheReadFailure(TraceContext trace, String action, Object identity, IOException failure)
        throws IOException {
        boolean cancelled = false;
        try {
            if (!CacheReadFailure.recoverable(failure))
                throw failure;
        } catch (CancellationException cancellation) {
            cancelled = true;
            info(trace, action, identity, "cancelled");
            throw cancellation;
        } finally {
            if (!cancelled) {
                info(trace, action, identity, "failed");
                error(trace, action, identity, failure);
            }
        }
    }
}
