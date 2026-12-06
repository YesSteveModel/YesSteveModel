package com.elfmcys.ysm.model.domain;

import java.nio.charset.StandardCharsets;

public final class TextureId {
    public static final int MAX_SELECTION_BYTES = 256;

    private TextureId() {}

    public static boolean fitsSelection(String texture) {
        return texture.getBytes(StandardCharsets.UTF_8).length <= MAX_SELECTION_BYTES;
    }
}
