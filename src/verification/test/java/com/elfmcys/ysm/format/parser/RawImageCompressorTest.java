package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.format.schema.model.TextureDimensions;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ExtendWith(NativeLibraryExtension.class)
class RawImageCompressorTest {
    private final ArrayList<RawModelDiagnostic> diagnostics = new ArrayList<>();

    @Test
    void limitsSupportedInputFormatsByCompressionMode() {
        assertTrue(RawImageCompressor.LOSSLESS_TEXTURE.supports(Image.Format.PNG));
        assertFalse(RawImageCompressor.LOSSLESS_TEXTURE.supports(Image.Format.JPEG));
        assertFalse(RawImageCompressor.LOSSLESS_TEXTURE.supports(Image.Format.WEBP));

        assertTrue(RawImageCompressor.MODEL_ICON.supports(Image.Format.PNG));
        assertFalse(RawImageCompressor.MODEL_ICON.supports(Image.Format.JPEG));
        assertFalse(RawImageCompressor.MODEL_ICON.supports(Image.Format.WEBP));
        assertFalse(RawImageCompressor.MODEL_ICON.supports(Image.Format.AVIF));
        assertFalse(RawImageCompressor.MODEL_ICON.supports(Image.Format.ZTX));
    }

    @Test
    void skipsUnsupportedFormatsWithoutCallingTheCodec() {
        var codec = new FakeCodec(10);
        var compressor = new RawImageCompressor(codec);
        try (var original = image(Image.Format.WEBP, 100);
            var result = compressor.compress(original, RawImageCompressor.MODEL_ICON, "icon.webp", diagnostics::add)) {
            assertEquals(100, result.data().size());
            assertEquals(0, codec.encodeCalls);
        }
    }

    @Test
    void replacesPngEvenWhenEncodedRepresentationIsLargerAndForwardsLimits() {
        var codec = new FakeCodec(99);
        var compressor = new RawImageCompressor(codec);
        try (var original = image(Image.Format.PNG, 100);
            var result = compressor.compress(original, RawImageCompressor.MODEL_ICON, "icon.png", diagnostics::add)) {
            assertEquals(99, result.data().size());
            assertEquals(192, codec.policy.maxWidth());
            assertEquals(192, codec.policy.maxHeight());
        }

        codec.encodedSize = 101;
        try (var original = image(Image.Format.PNG, 100);
            var result = compressor.compress(original, RawImageCompressor.MODEL_ICON, "icon.png", diagnostics::add)) {
            assertEquals(101, result.data().size());
        }
    }

    @Test
    void keepsTheOriginalWhenRecompressionFails() {
        var codec = new FakeCodec(10);
        codec.fail = true;
        var compressor = new RawImageCompressor(codec);
        try (var original = image(Image.Format.PNG, 100); var result =
            compressor.compress(original, RawImageCompressor.MODEL_THUMBNAIL, "ui/thumbnail.png", diagnostics::add)) {
            assertEquals(100, result.data().size());
            assertEquals(1, diagnostics.size());
            assertEquals(RawModelDiagnostic.Kind.IMAGE_RECOMPRESSION_FAILED, diagnostics.get(0).kind());
            assertEquals("ui/thumbnail.png", diagnostics.get(0).location());
            assertTrue(diagnostics.get(0).detail().contains("test failure"));
        }
    }

    @Test
    void textureLimitsPrecedeCodecCallsAndRequiredEncodingNeverFallsBack() throws Exception {
        var codec = new FakeCodec(10);
        codec.fail = true;
        var compressor = new RawImageCompressor(codec);
        try (var invalid = png(1, 16385); var valid = png(16384, 1)) {
            for (var policy : List.of(RawImageCompressor.LOSSLESS_TEXTURE, RawImageCompressor.EFFECT_TEXTURE)) {
                var before = codec.decodeCalls;
                assertThrows(TextureDimensions.Invalid.class,
                    () -> compressor.prepare(invalid, policy, true, "test.png", diagnostics::add));
                assertEquals(before, codec.decodeCalls);
                assertEquals(before, codec.encodeCalls);
                assertThrows(IOException.class,
                    () -> compressor.prepare(valid, policy, false, "test.png", diagnostics::add));
                assertEquals(before + 1, codec.decodeCalls);
                assertEquals(before + 1, codec.encodeCalls);
                assertTrue(diagnostics.isEmpty());
            }
        }
    }

    private static NativeStorage png(int width, int height) throws IOException {
        var output = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB), "png", output);
        var bytes = NativeBuffer.allocate(output.size());
        bytes.nio().put(output.toByteArray());
        return bytes;
    }

    private static Image image(Image.Format format, int size) {
        return Image.adopt(format, 32, 32, NativeBuffer.allocate(size));
    }

    private static final class FakeCodec implements RawImageCompressor.Codec {
        private int encodedSize;
        private int decodeCalls;
        private int encodeCalls;
        private boolean fail;
        private RawImageCompressor.Policy policy;

        private FakeCodec(int encodedSize) {
            this.encodedSize = encodedSize;
        }

        @Override
        public NativeStorage decode(Image image) {
            decodeCalls++;
            return NativeBuffer.move(ByteBuffer.allocateDirect(image.width() * image.height() * 4));
        }

        @Override
        public Image encode(NativeBuffer pixels, int width, int height, RawImageCompressor.Policy policy)
            throws IOException {
            encodeCalls++;
            this.policy = policy;
            if (fail) {
                throw new IOException("test failure");
            }
            return Image.adopt(Image.Format.WEBP, width, height, NativeBuffer.allocate(encodedSize));
        }
    }
}
