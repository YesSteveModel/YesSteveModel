package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.format.schema.file.PBRImageSources;
import com.elfmcys.ysm.format.schema.model.effects.EffectPlan;
import com.elfmcys.ysm.natives.image.ImageSource;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectColorSpace;
import com.elfmcys.ysm.model.domain.Hash256;
import com.google.common.hash.Hashing;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.jetbrains.annotations.Nullable;

/** Immutable admitted sources. Their encoded bytes remain valid independently of the loading phase. */
public final class EffectImages {
    public static final EffectImages EMPTY = new EffectImages(null, List.of());
    private final Binding emissive;
    private final List<List<Binding>> entries;

    private EffectImages(@Nullable Binding emissive, List<List<Binding>> entries) {
        this.emissive = emissive;
        this.entries = entries;
    }

    static EffectImages bind(EffectPlan plan, PBRImageSources sources) throws IOException {
        if (sources.emissive() == null && plan.entries().isEmpty())
            return EMPTY;
        var keys = new HashMap<String, Image>();
        for (var item : sources.effectTextures().entrySet())
            keys.put(item.getKey(), new Image(item.getValue()));
        Binding emission = null;
        if (sources.emissive() != null) {
            var image = new Image(sources.emissive());
            emission = new Binding(0, image, EffectColorSpace.DATA);
        }
        var entries = new ArrayList<List<Binding>>();
        for (var entry : plan.entries()) {
            var definition = entry.definition();
            var preset = entry.preset();
            if (preset != null) {
                var image = preset.textureKey() == null ? null : keys.get(preset.textureKey());
                entries.add(switch (preset.kind()) {
                    case FRESNEL, STAR, OUTLINE, AURA, RIM -> List.of();
                    case MATCAP -> List.of(new Binding(0, image, EffectColorSpace.COLOR));
                    case SCAN, DISSOLVE -> List.of(new Binding(0, image, EffectColorSpace.DATA));
                });
            } else if (definition.hasDistortion()) {
                var image = keys.get(definition.distortion().flowTextureKey());
                entries.add(List.of(new Binding(0, image, EffectColorSpace.DATA)));
            } else {
                var declarations =
                    definition.hasGeometry() ? definition.geometry().textures() : definition.screen().textures();
                var bindings = new ArrayList<Binding>();
                for (var item : declarations)
                    bindings.add(new Binding(item.slot().orElseThrow(), keys.get(item.key()), item.colorSpaceUnsafe()));
                entries.add(List.copyOf(bindings));
            }
        }
        return new EffectImages(emission, List.copyOf(entries));
    }

    /** Custom slots are logical indices. Distortion and emission each have a single slot. */
    public record Binding(int slot, Image image, EffectColorSpace space) {
    }

    public record Content(Hash256 digest, com.elfmcys.ysm.natives.image.Image.Format format, int width, int height) {
    }

    public static final class Image {
        public final ImageSource source;
        public final Content content;

        Image(ImageSource source) throws IOException {
            this.source = source;
            try (var encoded = source.open()) {
                var digest = new Hash256(Hashing.sha256().hashBytes(encoded.data().nio().slice()).asBytes());
                content = new Content(digest, encoded.format(), encoded.width(), encoded.height());
            }
        }
    }

    public @Nullable Binding emissive() {
        return emissive;
    }

    public List<Binding> bindings(int declaration) {
        return entries.get(declaration);
    }
}
