package com.elfmcys.ysm.client.gui.overlay;

import com.elfmcys.ysm.expression.aot.ExpressionWarning;
import dev.semaweave.ProgramKey;
import dev.semaweave.compilation.SemanticFailureReason;
import dev.semaweave.program.ReadOnlyBytes;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;

class DebugAnimationScreenTest {
    @Test
    void includesLateWarningsAndResumesAfterFailedDeliveryWithinEachSelection() {
        var tracker = new DebugAnimationScreen.WarningTracker();
        var key = new ProgramKey(ReadOnlyBytes.copyOf(new byte[] {1}));
        var first = new ExpressionWarning(key, "main/idle", "r1", SemanticFailureReason.TYPE_MISMATCH, "assignment");
        var second = new ExpressionWarning(key, "main/idle", "r2", SemanticFailureReason.INVALID_CONTROL, "break");
        var delivered = new ArrayList<ExpressionWarning>();
        var generation = new Object();
        tracker.observe(generation, List.of(first), warning -> false);
        tracker.observe(generation, List.of(first), delivered::add);
        tracker.observe(generation, List.of(first, second), delivered::add);
        tracker.observe(generation, List.of(first, second), delivered::add);
        tracker.observe(new Object(), List.of(first), delivered::add);
        tracker.reset();
        tracker.observe(generation, List.of(first), delivered::add);
        assertEquals(List.of(first, second, first, first), delivered);
    }
}
