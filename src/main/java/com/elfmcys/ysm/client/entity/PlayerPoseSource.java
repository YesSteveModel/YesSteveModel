package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import org.jetbrains.annotations.Nullable;

/** Evaluation and history follow the pose source. Drawing still borrows the original pass. */
enum PlayerPoseSource {
    WORLD(RenderContext.levelImmutable()), INVENTORY(new RenderContext(false, false, false, true, false, false, false)),
    PAPER_DOLL(new RenderContext(false, false, false, false, true, false, false)),
    SHADOW(new RenderContext(false, true, false, false, false, false, false));

    private final RenderContext context;

    PlayerPoseSource(RenderContext context) {
        this.context = context;
    }

    RenderContext context() {
        return context;
    }

    /** For installed world players only. A null result leaves the request on its animation-only path. */
    static @Nullable PlayerPoseSource select(RenderContext pass, boolean localFirstPerson, boolean individualExtra,
        boolean individualShadow) {
        if (pass.offScreen() || pass.firstPersonMod())
            return null;
        if (pass.inventory())
            return INVENTORY;
        if (pass.paperDoll())
            return individualExtra ? PAPER_DOLL : WORLD;
        if (pass.irisShadow())
            return localFirstPerson && individualShadow ? SHADOW : WORLD;
        return pass.level() ? WORLD : null;
    }
}
