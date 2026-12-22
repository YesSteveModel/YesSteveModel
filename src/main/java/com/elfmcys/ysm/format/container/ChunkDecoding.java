package com.elfmcys.ysm.format.container;

import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.buffer.BufferStorage;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.util.BufferHash;
import com.elfmcys.ysm.natives.Zstd;

import java.io.IOException;

/** Applies and verifies the storage encoding declared by a chunk descriptor. */
public final class ChunkDecoding {
    private ChunkDecoding() {}

    public static BufferStorage decodeZstd(UniBuffer source, AssetContainerView.ChunkInfo chunk, BufferType outputType)
        throws IOException {
        validateStoredSize(source, chunk);
        if (!(source instanceof NativeBuffer input)) {
            try (var copy = source.copyNative()) {
                return decodeZstd(copy, chunk, outputType);
            }
        }
        try {
            var decoded = Zstd.decompressAndValidate(input, chunk.decodeSize(), chunk.hash());
            if (outputType == BufferType.NATIVE)
                return decoded;
            try (decoded) {
                return decoded.copyArray();
            }
        } catch (Zstd.InvalidDataException error) {
            throw AssetLoadException.content(
                "Failed to decode chunk type=" + chunk.type() + " encoding=" + chunk.encoding() + " encodedSize="
                    + chunk.size() + " decodedSize=" + chunk.decodeSize() + " nativeStatus=" + error.getMessage(),
                error);
        }
    }

    public static boolean isZstd(AssetContainerView.ChunkInfo chunk) {
        return "zstd".equals(chunk.encoding());
    }

    /** Only zstd expands at the container layer. Media decodeSize may pack dimensions instead of bytes. */
    public static int logicalSize(String encoding, int storedSize, int decodeSize) {
        return "zstd".equals(encoding) ? decodeSize : storedSize;
    }

    /** Verifies a stored representation without changing or retaining it. */
    public static void validateStored(UniBuffer source, AssetContainerView.ChunkInfo chunk) throws IOException {
        validateStoredSize(source, chunk);
        if (isZstd(chunk)) {
            try (var ignored = decodeZstd(source, chunk, BufferType.NATIVE)) {
                return;
            }
        }
        validateDirectPayload(source, chunk);
    }

    /** Verifies an uncompressed or media-encoded payload whose stored bytes are its logical content. */
    public static void validateDirectPayload(UniBuffer source, AssetContainerView.ChunkInfo chunk) throws IOException {
        validateStoredSize(source, chunk);
        if (chunk.hash() != null && !BufferHash.matches(source, chunk.hash())) {
            throw AssetLoadException.content("Incorrect chunk data hash: " + chunk.type());
        }
    }

    public static void validateStoredSize(UniBuffer source, AssetContainerView.ChunkInfo chunk) throws IOException {
        if (source.size() != chunk.size()) {
            throw AssetLoadException.content("Incorrect stored chunk size: " + chunk.type());
        }
    }
}
