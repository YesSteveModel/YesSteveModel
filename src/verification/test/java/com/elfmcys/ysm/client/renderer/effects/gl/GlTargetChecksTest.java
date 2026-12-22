package com.elfmcys.ysm.client.renderer.effects.gl;

import com.elfmcys.ysm.client.renderer.effects.gl.GlCapabilityProbe.Image;
import com.elfmcys.ysm.client.renderer.effects.gl.GlCapabilityProbe.Main;
import org.junit.jupiter.api.Test;

import static com.elfmcys.ysm.client.renderer.effects.gl.GlTargetChecks.Layout.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.lwjgl.opengl.GL41C.*;

class GlTargetChecksTest {
    private final Image color = new Image(3, 0, GL_RGBA8, 16, 16, GL_LINEAR, true);
    private final Image depth = new Image(4, 0, GL_DEPTH_COMPONENT24, 16, 16, GL_LINEAR, false);
    private final Main main = new Main(1, 2, color, depth);

    @Test
    void unsizedDepthRequiresActualPrecisionAndType() {
        assertEquals(GL_DEPTH_COMPONENT24, GlCapabilityProbe.depthFormat(24, 0, GL_UNSIGNED_NORMALIZED));
        assertEquals(GL_DEPTH24_STENCIL8, GlCapabilityProbe.depthFormat(24, 8, GL_UNSIGNED_NORMALIZED));
        assertEquals(GL_DEPTH_COMPONENT32F, GlCapabilityProbe.depthFormat(32, 0, GL_FLOAT));
        assertEquals(GL_DEPTH_COMPONENT32, GlCapabilityProbe.depthFormat(32, 0, GL_UNSIGNED_NORMALIZED));
        assertEquals(GL_NONE, GlCapabilityProbe.depthFormat(24, 0, GL_FLOAT));
        assertEquals(GL_NONE, GlCapabilityProbe.depthFormat(24, 4, GL_UNSIGNED_NORMALIZED));
    }

    @Test
    void missingOutputOrFormatOnlyExcludesDependentCombinations() {
        var two = new GlCapabilityProbe(true, 16, 4096, 2, true, false, 8);
        assertFalse(MASK.allowed(two, main));
        assertTrue(DUAL.allowed(two, main));
        assertTrue(WEIGHTED.allowed(two, main));
        assertFalse(WEIGHTED_EMISSION.allowed(two, main));

        var noOpacity = new GlCapabilityProbe(true, 16, 4096, 3, false, true, 8);
        assertTrue(MASK.allowed(noOpacity, main));
        assertTrue(DUAL.allowed(noOpacity, main));
        assertFalse(WEIGHTED.allowed(noOpacity, main));
        assertFalse(WEIGHTED_EMISSION.allowed(noOpacity, main));

        var one = new GlCapabilityProbe(true, 16, 4096, 1, true, true, 8);
        assertTrue(DIRECT.allowed(one, main));
        assertTrue(EMISSION.allowed(one, main));
        assertFalse(DUAL.allowed(one, main));
        assertFalse(WEIGHTED.allowed(one, main));
    }

    @Test
    void depthSamplingIsIndependentOfTestingAndCopying() {
        var device = new GlCapabilityProbe(true, 16, 4096, 3, true, true, 8);
        var missing = new Main(1, 2, color, null);
        for (var layout : GlTargetChecks.Layout.values()) {
            assertTrue(layout.allowed(device, main));
            assertEquals(layout == COLOR || layout == HDR || layout == COLOR_LIGHT, layout.allowed(device, missing));
            assertFalse(layout.allowed(new GlCapabilityProbe(false, 0, 0, 0, false, false, 0), main));
        }
    }
}
