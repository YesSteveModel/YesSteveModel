package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.client.renderer.effects.EffectsFramePlan.Geometry;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectBlend;

import static com.elfmcys.ysm.client.renderer.effects.EffectTargets.PYRAMID;

/**
 * Numeric scratch for one exclusive target set. Only the final selection contributes. A missing projection disables
 * clipping for the outputs of that draw, independently of the other route.
 */
final class EffectCoverage {
    final EffectBounds weighted;
    final EffectBounds emission;
    final EffectBounds resolve;
    final EffectBounds[] down;
    final EffectBounds[] up;
    private final EffectBounds projected;
    boolean localBloom;

    EffectCoverage(int width, int height, int levels) {
        weighted = new EffectBounds(width, height);
        emission = new EffectBounds(width, height);
        resolve = new EffectBounds(width, height);
        projected = new EffectBounds(width, height);
        down = new EffectBounds[levels];
        up = new EffectBounds[levels - 1];
        for (int i = 0; i < levels; i++) {
            int w = PYRAMID[i].size(width);
            int h = PYRAMID[i].size(height);
            down[i] = new EffectBounds(w, h);
            if (i < up.length)
                up[i] = new EffectBounds(w, h);
        }
    }

    void reset() {
        weighted.clear();
        emission.clear();
    }

    void include(EffectView view, Geometry item) {
        boolean oit = item.blend() == EffectBlend.WEIGHTED_OIT;
        if ((!oit || weighted.full()) && (!item.emits() || emission.full()))
            return;
        if (item.stars() != null) {
            item.stars().include(emission);
            return;
        }
        var body = item.body();
        var spec = item.instance() == null ? null : body.source().entry(item.instance()).definition();
        boolean displaced = spec != null && spec.hasGeometry() && spec.geometry().hasVertex();
        projected.clear();
        projected.include(view.viewProj(), body.modelToCameraRelative(), displaced ? null : item.slice().bounds());
        if (oit)
            weighted.include(projected);
        if (item.emits())
            emission.include(projected);
    }

    void bloom() {
        resolve.clear();
        if (!emission.full()) {
            // One extra source texel covers linear filtering beyond the outermost tap at offsets 1, 2 and 0.
            down[0].firstLevel(emission);
            int last = down.length - 1;
            for (int i = 1; i <= last; i++)
                down[i].filtered(down[i - 1], 2);
            var source = down[last];
            for (int i = last - 1; i >= 0; i--) {
                up[i].filtered(source, 3);
                up[i].include(down[i]);
                source = up[i];
            }
            resolve.filtered(source, 1);
        }
        resolve.include(emission);
        // A distant transparent layer can enlarge the final write without increasing the halo's footprint.
        localBloom = !resolve.full();
        resolve.include(weighted);
    }
}
