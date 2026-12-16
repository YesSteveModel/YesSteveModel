package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.diagnostics.TraceCounter;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.expression.inventory.ModelProgramInventory;
import com.elfmcys.ysm.model.domain.Hash256;
import dev.semaweave.interpreter.InterpreterPreparationException;
import dev.semaweave.program.ProgramStructuralException;
import java.util.concurrent.CancellationException;

final class MolangResourceTrace {
    private static final TraceCategory CATEGORY = TraceCategory.RESOURCE;
    private static final TraceCounter GUI_PREPARED = TraceCounter.info(CATEGORY, 0, "mol-gui-ready");
    private static final TraceCounter GUI_PREPARED_NS = TraceCounter.info(CATEGORY, 1, "mol-gui-ready-ns");
    private static final TraceCounter GUI_FAILED = TraceCounter.info(CATEGORY, 2, "mol-gui-fail");
    private static final TraceCounter GUI_FAILED_NS = TraceCounter.info(CATEGORY, 3, "mol-gui-fail-ns");
    private static final TraceCounter GUI_CANCELLED = TraceCounter.info(CATEGORY, 4, "mol-gui-abort");
    private static final TraceCounter GUI_CANCELLED_NS = TraceCounter.info(CATEGORY, 5, "mol-gui-abort-ns");
    private static final TraceCounter GUI_INVALID = TraceCounter.error(CATEGORY, 32, "mol-gui-invalid");
    private static final TraceCounter GUI_REJECTED = TraceCounter.error(CATEGORY, 33, "mol-gui-rejected");
    private static final TraceCounter GUI_UNEXPECTED = TraceCounter.error(CATEGORY, 34, "mol-gui-internal");

    private MolangResourceTrace() {}

    static void prepared(TraceContext trace, String modelPath, ModelProgramInventory.SemanticLocation location,
        long elapsedNanos, Throwable failure) {
        boolean cancelled = failure instanceof CancellationException;
        if (trace.enabled(CATEGORY)) {
            var operations = failure == null ? GUI_PREPARED : cancelled ? GUI_CANCELLED : GUI_FAILED;
            var nanos = failure == null ? GUI_PREPARED_NS : cancelled ? GUI_CANCELLED_NS : GUI_FAILED_NS;
            trace.count(operations, nanos, elapsedNanos, () -> modelPath + "/" + location.targetId());
        }
        if (failure == null || cancelled)
            return;
        var reason =
            failure instanceof ProgramStructuralException || failure instanceof ModelProgramInventory.InventoryException
                ? GUI_INVALID : failure instanceof InterpreterPreparationException ? GUI_REJECTED : GUI_UNEXPECTED;
        trace.countError(reason, 1, null, () -> "Cannot prepare Molang in " + modelPath + " at " + location.set().id()
            + "/" + location.diagnostic() + ": " + preparationDetail(failure));
    }

    private static String preparationDetail(Throwable failure) {
        if (failure instanceof ProgramStructuralException invalid) {
            var detail = invalid.category().name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ');
            return invalid.payloadOffset() < 0 ? detail : detail + " at byte " + invalid.payloadOffset();
        }
        return failure.getMessage() != null ? failure.getMessage() : failure.getClass().getSimpleName();
    }

    static void result(TraceContext trace, String action, Hash256 containerId, String targetId, ExpressionSet set,
        Object result) {
        if (trace.enabled(CATEGORY)) {
            trace.info(CATEGORY, "molang " + action + " resource=" + containerId + '/' + targetId + '/' + set.id()
                + " result=" + result);
        }
    }

    static void failure(TraceContext trace, String description, String modelPath, String targetId, ExpressionSet set,
        Throwable failure) {
        if (!(failure instanceof CancellationException))
            trace.error(CATEGORY, description + " for " + modelPath + " (" + targetId + "/" + set.id() + ")", failure);
    }
}
