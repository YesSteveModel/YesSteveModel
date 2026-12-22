package com.elfmcys.ysm.natives.legacy;

import com.elfmcys.ysm.format.schema.file.FileChunkDataSource;
import com.elfmcys.ysm.format.schema.model.ModelFileView;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class NativeLegacyIntegrationTest {
    @TempDir
    Path temp;

    @Test
    void reopensLosslessWideTexturesFromEncryptedV3() throws Exception {
        // Synthetic inner-v32 fixtures contain one constant texture, including hidden RGB in the PNG.
        var importer = new LegacyModelImporter();
        for (var format : new String[] {"PNG", "JPEG"}) {
            var staged = importer.stage(fixture(format + "-16384x128.ysm"), temp).stagedContainer();
            try (var channel = Files.newByteChannel(staged)) {
                var view = new ModelFileView(channel);
                var uv = view.getManifest().renderTargets().get(0).textures().get("skin").uv();
                assertEquals(16384, uv.width());
                assertEquals(128, uv.height());
                assertEquals("ZTX", uv.format());
                try (var image = view.getFileView().imageBlobSource(new FileChunkDataSource(staged), uv).open();
                    var pixels = image.decodeToBuffer()) {
                    assertEquals(Image.Format.ZTX, image.format());
                    var bytes = pixels.nio().order(ByteOrder.BIG_ENDIAN);
                    assertEquals(16384 * 128 * 4, bytes.remaining());
                    int expected = format.equals("PNG") ? 0x11223300 : 0x3f3f3fff;
                    while (bytes.hasRemaining()) {
                        if (bytes.getInt() != expected)
                            fail("Unexpected " + format + " pixel at byte " + (bytes.position() - 4));
                    }
                }
            }
        }
    }

    @Test
    void locatesRejectedTextureInSourceOrder() throws Exception {
        var source = fixture("PNG-16385x1.ysm");
        var error = assertThrows(LegacyModelImportException.class, () -> new LegacyModelImporter().stage(source, temp));
        assertEquals(NativeLegacyStatus.RESOURCE_LIMIT.code(), error.statusCode());
        assertEquals("player/textures[0]/image[0] 16385x1 outside 1..16384 per side or 16777216 pixels",
            error.textureDiagnostic());
    }

    private Path fixture(String name) throws Exception {
        var path = temp.resolve(name);
        try (var input = getClass().getResourceAsStream("/format/legacy/" + name)) {
            Files.copy(input, path);
        }
        return path;
    }

    @Test
    void invokesEnvelopeRouterRegisteredByTheMainLibrary() throws Exception {
        assertStatus(temp.resolve("missing.ysm"), NativeLegacyStatus.SOURCE_IO);

        assertBytes("empty", new byte[0], NativeLegacyStatus.INVALID_CONTENT);
        assertBytes("other", new byte[] {'O', 'T', 'H', 'E', 'R'}, NativeLegacyStatus.INVALID_CONTENT);
        for (var length = 1; length < 4; length++) {
            assertBytes("raw-prefix-" + length, Arrays.copyOf(rawHeader(1), length),
                NativeLegacyStatus.INVALID_CONTENT);
        }
        for (var length = 4; length < 8; length++) {
            assertBytes("raw-truncated-" + length, Arrays.copyOf(rawHeader(1), length),
                NativeLegacyStatus.INVALID_CONTENT);
        }

        assertBytes("raw-v1", rawHeader(1), NativeLegacyStatus.INVALID_CONTENT);
        assertBytes("raw-v2", rawHeader(2), NativeLegacyStatus.INVALID_CONTENT);
        assertBytes("raw-v3", rawHeader(3), NativeLegacyStatus.INVALID_CONTENT);
        assertBytes("raw-v4", rawHeader(4), NativeLegacyStatus.INVALID_CONTENT);

        for (var length = 4; length < 7; length++) {
            assertBytes("encrypted-prefix-" + length, Arrays.copyOf(encryptedHeader(3), length),
                NativeLegacyStatus.INVALID_CONTENT);
        }
        assertBytes("encrypted-summary-truncated", Arrays.copyOf(encryptedHeader(3), 7),
            NativeLegacyStatus.INVALID_CONTENT);
        assertBytes("encrypted-version-truncated", Arrays.copyOf(encryptedHeader(3), 8),
            NativeLegacyStatus.INVALID_CONTENT);
        assertBytes("encrypted-v3-body-truncated", encryptedHeader(3), NativeLegacyStatus.INVALID_CONTENT);
        assertBytes("encrypted-v4", encryptedHeader(4), NativeLegacyStatus.UNSUPPORTED_VERSION);
    }

    private static byte[] rawHeader(int version) {
        return ByteBuffer.allocate(8).put(new byte[] {'Y', 'S', 'G', 'P'}).putInt(version).array();
    }

    private static byte[] encryptedHeader(int version) {
        return ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .put(new byte[] {(byte)0xEF, (byte)0xBB, (byte)0xBF, 'Y', 'S', 'G', 'P', 0}).putInt(version).array();
    }

    private void assertBytes(String name, byte[] bytes, NativeLegacyStatus expected) throws Exception {
        var source = temp.resolve(name + ".ysm");
        Files.write(source, bytes);
        assertStatus(source, expected);
    }

    private static void assertStatus(Path path, NativeLegacyStatus expected) {
        var response = NativeLegacyImporter.invoke(path);
        var failure = assertInstanceOf(NativeLegacyProtocol.Failure.class, response);
        assertEquals(expected, failure.status());
    }
}
