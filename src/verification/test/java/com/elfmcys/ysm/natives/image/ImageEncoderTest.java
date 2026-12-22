package com.elfmcys.ysm.natives.image;

import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.ByteOrder;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(NativeLibraryExtension.class)
class ImageEncoderTest {
    private static final byte[] TWO_RED = HexFormat.of().parseHex("ff0000ffff0000ff");
    private static final byte[] TWO_DISTINCT = HexFormat.of().parseHex("103254007698ba7f");

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void smallImagesRoundTripEvenWhenTheEncodedBytesOutgrowThePixels(boolean lossy) throws IOException {
        for (var rgba : new byte[][] {TWO_RED, TWO_DISTINCT}) {
            try (var pixels = NativeBuffer.allocate(rgba.length)) {
                pixels.nio().put(rgba);
                var encoded =
                    lossy ? ImageEncoder.encodeLossy(pixels, 2, 1, 2, 1) : ImageEncoder.encodeLossless(pixels, 2, 1);
                try (encoded) {
                    assertTrue(encoded.data().size() > rgba.length);
                    assertRoundTrip(rgba, 2, 1, encoded);
                    System.out.printf("%s %s %d bytes%n", lossy ? "lossy policy" : "lossless",
                        HexFormat.of().formatHex(rgba), encoded.data().size());
                }
                assertThrows(IllegalStateException.class, encoded::data);
            }
        }
    }

    @Test
    void ordinarySizeRetainsAllPixelChannels() throws IOException {
        var rgba = new byte[32 * 32 * 4];
        for (int offset = 0; offset < rgba.length; offset += TWO_DISTINCT.length)
            System.arraycopy(TWO_DISTINCT, 0, rgba, offset, TWO_DISTINCT.length);
        try (var pixels = NativeBuffer.allocate(rgba.length)) {
            pixels.nio().put(rgba);
            try (var encoded = ImageEncoder.encodeLossless(pixels, 32, 32)) {
                assertRoundTrip(rgba, 32, 32, encoded);
                System.out.printf("32 x 32 RGBA %d bytes%n", encoded.data().size());
            }
        }
    }

    @Test
    void lossyResizeReturnsTheActualAvifDimensions() throws IOException {
        var size = 128;
        try (var pixels = NativeBuffer.allocate(size * size * 4)) {
            var rgba = pixels.nio();
            while (rgba.hasRemaining())
                rgba.put(TWO_RED);
            try (var encoded = ImageEncoder.encodeLossy(pixels, size, size, 64, 64);
                var probed = Image.probeStatic(encoded.data()); var decoded = probed.decodeToBuffer()) {
                assertEquals(Image.Format.AVIF, encoded.format());
                assertEquals(Image.Format.AVIF, probed.format());
                assertEquals(64, encoded.width());
                assertEquals(64, encoded.height());
                assertEquals(64, probed.width());
                assertEquals(64, probed.height());
                assertEquals(64 * 64 * 4, decoded.size());
            }
        }
    }

    @Test
    void rejectsShortInputAndKeepsSourceUsableAfterWideLosslessEncoding() throws IOException {
        try (var shortInput = NativeBuffer.allocate(7)) {
            assertThrows(IllegalArgumentException.class, () -> ImageEncoder.encodeLossless(shortInput, 2, 1));
        }
        var rgba = new byte[16_384 * 4];
        System.arraycopy(TWO_DISTINCT, 0, rgba, 0, TWO_DISTINCT.length);
        try (var wideInput = NativeBuffer.allocate(rgba.length)) {
            wideInput.nio().put(rgba);
            try (var encoded = ImageEncoder.encodeLossless(wideInput, 16_384, 1)) {
                assertEquals(Image.Format.ZTX, encoded.format());
                assertPixels(rgba, 16_384, 1, encoded);
            }
            try (var encoded = ImageEncoder.encodeLossless(wideInput.slice(0, 8), 2, 1)) {
                assertPixels(TWO_DISTINCT, 2, 1, encoded);
            }
        }
    }

    private static void assertRoundTrip(byte[] expected, int width, int height, Image encoded) throws IOException {
        assertEquals(Image.Format.WEBP, encoded.format());
        var riff = encoded.data().nio().order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(encoded.data().size() - 8, riff.getInt(4));
        assertPixels(expected, width, height, encoded);
    }

    private static void assertPixels(byte[] expected, int width, int height, Image encoded) throws IOException {
        assertEquals(width, encoded.width());
        assertEquals(height, encoded.height());
        try (var probed = Image.probeStatic(encoded.data()); var decoded = probed.decodeToBuffer()) {
            assertEquals(encoded.format(), probed.format());
            assertEquals(width, probed.width());
            assertEquals(height, probed.height());
            var actual = new byte[decoded.size()];
            decoded.nio().get(actual);
            assertArrayEquals(expected, actual);
        }
    }
}
