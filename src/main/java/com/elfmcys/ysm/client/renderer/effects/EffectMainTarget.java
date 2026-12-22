package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.client.renderer.effects.gl.GlCapabilityProbe;
import com.elfmcys.ysm.client.renderer.effects.gl.GlStateGuard;

/**
 * Borrowed only inside the current stage callback. Re-establish the required bindings after target inspection.
 * <p>
 * Seam: [host state](docs/architecture/rendering/effects-gl-state.md#宿主状态).
 */
public record EffectMainTarget(GlCapabilityProbe capabilities, GlCapabilityProbe.Main main, GlStateGuard guard) {
    public interface Storage {
        long ysm$storageGeneration();
    }
}
