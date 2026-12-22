package com.elfmcys.ysm.format.schema.file;

import com.elfmcys.ysm.natives.image.ImageSource;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.Objects;

/** Effect sources returned by RenderTargetView.admitEffectImages are independent of the original read phase. */
public record PBRImageSources(ImageSource uv, @Nullable ImageSource normal, @Nullable ImageSource specular,
    @Nullable ImageSource emissive, Map<String, ImageSource> effectTextures) {
    public PBRImageSources(ImageSource uv, @Nullable ImageSource normal, @Nullable ImageSource specular) {
        this(uv, normal, specular, null, Map.of());
    }

    public PBRImageSources {
        Objects.requireNonNull(uv, "uv");
        effectTextures = Map.copyOf(effectTextures);
    }
}
