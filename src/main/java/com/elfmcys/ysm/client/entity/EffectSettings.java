package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.config.ClientConfig.OculusBloomMode;
import com.elfmcys.ysm.model.resource.client.render.EffectParameterPlan.Entry;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectRoute;

/**
 * Shared presentation policy. Forge reloads may originate outside the render thread. Only publishers coordinate;
 * sessions consume a single immutable version and catch up with any intervening revocations on their next turn.
 */
public final class EffectSettings {
    static final int BLOOM = 1, DISTORTION = 2, CAMERA = 4, GEOMETRY = 8, SCREEN = 16, PRESETS = 512;
    static final int SELF = 32, OTHER = 64, VEHICLE = 128, PROJECTILE = 256;
    static final int FEATURES = BLOOM | DISTORTION | CAMERA | GEOMETRY | SCREEN | PRESETS;
    private static final int SUBJECTS = SELF | OTHER | VEHICLE | PROJECTILE;
    private static volatile EffectSettings current = defaults(false);

    public enum Feature {
        LIGHT(BLOOM), FLOW(DISTORTION), UBER(CAMERA), CUSTOM(GEOMETRY), LOCAL(SCREEN), PRESET(PRESETS);

        final int permission;

        Feature(int permission) {
            this.permission = permission;
        }
    }

    private final int allowed;
    private final long[] revoked;
    private final boolean shaders;
    private final boolean weighted;
    private final float bloomScale;
    private final float bloomCap;
    private final float cameraCap;

    EffectSettings(EffectSettings previous, int allowed, boolean shaders, boolean weighted, OculusBloomMode mode,
        float scale, float bloomCap, float cameraCap) {
        float factor = shaders ? switch (mode) {
            case ALWAYS -> 1f;
            case REDUCED -> .5f;
            case OFF_UNDER_SHADERS -> 0f;
        } : 1f;
        this.shaders = shaders;
        this.weighted = weighted;
        this.bloomScale = scale * factor;
        this.bloomCap = bloomCap;
        this.cameraCap = cameraCap;
        this.allowed = bloomScale > 0 && bloomCap > 0 ? allowed : allowed & ~BLOOM;
        revoked = previous == null ? new long[Integer.bitCount(FEATURES | SUBJECTS)] : previous.revoked.clone();
        // A paused or masked subject may miss arbitrarily many transitions, including off followed by on.
        if (previous != null)
            for (int bits = previous.allowed & ~this.allowed; bits != 0; bits &= bits - 1)
                revoked[Integer.numberOfTrailingZeros(bits)]++;
    }

    public static EffectSettings defaults(boolean enabled) {
        return new EffectSettings(null, SUBJECTS | (enabled ? FEATURES : 0), false, enabled, OculusBloomMode.ALWAYS, 1,
            4, 1);
    }

    public static EffectSettings current() {
        return current;
    }

    public static synchronized void reload() {
        load(current.shaders);
    }

    public static void observeShaders(boolean shaders) {
        if (current.shaders != shaders)
            synchronized (EffectSettings.class) {
                load(shaders);
            }
    }

    private static void load(boolean shaders) {
        int mask =
            (ClientConfig.DISABLE_SELF_MODEL.get() ? 0 : SELF) | (ClientConfig.DISABLE_OTHER_MODEL.get() ? 0 : OTHER)
                | (ClientConfig.DISABLE_VEHICLE_MODEL.get() ? 0 : VEHICLE)
                | (ClientConfig.DISABLE_PROJECTILE_MODEL.get() ? 0 : PROJECTILE);
        boolean enabled = ClientConfig.EFFECTS_ENABLED.get();
        if (enabled)
            mask |= (ClientConfig.BLOOM_ENABLED.get() ? BLOOM : 0)
                | (ClientConfig.DISTORTION_ENABLED.get() ? DISTORTION : 0)
                | (ClientConfig.CAMERA_FX_ENABLED.get() ? CAMERA : 0)
                | (ClientConfig.BUILTIN_WORLD_PRESETS_ENABLED.get() ? PRESETS : 0)
                | (ClientConfig.CUSTOM_GEOMETRY_SHADERS_ENABLED.get() ? GEOMETRY : 0)
                | (ClientConfig.CUSTOM_SCREEN_POST_ENABLED.get() ? SCREEN : 0);
        var next = new EffectSettings(current, mask, shaders, enabled && ClientConfig.WEIGHTED_OIT_ENABLED.get(),
            ClientConfig.OCULUS_BLOOM_MODE.get(), ClientConfig.BLOOM_INTENSITY_SCALE.get().floatValue(),
            ClientConfig.BLOOM_INTENSITY_CAP.get().floatValue(),
            ClientConfig.CAMERA_FX_INTENSITY_CAP.get().floatValue());
        // In particular, a hands-only change must not revoke a body observation between render stages.
        if (next.allowed != current.allowed || next.weighted != current.weighted || next.shaders != current.shaders
            || next.bloomScale != current.bloomScale || next.bloomCap != current.bloomCap
            || next.cameraCap != current.cameraCap)
            current = next;
    }

    int revokedSince(EffectSettings previous) {
        int mask = previous.allowed & ~allowed;
        for (int i = 0; i < revoked.length; i++)
            if (revoked[i] != previous.revoked[i])
                mask |= 1 << i;
        return mask;
    }

    int permissions(int subject) {
        return (allowed & subject) == 0 ? 0 : allowed & (subject == SELF ? FEATURES : FEATURES & ~(SCREEN | CAMERA));
    }

    boolean retainsSubject(EffectSettings admitted, int subject) {
        return (admitted.allowed & allowed & subject) != 0 && uninterrupted(admitted, subject);
    }

    private boolean uninterrupted(EffectSettings admitted, int bit) {
        if (this == admitted)
            return true;
        int i = Integer.numberOfTrailingZeros(bit);
        return revoked[i] == admitted.revoked[i];
    }

    /** Feature checks assume an eligible subject. A new setting can narrow an existing grant but cannot add one. */
    public boolean retains(EffectSettings admitted, Feature feature) {
        int bit = feature.permission;
        return (admitted.allowed & allowed & bit) != 0 && uninterrupted(admitted, bit)
            && (feature != Feature.UBER || cameraCap > 0);
    }

    /** The second output of a dual-route declaration is optional. Its overlay needs only geometry permission. */
    public boolean retains(EffectSettings admitted, Entry entry) {
        int required = needs(entry);
        return (allowed & admitted.allowed & required) == required
            && (this == admitted || (revokedSince(admitted) & required) == 0);
    }

    static int needs(Entry entry) {
        if (entry.preset() != null)
            return PRESETS;
        var spec = entry.definition();
        if (spec.hasScreen())
            return SCREEN;
        if (spec.hasDistortion())
            return DISTORTION;
        return spec.geometry().routeUnsafe() == EffectRoute.EMISSION ? GEOMETRY | BLOOM : GEOMETRY;
    }

    public boolean shaders() {
        return shaders;
    }

    public boolean weightedOit() {
        return weighted;
    }

    /** Includes the current shader-pack factor. Apply only once after combining the core and halo. */
    public float bloomScale() {
        return bloomScale;
    }

    public float bloomCap() {
        return bloomCap;
    }

    public float cameraCap() {
        return cameraCap;
    }
}
