package com.elfmcys.ysm.geckolib3.geo;

import com.elfmcys.ysm.natives.render.RenderContextType;

/**
 * Animation evaluation context. The immutable bit is resolved by the animatable's whitelist; callers must not treat an
 * unknown scope as immutable.
 */
public record RenderContext(boolean level, boolean irisShadow, boolean firstPersonMod, boolean inventory,
    boolean paperDoll, boolean offScreen, boolean immutable) {
    public static RenderContext levelImmutable() {
        return new RenderContext(true, false, false, false, false, false, true);
    }

    public RenderContext withImmutable(boolean value) {
        if (immutable == value) {
            return this;
        }
        return new RenderContext(level, irisShadow, firstPersonMod, inventory, paperDoll, offScreen, value);
    }

    public boolean isWorldBody() {
        return level && !irisShadow && !firstPersonMod && !inventory && !paperDoll && !offScreen;
    }

    public boolean observesWorldPhysics() {
        return (level || irisShadow || offScreen) && !firstPersonMod && !inventory && !paperDoll;
    }

    public RenderContextType nativeType() {
        if (irisShadow) {
            return RenderContextType.IRIS_SHADOW;
        }
        if (inventory || paperDoll) {
            return RenderContextType.GUI;
        }
        return level || firstPersonMod || offScreen ? RenderContextType.LEVEL : RenderContextType.GUI;
    }

    public boolean guiEvaluation() {
        return inventory || paperDoll || nativeType() == RenderContextType.GUI;
    }
}
