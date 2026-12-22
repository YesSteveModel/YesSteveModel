package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.natives.render.NativeEffectExtractor.Bounds;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WeightedBoundsTest {
    private final Matrix4f projection = new Matrix4f().setPerspective((float)Math.PI / 2, 1, .1f, 100);
    private final Bounds cube = new Bounds(-1, -1, -1, 1, 1, 1);

    @Test
    void aSingleUnboundedSubmissionDisablesClippingForTheWholeStage() {
        for (float depth : new float[] {1.05f, 0, -2, Float.NaN, Float.POSITIVE_INFINITY}) {
            var rect = new EffectBounds(2559, 1439);
            rect.include(projection, new Matrix4f().translation(0, 0, -10), cube);
            assertTrue(rect.x0() > 0 && rect.y0() > 0 && rect.x1() < 2559 && rect.y1() < 1439);
            rect.include(projection, new Matrix4f().translation(0, 0, -depth), cube);
            rect.include(projection, new Matrix4f().translation(1, 0, -10), cube);
            assertFull(rect);
        }
        var rect = new EffectBounds(2559, 1439);
        assertEquals(0, rect.x1());
        rect.include(projection, new Matrix4f(), null);
        assertFull(rect);
    }

    @Test
    void unionContainsAllCornersAfterPerspectiveAndMirroredScale() {
        var rect = new EffectBounds(2559, 1439);
        var roots = new Matrix4f[] {new Matrix4f().translation(-5, 1, -9).rotateY(.5f).scale(-1, .3f, 2),
            new Matrix4f().translation(6, -2, -10).rotateX(.7f).scale(.2f, 1, -1)};
        for (var root : roots)
            rect.include(projection, root, cube);
        assertTrue(rect.x0() > 0 && rect.y0() > 0 && rect.x1() < 2559 && rect.y1() < 1439);
        for (var root : roots) {
            for (int i = 0; i < 8; i++) {
                var clip = new Vector4f((i & 1) * 2 - 1, (i & 2) - 1, (i & 4) / 2 - 1, 1).mul(root).mul(projection);
                float x = (1 + clip.x / clip.w) * 1279.5f;
                float y = (1 + clip.y / clip.w) * 719.5f;
                assertTrue(rect.x0() <= x && x < rect.x1());
                assertTrue(rect.y0() <= y && y < rect.y1());
            }
        }
    }

    private static void assertFull(EffectBounds rect) {
        assertEquals(0, rect.x0());
        assertEquals(0, rect.y0());
        assertEquals(2559, rect.x1());
        assertEquals(1439, rect.y1());
    }
}
