package com.elfmcys.ysm.natives;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.NativeBuffer;

import java.lang.ref.Reference;
import java.nio.ByteBuffer;

public final class Blake3 {
    public static final int HASH_SIZE = 32;
    public static final int MAX_SMALL_INPUT = 4096;

    private static final int OP_COMPARE = 1;
    private static final int OP_COMPUTE = 2;

    private Blake3() {}

    public static boolean validateHash(NativeBuffer source, byte[] hash) {
        return hash(source, hash, OP_COMPARE);
    }

    public static byte[] computeHash(NativeBuffer source) {
        var hash = new byte[HASH_SIZE];
        computeHash(source, hash);
        return hash;
    }

    public static void computeHash(NativeBuffer source, byte[] hash) {
        hash(source, hash, OP_COMPUTE);
    }

    /** Small identifiers and metadata use a bounded JNI region copy. */
    public static byte[] computeSmallHash(ArrayBuffer source) {
        if (source.size() > MAX_SMALL_INPUT)
            throw new IllegalArgumentException("Hash input exceeds " + MAX_SMALL_INPUT + " bytes");
        var hash = new byte[HASH_SIZE];
        if (nSmallHash(source.array(), source.arrayOffset(), source.size(), hash) != 1)
            throw new IllegalArgumentException("Invalid small hash input");
        return hash;
    }

    private static boolean hash(NativeBuffer source, byte[] hash, int operation) {
        if (hash.length != HASH_SIZE)
            throw new IllegalArgumentException("Invalid hash length");
        try {
            var result = nBlake3(source.nio().slice(), hash, operation);
            if (result < 0)
                throw new IllegalArgumentException("Invalid hash input");
            return result != 0;
        } finally {
            Reference.reachabilityFence(source);
        }
    }

    @FunctionalInterface
    public interface Input {
        void write(java.io.DataOutputStream out) throws java.io.IOException;
    }

    /** The sink borrows the hasher only for the callback, including its final flush. */
    public static byte[] digest(Input input) throws java.io.IOException {
        java.util.function.Function<NativeObject.State, NativeObject> factory = NativeObject::new;
        long handle = nCreateHasher();
        if (handle == 0)
            throw new IllegalStateException("Failed to create BLAKE3 hasher");
        try (var owner = NativeObject.adopt(handle, factory)) {
            var sink = new java.io.OutputStream() {
                @Override
                public void write(int value) {
                    write(new byte[] {(byte)value}, 0, 1);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) {
                    java.util.Objects.checkFromIndexSize(offset, length, bytes.length);
                    while (length > 0) {
                        int count = Math.min(length, MAX_SMALL_INPUT);
                        if (!nUpdate(owner.get(), bytes, offset, count))
                            throw new IllegalStateException("Failed to update BLAKE3 hasher");
                        offset += count;
                        length -= count;
                    }
                }
            };
            try (var out = new java.io.DataOutputStream(new java.io.BufferedOutputStream(sink, MAX_SMALL_INPUT))) {
                input.write(out);
            }
            var hash = new byte[HASH_SIZE];
            if (!nDigest(owner.get(), hash))
                throw new IllegalStateException("Failed to finalize BLAKE3 hasher");
            return hash;
        }
    }

    private static native long nCreateHasher();

    private static native boolean nUpdate(long handle, byte[] input, int offset, int size);

    private static native boolean nDigest(long handle, byte[] hash);

    private static native int nBlake3(ByteBuffer source, byte[] hash, int op);

    private static native int nSmallHash(byte[] source, int offset, int size, byte[] hash);
}
