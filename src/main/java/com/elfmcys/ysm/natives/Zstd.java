package com.elfmcys.ysm.natives;

import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.buffer.annotation.Owned;
import com.elfmcys.ysm.natives.buffer.NativeHeapBuffer;
import org.jetbrains.annotations.Nullable;

import java.lang.ref.Reference;
import java.nio.ByteBuffer;

public final class Zstd {
    private static final int OP_COMPRESS = 1;
    private static final int OP_DECOMPRESS = 2;

    private Zstd() {}

    @Owned
    public static NativeStorage compressAndHash(NativeBuffer source, byte @Nullable [] hash, int level) {
        final ByteBuffer result;
        try {
            result = nZstd(source.nio().slice(), hash, level, OP_COMPRESS);
        } finally {
            Reference.reachabilityFence(source);
        }
        if (result == null) {
            throw new IllegalStateException("Native zstd compression returned no result");
        }
        return NativeHeapBuffer.adopt(result);
    }

    @Owned
    public static NativeStorage decompressAndValidate(NativeBuffer source, int outputSize, byte @Nullable [] hash) {
        final ByteBuffer result;
        try {
            result = nZstd(source.nio().slice(), hash, outputSize, OP_DECOMPRESS);
        } finally {
            Reference.reachabilityFence(source);
        }
        if (result == null) {
            throw new InvalidDataException();
        }
        return NativeHeapBuffer.adopt(result);
    }

    private static native ByteBuffer nZstd(ByteBuffer source, byte @Nullable [] hash, int outputParam, int op);

    /** The native decoder rejected the stored bytes, decoded length, or content hash. */
    public static final class InvalidDataException extends RuntimeException {
        private InvalidDataException() {
            super("Native zstd decompression rejected its input");
        }
    }
}
