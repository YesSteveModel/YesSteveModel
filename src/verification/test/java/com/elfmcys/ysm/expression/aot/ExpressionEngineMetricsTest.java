package com.elfmcys.ysm.expression.aot;

import dev.semaweave.compilation.EngineMetrics;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ExpressionEngineMetricsTest {
    @Test
    void analysisSummariesAreBoundedSeparatedAndSnapshotsAreIndependent() {
        var metrics = new ExpressionEngineMetrics();
        var counter = EngineMetrics.AnalysisCounter.EXPECTED_EVALUATIONS;
        metrics.recordAnalysisWork(EngineMetrics.CompilationKind.PERSISTENT, counter, 3);
        metrics.recordAnalysisWork(EngineMetrics.CompilationKind.PERSISTENT, counter, 4);
        metrics.recordAnalysisWork(EngineMetrics.CompilationKind.TRANSIENT, counter, 2);
        metrics.recordAnalysisWork(null, counter, 8);
        metrics.recordAnalysisWork(EngineMetrics.CompilationKind.PERSISTENT, counter, -1);
        var snapshot = metrics.snapshot();
        assertEquals(7, snapshot.analysisWork(EngineMetrics.CompilationKind.PERSISTENT, counter));
        assertEquals(2, snapshot.analysisWork(EngineMetrics.CompilationKind.TRANSIENT, counter));
        snapshot.analysisWork()[counter.ordinal()] = 999;
        metrics.recordAnalysisWork(EngineMetrics.CompilationKind.PERSISTENT, counter, 1);
        assertEquals(7, snapshot.analysisWork(EngineMetrics.CompilationKind.PERSISTENT, counter));
        assertEquals(8, metrics.snapshot().analysisWork(EngineMetrics.CompilationKind.PERSISTENT, counter));
    }
}
