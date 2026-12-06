package com.elfmcys.ysm.client.animation;

import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.diagnostics.TraceCounter;
import org.jetbrains.annotations.Nullable;

/** Actual timeline, controller, and output changes, grouped by their producer. */
public final class AnimationExecutionTrace {
    private static final TraceCategory CATEGORY = TraceCategory.ANIMATION;

    public enum Event {
        PLAY(64, "anim-play"), STOP(66, "anim-stop"), COMPLETE(68, "anim-done"), CONTROLLER_ENTER(70, "ctrl-enter"),
        CONTROLLER_CHANGE(72, "ctrl-change"), CONTROLLER_EXIT(74, "ctrl-exit"), AUDIO_START(76, "audio-start"),
        AUDIO_END(78, "audio-end"), AUDIO_CANCEL(80, "audio-cancel"), BACKEND_ACCEPT(82, "audio-accept"),
        AUDIO_FAIL(84, "audio-fail"), CONTROLLER_BATCH(86, "ctrl-batch");

        private final TraceCounter world;
        private final TraceCounter preview;

        Event(int slot, String name) {
            world = TraceCounter.info(CATEGORY, slot, name);
            preview = TraceCounter.info(CATEGORY, slot + 1, "gui-" + name);
        }

        private TraceCounter column(TraceContext trace) {
            return trace.isGui() ? preview : world;
        }

        public void record(@Nullable TraceContext trace, String name, String detail) {
            if (trace != null && trace.enabled(CATEGORY))
                trace.count(column(trace), 1,
                    () -> subject(trace) + "detail=" + bounded(detail, 28) + " name=" + bounded(name, 64));
        }
    }

    private AnimationExecutionTrace() {}

    public static void controller(TraceContext trace, String name, @Nullable String hierarchy,
        @Nullable String previous, @Nullable String next, boolean firstInBatch) {
        if (!trace.enabled(CATEGORY))
            return;
        var event =
            previous == null ? Event.CONTROLLER_ENTER : next == null ? Event.CONTROLLER_EXIT : Event.CONTROLLER_CHANGE;
        if (firstInBatch) {
            trace.count(Event.CONTROLLER_BATCH.column(trace), event.column(trace), 1,
                () -> controllerSample(trace, name, hierarchy, previous, next));
        } else {
            trace.count(event.column(trace), 1, () -> controllerSample(trace, name, hierarchy, previous, next));
        }
    }

    private static String controllerSample(TraceContext trace, String name, @Nullable String hierarchy,
        @Nullable String previous, @Nullable String next) {
        return subject(trace) + "from=" + bounded(previous, 22) + " to=" + bounded(next, 22) + " controller="
            + bounded(name, 30) + (hierarchy == null ? "" : "." + bounded(hierarchy, 18));
    }

    private static String subject(TraceContext trace) {
        return "subject=" + trace.subjectLabel() + ' ';
    }

    private static String bounded(@Nullable String value, int limit) {
        return value == null ? "none" : value.substring(0, Math.min(value.length(), limit));
    }
}
