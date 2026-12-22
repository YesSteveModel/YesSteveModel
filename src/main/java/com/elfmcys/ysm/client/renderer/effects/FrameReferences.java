package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.util.Closeable;
import java.util.IdentityHashMap;
import java.util.function.Supplier;
import org.jetbrains.annotations.Nullable;

import static com.elfmcys.ysm.util.CleanupFailures.attemptCleanup;
import static com.elfmcys.ysm.util.CleanupFailures.throwCleanupFailure;

/** Targets are installations of a particular publication. Equal keys do not imply interchangeable lifetimes. */
final class FrameReferences<B extends Closeable> implements Closeable {
    private final IdentityHashMap<Object, Closeable> held = new IdentityHashMap<>();
    private B pending;
    private Object generation;

    boolean retain(Object target, Supplier<Closeable> acquire) {
        return held.computeIfAbsent(target, ignored -> acquire.get()) != null;
    }

    /** Take the plan before releasing earlier uses. An exception during release must not orphan it. */
    void throughHand(Object target, Object generation, B plan) {
        this.pending = plan;
        this.generation = generation;
        releaseExcept(target);
    }

    /** A changed device or a repeated callback cannot retry this call's plan. Ownership remains here until close. */
    @Nullable
    B claim(Object current) {
        boolean accepted = generation == current;
        generation = null;
        return accepted ? pending : null;
    }

    private void releaseExcept(@Nullable Object throughHand) {
        Throwable failure = null;
        var iterator = held.entrySet().iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            if (entry.getKey() != throughHand) {
                var ref = entry.getValue();
                iterator.remove();
                failure = attemptCleanup(failure, ref::close);
            }
        }
        throwCleanupFailure(failure);
    }

    @Override
    public void close() {
        var plan = pending;
        pending = null;
        generation = null;
        var failure = plan == null ? null : attemptCleanup(null, plan::close);
        throwCleanupFailure(attemptCleanup(failure, () -> releaseExcept(null)));
    }
}
