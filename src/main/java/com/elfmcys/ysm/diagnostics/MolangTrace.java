package com.elfmcys.ysm.diagnostics;

import org.jetbrains.annotations.Nullable;

/**
 * Publishes model-level Molang defects discovered outside a running animation.
 *
 * <p>
 * Import-time degradation and cold AOT compilation leave the model usable or degrading to a fallback, so neither
 * belongs to an entity's panel visit. They are admitted by the client's global ANIMATION range only; the panel target
 * and GUI filter do not apply. A process without a client owner has no client scope, so its imports stay on the
 * ordinary host error path.
 */
public final class MolangTrace {
    private MolangTrace() {}

    /** Reports one source segment the frontend replaced with a no-op or rejected outright. */
    public static void parseFailure(@Nullable TraceScope scope, String model, String location, int segmentIndex,
        int sourceOffset, String detail) {
        if (!global(scope))
            return;
        scope.context().error(TraceCategory.ANIMATION, "molang-parse model=" + model + " source=" + location
            + " segment=" + segmentIndex + " offset=" + sourceOffset + " detail=" + detail);
    }

    /** Reports a cold AOT compilation that rejects the whole target instead of degrading single statements. */
    public static void compileFailure(@Nullable TraceScope scope, Object container, String target, Object set,
        String detail, Throwable failure) {
        if (!global(scope))
            return;
        scope.context().error(TraceCategory.ANIMATION, "molang-aot container=" + container + " target=" + target
            + " set=" + set + detail, failure);
    }

    private static boolean global(@Nullable TraceScope scope) {
        return scope != null && scope.animationRange() == TraceScope.AnimationRange.GLOBAL;
    }
}
