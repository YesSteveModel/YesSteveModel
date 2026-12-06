package com.elfmcys.ysm.expression.aot;

import dev.semaweave.compilation.EngineMetrics;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/** Bounded process metrics for compile/load work and persistent resource ownership. */
public final class ExpressionEngineMetrics implements EngineMetrics {
    private static final int ANALYSIS_COUNTER_COUNT = AnalysisCounter.values().length;
    private final AtomicLongArray stageCalls = new AtomicLongArray(Stage.values().length);
    private final AtomicLongArray stageNanos = new AtomicLongArray(Stage.values().length);
    private final AtomicLongArray activeOwners = new AtomicLongArray(Owner.values().length);
    private final AtomicLongArray events = new AtomicLongArray(Event.values().length);
    private final AtomicLong portableProgramDecodes = new AtomicLong();
    private final AtomicLongArray analysisWork =
        new AtomicLongArray(CompilationKind.values().length * ANALYSIS_COUNTER_COUNT);

    @Override
    public void recordAnalysisWork(CompilationKind kind, AnalysisCounter counter, long delta) {
        if (kind != null && counter != null && delta >= 0) {
            analysisWork.addAndGet(kind.ordinal() * ANALYSIS_COUNTER_COUNT + counter.ordinal(), delta);
        }
    }

    @Override
    public void recordDuration(Stage stage, long nanoseconds) {
        if (stage == null || nanoseconds < 0) {
            return;
        }
        stageCalls.incrementAndGet(stage.ordinal());
        stageNanos.addAndGet(stage.ordinal(), nanoseconds);
    }

    @Override
    public void changeActive(Owner owner, long delta) {
        if (owner != null)
            activeOwners.addAndGet(owner.ordinal(), delta);
    }

    @Override
    public void record(Event event) {
        if (event != null) {
            events.incrementAndGet(event.ordinal());
        }
    }

    public Snapshot snapshot() {
        return new Snapshot(copy(stageCalls), copy(stageNanos), copy(activeOwners), copy(events),
            portableProgramDecodes.get(), copy(analysisWork));
    }

    void recordPortableProgramDecodeInventory() {
        portableProgramDecodes.incrementAndGet();
    }

    private static long[] copy(AtomicLongArray source) {
        var result = new long[source.length()];
        Arrays.setAll(result, source::get);
        return result;
    }

    public record Snapshot(long[] stageCalls, long[] stageNanos, long[] activeOwners, long[] events,
        long portableProgramDecodes, long[] analysisWork) {
        public Snapshot {
            stageCalls = stageCalls.clone();
            stageNanos = stageNanos.clone();
            activeOwners = activeOwners.clone();
            events = events.clone();
            analysisWork = analysisWork.clone();
        }

        @Override
        public long[] stageCalls() {
            return stageCalls.clone();
        }

        @Override
        public long[] stageNanos() {
            return stageNanos.clone();
        }

        @Override
        public long[] activeOwners() {
            return activeOwners.clone();
        }

        @Override
        public long[] events() {
            return events.clone();
        }

        @Override
        public long[] analysisWork() {
            return analysisWork.clone();
        }

        public long stageCalls(Stage stage) {
            return stageCalls[stage.ordinal()];
        }

        public long active(Owner owner) {
            return activeOwners[owner.ordinal()];
        }

        public long events(Event event) {
            return events[event.ordinal()];
        }

        public long analysisWork(CompilationKind kind, AnalysisCounter counter) {
            return analysisWork[kind.ordinal() * ANALYSIS_COUNTER_COUNT + counter.ordinal()];
        }
    }
}
