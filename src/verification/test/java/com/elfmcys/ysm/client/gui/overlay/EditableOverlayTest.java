package com.elfmcys.ysm.client.gui.overlay;

import com.elfmcys.ysm.client.gui.overlay.EditableOverlay.Bounds;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugHud;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EditableOverlayTest {
    private final TraceOverlay trace = TraceOverlay.get();
    private final PhysicsDebugHud physics = PhysicsDebugHud.get();

    @AfterEach
    void closeOverlays() {
        trace.hide();
        physics.hide();
    }

    @Test
    void switchingOverlaysRevokesThePreviousWindowWithoutRestoringIt() {
        trace.setManualVisible(true);
        physics.show();
        assertFalse(trace.isVisible());
        assertFalse(trace.manualVisible());
        trace.setManualVisible(false);
        assertTrue(physics.isVisible());

        trace.setManualVisible(true);
        assertFalse(physics.isVisible());
        physics.hide();
        assertTrue(trace.isVisible());
        assertTrue(trace.manualVisible());
        trace.setManualVisible(false);
        assertFalse(physics.isVisible());
        assertFalse(EditableOverlay.openEditor());
    }

    @Test
    void temporaryAnimationLogAlsoTakesTheHudSlot() {
        physics.show();
        trace.show();
        assertTrue(trace.isVisible());
        assertFalse(trace.manualVisible());
        assertFalse(physics.isVisible());
        physics.show();
        trace.hide();
        assertTrue(physics.isVisible());
    }

    @Test
    void dragUsesTheOriginalFrameAndKeepsTheHandleOnScreen() {
        var frame = new Bounds(30, 20, 200, 100);
        assertEquals(new Bounds(0, 140, 200, 100), frame.drag(-50, 200, false, 320, 240));
        assertEquals(new Bounds(30, 20, 290, 220), frame.drag(200, 200, true, 320, 240));
        assertEquals(new Bounds(30, 20, 128, 36), frame.drag(-200, -200, true, 320, 240));
        var small = frame.clamp(100, 30);
        assertEquals(new Bounds(0, 0, 100, 30), small);
        assertEquals(small, small.drag(-10, -10, true, 100, 30));
        assertTrue(small.contains(small.handleLeft(), small.handleTop()));
    }
}
