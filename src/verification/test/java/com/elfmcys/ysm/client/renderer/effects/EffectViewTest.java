package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.natives.render.NativeEffectExtractor.BodyMaterial;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EffectViewTest {
    @Test
    void maskUsesTheSameAlphaComparisonAsTheSubmittingMaterial() {
        for (var type : new BodyMaterial[] {BodyMaterial.CUTOUT, BodyMaterial.TRANSLUCENT}) {
            var vanilla = EffectsFrame.maskMaterial(type, false);
            assertEquals(.1f, vanilla.alphaCutoff());
            assertFalse(vanilla.cutoffAfterModulation());
            var shaders = EffectsFrame.maskMaterial(type, true);
            assertTrue(.1f < shaders.alphaCutoff());
            assertEquals(.1f, Math.nextDown(shaders.alphaCutoff()));
            assertTrue(shaders.cutoffAfterModulation());
        }
        assertEquals(0, EffectsFrame.maskMaterial(BodyMaterial.OUTLINE, false).alphaCutoff());
    }

    @Test
    void worldProjectionSurvivesHandCameraAndUsesColumnVectors() {
        var view = new Matrix4f().rotateY((float)(Math.PI / 2));
        var projection = new Matrix4f().perspective((float)(Math.PI / 2), 2, 1, 5);
        var forward = new Vector3f(1, 0, 0);
        var snapshot = new EffectView(view, projection, 1000000.01, 2, -1000000.03, forward, 1, 5, .25f, false, 1);
        view.identity();
        projection.identity();
        forward.zero();

        assertEquals(1000000.01, snapshot.cameraX());
        assertEquals(-1000000.03, snapshot.cameraZ());
        assertEquals(new Vector3f(1, 0, 0), snapshot.cameraForward());
        var world = new Vector4f(2, 1, -1, 1);
        var clip = new Vector4f(-.5f, 1, .5f, 2);
        assertTrue(clip.equals(snapshot.viewProj().transform(world, new Vector4f()), 1e-5f));
        assertTrue(world.equals(snapshot.invViewProj().transform(clip, new Vector4f()), 1e-5f));
    }

    @Test
    void noTerrainFogMeansAllZeroIncludingAlpha() {
        var snapshot = new EffectView(new Matrix4f(), new Matrix4f(), 0, 0, 0, new Vector3f(1, 0, 0), 1, 5, 0, true, 1);
        var color = new float[] {0, 1, .5f, 1};
        assertEquals(new Vector4f(0), snapshot.fogColor());
        snapshot.terrainFog(color, -1, 1);
        color[1] = 0;
        assertEquals(new Vector4f(0, 1, .5f, 1), snapshot.fogColor());
        assertEquals(-1, snapshot.fogStart());
        assertEquals(1, snapshot.fogEnd());
        for (var range : new float[][] {{3, 3}, {Float.MAX_VALUE / 2, Float.MAX_VALUE}, {1, Float.NaN},
            {Float.NEGATIVE_INFINITY, 2}}) {
            snapshot.terrainFog(color, range[0], range[1]);
            assertEquals(new Vector4f(0), snapshot.fogColor());
            assertEquals(0, snapshot.fogStart());
            assertEquals(0, snapshot.fogEnd());
        }
        color[0] = Float.NaN;
        snapshot.terrainFog(color, 1, 2);
        assertEquals(new Vector4f(0), snapshot.fogColor());
        assertEquals(0, snapshot.fogEnd());
    }

    @Test
    void nestedCallsCannotBorrowAnotherCallsWindow() {
        try (var outer = EffectsFrameCoordinator.open()) {
            try (var cancelled = EffectsFrameCoordinator.open()) {
                // Early exit before reaching the protected invocation.
            }
            assertSame(outer, EffectsFrameCoordinator.claim());
            assertNull(EffectsFrameCoordinator.claim());
            try (var nested = EffectsFrameCoordinator.open()) {
                assertSame(nested, EffectsFrameCoordinator.claim());
                assertNull(EffectsFrameCoordinator.claim());
            }
            assertNull(EffectsFrameCoordinator.claim());
        }
        assertNull(EffectsFrameCoordinator.claim());
        assertNull(EffectsFrameCoordinator.current());
    }
}
