package com.elfmcys.ysm.client.entity;

import java.util.List;
import org.jetbrains.annotations.Nullable;

/**
 * Values of one completed world sample, independent of the rendering borrow. Instances follow declaration order,
 * condition first, then pulses in acceptance order. Arrays are read-only and stay valid across later samples.
 */
public record EffectSnapshot(float time, List<Instance> instances, @Nullable Camera camera, @Nullable float[] bloomRgbi,
    @Nullable float[] distortionMultiplier) {

    public record Instance(int index, double startupX, double startupY, double startupZ, float age, float duration,
        float a, float b, float c, float d, int[] parameters) {
        public float progress() {
            return duration > 0 ? Math.min(age / duration, 1f) : 0;
        }

        public float arg(int index) {
            return switch (index) {
                case 0 -> a;
                case 1 -> b;
                case 2 -> c;
                case 3 -> d;
                default -> 0;
            };
        }
    }

    public enum Channel {
        RADIAL_BLUR, CHROMATIC_ABERRATION, VIGNETTE, FOCUS_LINES, DESATURATE, INVERT, TINT, FLASH;

        static @Nullable Channel parse(String name) {
            return switch (name) {
                case "radial_blur" -> RADIAL_BLUR;
                case "chromatic_aberration" -> CHROMATIC_ABERRATION;
                case "vignette" -> VIGNETTE;
                case "focus_lines" -> FOCUS_LINES;
                case "desaturate" -> DESATURATE;
                case "invert" -> INVERT;
                case "tint" -> TINT;
                case "flash" -> FLASH;
                default -> null;
            };
        }
    }

    /** Carry the winning values unchanged through the hand window. Apply the live cap only when packing the draw. */
    public record Camera(float[] weights, float red, float green, float blue) {
        public float weight(Channel channel) {
            return weights[channel.ordinal()];
        }

        public float cappedWeight(int channel, float limit) {
            return Math.min(weights[channel], limit);
        }
    }
}
