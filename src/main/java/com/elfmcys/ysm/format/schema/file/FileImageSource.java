package com.elfmcys.ysm.format.schema.file;

import com.elfmcys.ysm.buffer.SharedNativeBuffer;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace.Event;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.storage.ModelHashing;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.natives.image.ImageSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/** Reads and validates an encoded image stored as a standalone file. */
public final class FileImageSource implements ImageSource {
    private final Path file;
    private final int expectedSize;
    private final Hash256 expectedHash;
    private final String expectedEncoding;

    public FileImageSource(Path file, int expectedSize, Hash256 expectedHash, String expectedEncoding) {
        this.file = Objects.requireNonNull(file, "file").toAbsolutePath().normalize();
        if (expectedSize < 0) {
            throw new IllegalArgumentException("Expected image size cannot be negative");
        }
        this.expectedSize = expectedSize;
        this.expectedHash = Objects.requireNonNull(expectedHash, "expectedHash");
        this.expectedEncoding = Objects.requireNonNull(expectedEncoding, "expectedEncoding");
    }

    @Override
    public Image open() throws IOException {
        var trace = StorageTrace.capture();
        final SharedNativeBuffer data;
        // Forge's union filesystem exposes builtin covers through SeekableByteChannel only.
        try (var channel = Files.newByteChannel(file)) {
            if (channel.size() != expectedSize)
                throw new IOException("Image file size changed: " + file);
            data = SharedNativeBuffer.allocate(expectedSize);
            var target = data.nio();
            while (target.hasRemaining()) {
                if (channel.read(target) < 0)
                    throw new IOException("Image file truncated: " + file);
            }
            if (channel.size() != expectedSize)
                throw new IOException("Image file size changed: " + file);
        } catch (IOException | RuntimeException failure) {
            StorageTrace.report(trace, Event.FILE_READ_FAILED, "image", file);
            throw failure;
        }
        StorageTrace.report(trace, Event.FILE_READ, "image", file);
        if (!ModelHashing.blake3(data).equals(expectedHash)) {
            throw new IOException("Image file content hash changed: " + file);
        }
        var image = Image.probe(data);
        if (!image.format().name().equalsIgnoreCase(expectedEncoding)) {
            image.close();
            throw new IOException("Image file encoding changed: " + file);
        }
        return image;
    }

    @Override
    public String toString() {
        return file.toString();
    }
}
