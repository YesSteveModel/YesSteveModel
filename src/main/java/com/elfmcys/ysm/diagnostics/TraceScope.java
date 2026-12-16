package com.elfmcys.ysm.diagnostics;

import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.apache.logging.log4j.Level;
import org.jetbrains.annotations.Nullable;

/**
 * A logical endpoint's diagnostics. Configuration changes and summary admission share one monitor.
 *
 * <p>
 * Execution: scope operations may run concurrently. Host output runs outside the admission monitor.
 *
 * <p>
 * Seam: implements diagnostic ownership and retirement in the [runtime
 * lifecycle](docs/architecture/runtime/overview.md#跟踪归属与结算).
 */
public final class TraceScope {
    public enum AnimationRange {
        OFF, TARGET, GLOBAL
    }

    @FunctionalInterface
    public interface Display {
        void accept(long timeMillis, Level level, String scope, String content);
    }

    private static final TraceCategory[] CATEGORIES = TraceCategory.values();
    private static final int ERROR_BUCKET = TraceCategory.BUSINESS_COUNT;
    private final TraceRuntime runtime;
    private final String origin;
    private final int configurable;
    private final boolean client;
    private final TraceContext context = new TraceContext(this, null, false);
    private final Bucket[] buckets = new Bucket[ERROR_BUCKET + 1];

    private volatile Gate gate;
    private TraceSubject panelTarget;
    private boolean panelMuted;
    private volatile Display display;
    private boolean sealed;

    TraceScope(TraceRuntime runtime, String origin, int configurable, int available, boolean client,
        Map<String, String> environment) {
        this.runtime = runtime;
        this.origin = origin;
        this.configurable = configurable;
        this.client = client;
        int mask = 0;
        for (var category : CATEGORIES) {
            if ((available & category.bit) != 0 && environment.containsKey("YSM_TRACE_" + category.name()))
                mask |= category.bit;
        }
        gate = new Gate(mask, null);
    }

    /** The endpoint's context, before attaching any subject or preview provenance. */
    public TraceContext context() {
        return context;
    }

    public boolean setting(TraceCategory category) {
        requireSetting(category);
        return (gate.mask & category.bit) != 0;
    }

    public synchronized void set(TraceCategory category, boolean enabled) {
        requireSetting(category);
        if (sealed)
            throw new IllegalStateException("Trace scope is sealed");
        int previous = gate.mask;
        int mask = enabled ? previous | category.bit : previous & ~category.bit;
        if (category == TraceCategory.ANIMATION) {
            panelMuted = !enabled && panelTarget != null;
            updateAnimation(mask);
        } else if (mask != previous) {
            gate = new Gate(mask, gate.target);
            if (category != TraceCategory.GUI)
                clearPending(category);
        }
    }

    private void requireSetting(TraceCategory category) {
        if ((configurable & category.bit) == 0)
            throw new IllegalArgumentException("Unavailable trace setting " + category);
    }

    public AnimationRange animationRange() {
        var current = gate;
        if ((current.mask & TraceCategory.ANIMATION.bit) != 0)
            return AnimationRange.GLOBAL;
        return current.target != null ? AnimationRange.TARGET : AnimationRange.OFF;
    }

    /**
     * Checks the current ANIMATION range before resolving provenance for an INFO event.
     *
     * <p>
     * Execution: this is a snapshot. A positive result still requires normal admission with the event's actual subject
     * and GUI provenance.
     */
    public boolean mayTraceAnimation(TraceSubject subject) {
        return gate.allowsSubject(TraceCategory.ANIMATION, subject);
    }

    /** A null target ends the panel visit. Replacing a target keeps the visit's explicit mute. */
    /** Admission for a message delivered to the currently selected animation panel target. */
    public synchronized boolean panelTracks(TraceSubject subject) {
        return subject != null && panelTarget == subject && !panelMuted;
    }

    public synchronized void panelTarget(TraceSubject target) {
        requireClient();
        panelTarget = target;
        if (target == null)
            panelMuted = false;
        updateAnimation(gate.mask);
    }

    private void updateAnimation(int mask) {
        var target = panelMuted || (mask & TraceCategory.ANIMATION.bit) != 0 ? null : panelTarget;
        if (((gate.mask ^ mask) & TraceCategory.ANIMATION.bit) != 0 || gate.target != target) {
            gate = new Gate(mask, target);
            clearPending(TraceCategory.ANIMATION);
        }
    }

    private void clearPending(TraceCategory category) {
        var bucket = buckets[category.ordinal()];
        if (bucket != null)
            bucket.collecting.clear();
    }

    public synchronized void clearPending() {
        for (var bucket : buckets) {
            if (bucket != null)
                bucket.collecting.clear();
        }
    }

    public void setDisplay(Display display) {
        requireClient();
        this.display = display;
    }

    boolean isClient() {
        return client;
    }

    private void requireClient() {
        if (!client)
            throw new IllegalStateException("Client trace scope required");
    }

    boolean enabled(TraceContext owner, TraceCategory category) {
        if (category.ordinal() >= TraceCategory.BUSINESS_COUNT)
            return false;
        var current = gate;
        return current.allowsSubject(category, owner.subject)
            && (!owner.gui || !client || (current.mask & TraceCategory.GUI.bit) != 0
                || category != TraceCategory.ENTITY && category != TraceCategory.ANIMATION);
    }

    synchronized void count(TraceContext owner, TraceCounter column, long amount, String detail,
        Supplier<String> sample, Throwable failure) {
        if (sealed || (!column.error || column.category == TraceCategory.RESOURCE) && !enabled(owner, column.category))
            return;
        int index = column.error ? ERROR_BUCKET : column.category.ordinal();
        bucket(index).collecting.count(runtime.now(), column, amount, detail, sample, failure);
    }

    synchronized void count(TraceContext owner, TraceCounter operations, TraceCounter units, long amount,
        Supplier<String> sample) {
        if (sealed || !enabled(owner, operations.category))
            return;
        var window = bucket(operations.category.ordinal()).collecting;
        var now = runtime.now();
        window.count(now, operations, 1, null, sample, null);
        if (amount != 0)
            window.count(now, units, amount, null, null, null);
    }

    synchronized void countFor(TraceContext owner, @Nullable UUID peer, long transfer, TraceCounter counter,
        @Nullable TraceCounter units, long amount, @Nullable Supplier<String> sample) {
        if (sealed || !enabled(owner, counter.category))
            return;
        var now = runtime.now();
        bucket(counter.category.ordinal()).collecting.countFor(now, peer, transfer, counter, units, amount, sample);
    }

    void direct(TraceContext owner, Level level, TraceCategory category, String body, Throwable failure) {
        if ((level == Level.INFO && category != TraceCategory.DEBUG || category == TraceCategory.RESOURCE)
            && !enabled(owner, category))
            return;
        try {
            var text = new StringBuilder("origin=").append(origin);
            text.append(' ');
            int remaining = TraceHostLog.BODY_BYTES - text.length();
            remaining -= TraceText.append(text, body, failure == null ? remaining : remaining - 512);
            if (failure != null && category.describesModelFailure()) {
                TraceText.appendFailure(text, failure, remaining);
            } else if (failure != null) {
                text.append(' ');
                remaining -= 1 + TraceText.append(text, failure.getClass().getName(), remaining / 2);
                var message = failure.getMessage();
                if (message != null && remaining > 1) {
                    text.append(' ');
                    TraceText.append(text, message, remaining - 1);
                }
            }
            runtime.host.write(display, level, category.name(), text.toString());
        } catch (RuntimeException | LinkageError | AssertionError reportFailure) {
            // Diagnostic formatting and publication are outside the business operation's result.
        }
    }

    private Bucket bucket(int index) {
        var bucket = buckets[index];
        if (bucket == null) {
            bucket = new Bucket(index == ERROR_BUCKET ? null : CATEGORIES[index], index == ERROR_BUCKET);
            buckets[index] = bucket;
        }
        return bucket;
    }

    synchronized void seal() {
        sealed = true;
        gate = new Gate(0, null);
        Arrays.fill(buckets, null);
    }

    // Only the summary worker swaps windows. Setters and stop touch the collecting windows only.
    void flushDue(long now) {
        for (int index = 0; index < buckets.length; index++) {
            final TraceWindow output;
            synchronized (this) {
                var bucket = buckets[index];
                if (bucket == null || !bucket.collecting.due(now))
                    continue;
                output = bucket.collecting;
                bucket.collecting = bucket.reporting;
                bucket.reporting = output;
            }
            try {
                output.write(runtime.host, display, origin, now);
            } finally {
                output.clear();
            }
        }
    }

    private record Gate(int mask, TraceSubject target) {
        private boolean allowsSubject(TraceCategory category, @Nullable TraceSubject subject) {
            return (mask & category.bit) != 0
                || category == TraceCategory.ANIMATION && target != null && target == subject;
        }
    }

    private static final class Bucket {
        private TraceWindow collecting;
        private TraceWindow reporting;

        Bucket(TraceCategory category, boolean error) {
            collecting = new TraceWindow(category, error);
            reporting = new TraceWindow(category, error);
        }
    }
}
