package com.elfmcys.ysm.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.elfmcys.ysm.client.animation.AnimationExecutionTrace.Event;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;

class PlaybackTraceAdmissionTest {
    @Test
    void earlyAdmissionFollowsTargetIdentityAndPanelMute() {
        try (var trace = new TraceTestScope()) {
            var client = trace.client();
            var first = new TraceSubject();
            var second = new TraceSubject();

            client.set(TraceCategory.GUI, true);
            assertFalse(client.mayTraceAnimation(first));
            assertFalse(client.mayTraceAnimation(second));

            client.panelTarget(first);
            assertTrue(client.mayTraceAnimation(first));
            assertFalse(client.mayTraceAnimation(second));

            client.panelTarget(second);
            assertFalse(client.mayTraceAnimation(first));
            assertTrue(client.mayTraceAnimation(second));

            client.set(TraceCategory.ANIMATION, false);
            client.panelTarget(first);
            assertFalse(client.mayTraceAnimation(first));
            assertFalse(client.mayTraceAnimation(second));

            client.panelTarget(null);
            client.panelTarget(first);
            assertTrue(client.mayTraceAnimation(first));
            assertFalse(client.mayTraceAnimation(second));

            client.set(TraceCategory.ANIMATION, true);
            assertTrue(client.mayTraceAnimation(first));
            assertTrue(client.mayTraceAnimation(second));
        }
    }

    @Test
    void finalAdmissionUsesActualPreviewAndGuiEvaluationProvenance() {
        try (var trace = new TraceTestScope()) {
            var client = trace.client();
            var worldSubject = new TraceSubject();
            var previewSubject = new TraceSubject();
            var world = client.context().withSubject(worldSubject, false);
            var preview = client.context().withSubject(previewSubject, true);
            var guiEvaluation = world.withGui();
            client.panelTarget(worldSubject);
            client.set(TraceCategory.ANIMATION, true);

            assertTrue(client.mayTraceAnimation(worldSubject));
            assertTrue(client.mayTraceAnimation(previewSubject));
            Event.PLAY.record(world, "world", "running");
            Event.STOP.record(guiEvaluation, "world", "explicit");
            Event.COMPLETE.record(preview, "preview", "play-once");
            trace.flush();
            assertEquals(1, trace.count(Level.INFO, "anim-play"));
            assertEquals(0, trace.count(Level.INFO, "gui-anim-stop"));
            assertEquals(0, trace.count(Level.INFO, "gui-anim-done"));

            client.set(TraceCategory.GUI, true);
            Event.STOP.record(guiEvaluation, "world", "explicit");
            Event.COMPLETE.record(preview, "preview", "play-once");
            trace.flush();
            assertEquals(1, trace.count(Level.INFO, "gui-anim-stop"));
            assertEquals(1, trace.count(Level.INFO, "gui-anim-done"));
            assertEquals(0, trace.count(Level.INFO, "anim-stop"));
            assertEquals(0, trace.count(Level.INFO, "anim-done"));
        }
    }
}
