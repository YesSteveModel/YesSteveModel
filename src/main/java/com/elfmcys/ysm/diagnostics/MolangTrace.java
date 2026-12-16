package com.elfmcys.ysm.diagnostics;

import org.jetbrains.annotations.Nullable;

/** Publishes import-time diagnostics outside an entity panel visit. */
public final class MolangTrace {
    private MolangTrace() {}

    /** Only a global ANIMATION trace may disclose source-level parse diagnostics. */
    public static void parseFailure(@Nullable TraceScope scope, String model, String location, int segmentIndex,
        int sourceOffset, String detail) {
        // Dedicated servers have no client scope. The startup scope carries the process environment.
        if (scope == null)
            scope = RuntimeTrace.startup();
        if (scope.animationRange() != TraceScope.AnimationRange.GLOBAL)
            return;
        scope.context().error(TraceCategory.ANIMATION, "molang-parse model=" + model + " source=" + location
            + " segment=" + segmentIndex + " offset=" + sourceOffset + " detail=" + detail);
    }
}
