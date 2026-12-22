package com.elfmcys.ysm.model.resource.client;

import com.elfmcys.ysm.format.schema.model.ModelFileView;

/**
 * Physical client fact published in the model write window. Zero means that only the fixed asset limits apply. Compare
 * the actual selected representation, including unused targets and skins.
 */
public final class ModelTextureLimit {
    private static int maximum;

    private ModelTextureLimit() {}

    public static int maximum() {
        return maximum;
    }

    /** Returns whether existing eligibility decisions need to be revisited. */
    public static boolean publish(int reported) {
        int previous = maximum;
        maximum = Math.max(0, reported);
        return previous != maximum;
    }

    public static boolean allows(int longestEdge) {
        return maximum == 0 || longestEdge <= maximum;
    }

    public static boolean allows(ModelFileView model) {
        return maximum == 0 || allows(model.largestTexture().longestEdge());
    }
}
