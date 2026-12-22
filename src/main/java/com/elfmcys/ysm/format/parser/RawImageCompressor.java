package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.format.schema.model.TextureDimensions;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.natives.image.ImageEncoder;

import java.io.IOException;
import java.util.function.Consumer;

final class RawImageCompressor {
    static final Policy LOSSLESS_TEXTURE = new Policy(Mode.TEXTURE, 0, 0);
    static final Policy EFFECT_TEXTURE = new Policy(Mode.EFFECT, 0, 0);
    static final Policy GUI_IMAGE = new Policy(Mode.DECORATION, 260, 450);
    static final Policy AUTHOR_AVATAR = new Policy(Mode.DECORATION, 320, 320);
    static final Policy MODEL_ICON = new Policy(Mode.DECORATION, 192, 192);
    static final Policy MODEL_THUMBNAIL = new Policy(Mode.DECORATION, 156, 270);

    private final Codec codec;

    RawImageCompressor() {
        this(new NativeCodec());
    }

    RawImageCompressor(Codec codec) {
        this.codec = codec;
    }

    Image prepare(NativeBuffer data, Policy policy, boolean recompress, String path,
        Consumer<RawModelDiagnostic> diagnostics) throws IOException {
        var texture = policy.mode() == Mode.TEXTURE || policy.mode() == Mode.EFFECT;
        try (var original = texture ? Image.probeStatic(data, TextureDimensions::require) : Image.probe(data)) {
            if (policy.mode() == Mode.EFFECT && original.format() == Image.Format.ZTX)
                throw new IOException("Unsupported effect image format");
            var mandatory = texture && Math.max(original.width(), original.height()) == TextureDimensions.MAX_EDGE;
            if (mandatory || policy.mode() == Mode.EFFECT) {
                // Effect pixels must decode even on passthrough. Mandatory encoding cannot fall back to the input.
                try (var pixels = codec.decode(original)) {
                    return mandatory ? codec.encode(pixels, original.width(), original.height(), LOSSLESS_TEXTURE)
                        : original.share();
                }
            }
            return recompress ? compress(original, policy, path, diagnostics) : original.share();
        }
    }

    Image compress(Image original, Policy policy, String path, Consumer<RawModelDiagnostic> diagnostics) {
        if (!policy.supports(original.format())) {
            return original.share();
        }

        try (var pixels = codec.decode(original)) {
            return codec.encode(pixels, original.width(), original.height(), policy);
        } catch (IOException error) {
            diagnostics.accept(new RawModelDiagnostic(RawModelDiagnostic.Kind.IMAGE_RECOMPRESSION_FAILED, path,
                "Kept the original image after recompression failed: " + error.getMessage()));
            return original.share();
        }
    }

    enum Mode {
        TEXTURE, EFFECT, DECORATION
    }

    record Policy(Mode mode, int maxWidth, int maxHeight) {
        boolean supports(Image.Format format) {
            return format == Image.Format.PNG;
        }
    }

    interface Codec {
        NativeStorage decode(Image image) throws IOException;

        Image encode(NativeBuffer pixels, int width, int height, Policy policy) throws IOException;
    }

    private static final class NativeCodec implements Codec {
        @Override
        public NativeStorage decode(Image image) throws IOException {
            return image.decodeToBuffer();
        }

        @Override
        public Image encode(NativeBuffer pixels, int width, int height, Policy policy) throws IOException {
            if (policy.mode() == Mode.TEXTURE) {
                return ImageEncoder.encodeLossless(pixels, width, height);
            }
            return ImageEncoder.encodeLossy(pixels, width, height, policy.maxWidth(), policy.maxHeight());
        }
    }
}
