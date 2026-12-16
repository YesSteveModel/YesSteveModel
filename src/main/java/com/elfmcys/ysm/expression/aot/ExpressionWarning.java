package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceScope;
import org.jetbrains.annotations.Nullable;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import java.util.HashSet;
import java.util.List;
import dev.semaweave.ProgramKey;
import dev.semaweave.compilation.LocalCallRecovery;
import dev.semaweave.compilation.SemanticFailureReason;
import dev.semaweave.compilation.StatementWarning;
import dev.semaweave.interpreter.InterpreterWarning;

/** A statement the installed execution backend replaced during preparation. */
public record ExpressionWarning(ProgramKey programKey, String sourceLocation, String nodePath,
    SemanticFailureReason reason, String detail) {
    public static ExpressionWarning from(StatementWarning warning) {
        return new ExpressionWarning(warning.programKey(), warning.sourceLocation().value(), warning.nodePath(),
            warning.reason(), warning.detail());
    }

    static void report(@Nullable TraceScope scope, String modelPath, ExpressionSet set,
        List<ExpressionWarning> warnings, List<LocalCallRecovery> recoveries) {
        if (scope == null || scope.animationRange() != TraceScope.AnimationRange.GLOBAL)
            return;
        var trace = scope.context();
        for (var warning : warnings)
            trace.error(TraceCategory.ANIMATION, "Molang statement replaced with UNSET in " + modelPath + " at "
                + set.id() + "/" + warning.sourceLocation() + ": " + warning.detail());
        if (recoveries.isEmpty())
            return;
        var missing = new HashSet<dev.semaweave.SymbolKey>();
        for (var recovery : recoveries) {
            var symbol = recovery.callee().canonical();
            if (recovery.reason() == LocalCallRecovery.Reason.MISSING) {
                if (missing.add(recovery.callee()))
                    trace.info(TraceCategory.ANIMATION, "Missing Molang symbol in " + modelPath + ": " + symbol);
            } else {
                trace.info(TraceCategory.ANIMATION,
                    "Molang call to " + symbol + " skipped in " + modelPath + ": " + recovery.message());
            }
        }
    }

    static ExpressionWarning from(ProgramKey key, InterpreterWarning warning) {
        return new ExpressionWarning(key, warning.sourceLocation().value(), warning.nodePath(), warning.reason(),
            warning.message());
    }
}
