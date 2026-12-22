package com.elfmcys.ysm.client.entity;

import java.util.Arrays;

/** Freeze at sampling. A late sync can write for the next sample without touching an earlier result. */
final class EffectBoneOverrides {
    private final int count;
    private float[] bloom;
    private float[] distortion;
    private boolean bloomShared;
    private boolean distortionShared;

    EffectBoneOverrides(int count) {
        this.count = count;
    }

    boolean hasBloom() {
        return bloom != null;
    }

    void clear(int mask) {
        if ((mask & EffectSettings.BLOOM) != 0)
            bloom = null;
        if ((mask & EffectSettings.DISTORTION) != 0)
            distortion = null;
    }

    void bloom(int index, float intensity, float r, float g, float b) {
        int offset = index * 4;
        if (bloom == null) {
            bloom = new float[count * 4];
            for (int i = 3; i < bloom.length; i += 4)
                bloom[i] = -1;
        } else if (bloomShared) {
            if (bloom[offset] == r && bloom[offset + 1] == g && bloom[offset + 2] == b
                && bloom[offset + 3] == intensity)
                return;
            bloom = bloom.clone();
        }
        bloomShared = false;
        bloom[offset] = r;
        bloom[offset + 1] = g;
        bloom[offset + 2] = b;
        bloom[offset + 3] = intensity;
    }

    void distortion(int index, float strength) {
        if (distortion == null) {
            if (strength == 1)
                return;
            distortion = new float[count];
            Arrays.fill(distortion, 1);
        } else if (distortionShared) {
            if (distortion[index] == strength)
                return;
            distortion = distortion.clone();
        }
        distortionShared = false;
        distortion[index] = strength;
    }

    float[] bloom() {
        bloomShared = true;
        return bloom;
    }

    float[] distortion() {
        distortionShared = true;
        return distortion;
    }
}
