package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceScope;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.model.domain.Hash256;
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

    static void reportGlobal(TraceScope scope, Hash256 container, String target, ExpressionSet set,
        List<ExpressionWarning> warnings) {
        if (scope.animationRange() != TraceScope.AnimationRange.GLOBAL)
            return;
        for (var warning : warnings) {
            scope.context().error(TraceCategory.ANIMATION,
                "container=" + container + " target=" + target + " set=" + set.id() + " source="
                    + warning.sourceLocation() + " node=" + warning.nodePath() + " reason=" + warning.reason()
                    + " detail=" + warning.detail());
        }
    }

    /** A call the backend replaced locally; the containing statement still executes. */
    static void reportGlobalRecoveries(TraceScope scope, Hash256 container, String target, ExpressionSet set,
        List<LocalCallRecovery> recoveries) {
        if (scope.animationRange() != TraceScope.AnimationRange.GLOBAL)
            return;
        for (var recovery : recoveries) {
            var body = new StringBuilder("container=").append(container).append(" target=").append(target)
                .append(" set=").append(set.id()).append(" reason=").append(recovery.reason())
                .append(" callee=").append(recovery.callee().canonical())
                .append(" supplied=").append(recovery.suppliedArguments());
            if (recovery.reason() == LocalCallRecovery.Reason.ARITY)
                body.append(" range=").append(recovery.minimumArguments()).append("..")
                    .append(recovery.maximumArguments());
            body.append(" detail=").append(recovery.message());
            scope.context().info(TraceCategory.ANIMATION, body.toString());
        }
    }

    static ExpressionWarning from(ProgramKey key, InterpreterWarning warning) {
        return new ExpressionWarning(key, warning.sourceLocation().value(), warning.nodePath(), warning.reason(),
            warning.message());
    }
}
