package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.config.ClientConfig.OculusBloomMode;

import static com.elfmcys.ysm.client.entity.EffectSettings.*;

public final class TestEffectSettings {
    private TestEffectSettings() {}

    public static EffectSettings withoutCamera() {
        int allowed = (FEATURES | SELF | OTHER | VEHICLE | PROJECTILE) & ~CAMERA;
        return new EffectSettings(defaults(true), allowed, false, true, OculusBloomMode.ALWAYS, 1, 4, 1);
    }
}
