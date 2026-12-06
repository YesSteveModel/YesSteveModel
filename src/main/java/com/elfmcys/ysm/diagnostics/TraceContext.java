package com.elfmcys.ysm.diagnostics;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import org.apache.logging.log4j.Level;
import org.jetbrains.annotations.Nullable;

/**
 * An operation's borrowed diagnostic ownership. Keep the original context across worker and JNI boundaries. It contains
 * no business resource, world or connection reference.
 */
public final class TraceContext {
    final TraceScope scope;
    final TraceSubject subject;
    final boolean gui;

    TraceContext(TraceScope scope, TraceSubject subject, boolean gui) {
        this.scope = scope;
        this.subject = subject;
        this.gui = gui;
    }

    public boolean isClient() {
        return scope.isClient();
    }

    public TraceContext withSubject(TraceSubject identity, boolean preview) {
        return new TraceContext(scope, Objects.requireNonNull(identity), preview);
    }

    public TraceContext withGui() {
        return gui ? this : new TraceContext(scope, subject, true);
    }

    public boolean isGui() {
        return gui;
    }

    public String subjectLabel() {
        return subject == null ? "none" : Integer.toHexString(System.identityHashCode(subject));
    }

    /** Cheap completion-time gate to call before preparing INFO-only diagnostics. */
    public boolean enabled(TraceCategory category) {
        return scope.enabled(this, category);
    }

    /** The producer owns the operation, subject, action and outcome described by the supplied body. */
    public void info(TraceCategory category, String body) {
        if (enabled(category))
            scope.direct(this, Level.INFO, category, body, null);
    }

    public void error(TraceCategory category, String body) {
        error(category, body, null);
    }

    public void error(TraceCategory category, String body, Throwable failure) {
        scope.direct(this, Level.ERROR, category, body, failure);
    }

    public void debug(String body) {
        scope.direct(this, Level.INFO, TraceCategory.DEBUG, body, null);
    }

    public void count(TraceCounter column, long amount) {
        count(column, amount, null, null, null);
    }

    /** Admits the count and size of one completed operation to the same INFO range and window. */
    public void count(TraceCounter operations, TraceCounter units, long amount) {
        count(operations, units, amount, null);
    }

    public void count(TraceCounter operations, TraceCounter units, long amount, Supplier<String> sample) {
        if (operations.error || units.error || operations.category != units.category)
            throw new IllegalArgumentException("Both counters must belong to the same INFO category");
        if (enabled(operations.category))
            scope.count(this, operations, units, amount, sample);
    }

    /** Counts INFO in the same window under an existing peer identity. */
    public void countFor(UUID peer, TraceCounter counter, long amount, Supplier<String> sample) {
        countFor(peer, 0, counter, null, amount, sample);
    }

    /** Counts under known peer and transfer identities, optionally pairing operations with a size. */
    public void countFor(@Nullable UUID peer, long transfer, TraceCounter counter, @Nullable TraceCounter units,
        long amount, @Nullable Supplier<String> sample) {
        if (enabled(counter.category))
            scope.countFor(this, peer, transfer, counter, units, amount, sample);
    }

    public void count(TraceCounter column, long amount, String sample) {
        count(column, amount, sample, null, null);
    }

    /**
     * <p>
     * Execution: samples are requested at most once, only for an admitted fact with space available, under the scope's
     * admission lock. The supplier may read borrowed diagnostic data, without I/O or user code.
     */
    public void count(TraceCounter column, long amount, Supplier<String> sample) {
        count(column, amount, null, sample, null);
    }

    public void countError(TraceCounter column, long amount, String subject, Throwable failure) {
        if (!column.error)
            throw new IllegalArgumentException("An ERROR counter is required");
        count(column, amount, subject, null, failure);
    }

    public void countError(TraceCounter column, long amount, Throwable failure, Supplier<String> sample) {
        if (!column.error)
            throw new IllegalArgumentException("An ERROR counter is required");
        count(column, amount, null, sample, failure);
    }

    private void count(TraceCounter column, long amount, String detail, Supplier<String> sample, Throwable failure) {
        if (amount != 0 && (column.error || enabled(column.category)))
            scope.count(this, column, amount, detail, sample, failure);
    }
}
