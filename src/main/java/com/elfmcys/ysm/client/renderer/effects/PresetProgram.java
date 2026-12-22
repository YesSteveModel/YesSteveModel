package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.client.entity.EffectSnapshot.Instance;
import com.elfmcys.ysm.format.schema.model.effects.EffectPreset;
import com.elfmcys.ysm.natives.NativeShaderValidator.Variant;
import org.jetbrains.annotations.Nullable;

/** Physical inputs for direct world presets. Dissolve and scan differ only in the last control word. */
enum PresetProgram {
    SKIN(Variant.FRESNEL, Variant.FRESNEL_DUAL), SHELL(Variant.FRESNEL_SHELL, Variant.FRESNEL_SHELL_DUAL),
    MATCAP(Variant.MATCAP, null), NOISE(Variant.NOISE, Variant.NOISE_DUAL), STAR(Variant.STAR, Variant.STAR_DUAL);

    final Variant direct;
    final @Nullable Variant dual;

    PresetProgram(Variant direct, @Nullable Variant dual) {
        this.direct = direct;
        this.dual = dual;
    }

    static PresetProgram primary(EffectPreset preset) {
        return switch (preset.kind()) {
            case FRESNEL -> SKIN;
            case MATCAP -> MATCAP;
            case SCAN, DISSOLVE -> NOISE;
            case STAR -> STAR;
            case OUTLINE, AURA, RIM -> throw new IllegalArgumentException("Contours have no direct output");
        };
    }

    // Size, tint and intensity are finite nonnegative floats. A dissolving black part still replaces the background.
    static boolean visible(EffectPreset preset, Instance instance) {
        var words = instance.parameters();
        return switch (preset.kind()) {
            case DISSOLVE -> Float.intBitsToFloat(words[4]) < 1;
            case SCAN -> edge(words);
            case FRESNEL, RIM -> tinted(words);
            case STAR -> words[4] > 0 && words[5] > 0 && tinted(words);
            case MATCAP, OUTLINE, AURA -> words[3] > 0;
        };
    }

    boolean emits(Instance instance) {
        var words = instance.parameters();
        return dual != null && words[6] > 0 && (this != NOISE || edge(words));
    }

    private static boolean edge(int[] words) {
        return words[4] > 0 && Float.intBitsToFloat(words[4]) < 1 && words[5] > 0 && tinted(words);
    }

    private static boolean tinted(int[] words) {
        return words[3] > 0 && (words[0] > 0 || words[1] > 0 || words[2] > 0);
    }
}
