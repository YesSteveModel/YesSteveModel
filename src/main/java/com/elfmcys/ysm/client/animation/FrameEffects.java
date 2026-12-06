package com.elfmcys.ysm.client.animation;

import com.elfmcys.ysm.expression.host.EventArguments;
import com.elfmcys.ysm.util.CleanupFailures;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import java.util.concurrent.ConcurrentLinkedQueue;

/** Commits shared effects after all tasks reading the invocation's facts have handed back. */
public final class FrameEffects implements AutoCloseable {
    private static final ThreadLocal<FrameEffects> CURRENT = new ThreadLocal<>();
    private final ConcurrentLinkedQueue<Runnable> effects = new ConcurrentLinkedQueue<>();
    private final FrameEffects parent;

    private FrameEffects() {
        parent = CURRENT.get();
        CURRENT.set(this);
    }

    public static FrameEffects open() {
        return new FrameEffects();
    }

    public static boolean reading() {
        return CURRENT.get() != null;
    }

    /** Captured while an entity borrows its installation. Eligibility is tested only after all readers join. */
    public record Producer(BooleanSupplier installed, Consumer<EventArguments> syncSink, Runnable stoppedSink) {
        public void sync(EventArguments arguments) {
            publish(() -> {
                if (installed.getAsBoolean())
                    syncSink.accept(arguments);
            });
        }

        public void animationStopped() {
            publish(() -> {
                if (installed.getAsBoolean())
                    stoppedSink.run();
            });
        }
    }

    public static void publish(Runnable effect) {
        var frame = CURRENT.get();
        if (frame == null)
            effect.run();
        else
            frame.effects.add(effect);
    }

    public static Runnable borrow(Runnable work) {
        var frame = CURRENT.get();
        if (frame == null)
            return work;
        return () -> {
            var previous = CURRENT.get();
            CURRENT.set(frame);
            try {
                work.run();
            } finally {
                restore(previous);
            }
        };
    }

    public static <T> Supplier<T> borrowValue(Supplier<T> work) {
        var frame = CURRENT.get();
        if (frame == null)
            return work;
        return () -> {
            var previous = CURRENT.get();
            CURRENT.set(frame);
            try {
                return work.get();
            } finally {
                restore(previous);
            }
        };
    }

    private static void restore(FrameEffects previous) {
        if (previous == null)
            CURRENT.remove();
        else
            CURRENT.set(previous);
    }

    @Override
    public void close() {
        restore(parent);
        Throwable failure = null;
        for (Runnable effect; (effect = effects.poll()) != null;) {
            try {
                publish(effect);
            } catch (RuntimeException | Error error) {
                failure = CleanupFailures.merge(failure, error);
            }
        }
        if (failure instanceof RuntimeException runtime)
            throw runtime;
        if (failure instanceof Error error)
            throw error;
    }
}
