package com.elfmcys.ysm.geckolib3.geo;

import com.elfmcys.ysm.natives.render.RenderContextType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RenderContextTest {
    @Test
    void shadowPassIsNeverWorldBody() {
        assertTrue(RenderContext.levelImmutable().isWorldBody());
        for (boolean level : new boolean[] {false, true}) {
            var shadow = new RenderContext(level, true, false, false, false, false, false);
            assertFalse(shadow.isWorldBody());
            assertFalse(shadow.guiEvaluation());
            assertEquals(RenderContextType.IRIS_SHADOW, shadow.nativeType());
        }
    }

    @Test
    void firstPersonModBodyIsWorldRenderingWithAnIndependentPose() {
        var firstPerson = new RenderContext(false, false, true, false, false, false, false);
        assertFalse(firstPerson.isWorldBody());
        assertFalse(firstPerson.guiEvaluation());
        assertEquals(RenderContextType.LEVEL, firstPerson.nativeType());
    }

    @Test
    void explicitHudContextWinsOverAnEnclosingLevelInvocation() {
        var inventory = new RenderContext(true, false, false, true, false, false, false);
        var paperDoll = new RenderContext(true, false, false, false, true, false, false);
        for (var hud : new RenderContext[] {inventory, paperDoll}) {
            assertFalse(hud.isWorldBody());
            assertTrue(hud.guiEvaluation());
            assertEquals(RenderContextType.GUI, hud.nativeType());
        }
    }
}
