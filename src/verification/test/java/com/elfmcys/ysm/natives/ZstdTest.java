package com.elfmcys.ysm.natives;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.buffer.SharedNativeBuffer;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.UniBuffer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ZstdTest {
    @Test
    void roundTripsNativeSlicesIncludingEmptyPayload() {
        var large = new byte[1024 * 1024];
        for (var index = 0; index < large.length; index++) {
            large[index] = (byte)(index * 31);
        }

        for (var payload : new byte[][] {new byte[0], new byte[] {1, 2, 3, 4, 5}, large}) {
            var hash = new byte[Blake3.HASH_SIZE];
            try (var storage = NativeBuffer.allocate(payload.length + 9)) {
                var source = storage.slice(3, payload.length);
                source.nio().put(payload);
                try (var compressed = Zstd.compressAndHash(source, hash, 16);
                    var decoded = Zstd.decompressAndValidate(compressed, payload.length, hash)) {
                    assertArrayEquals(Blake3.computeHash(source), hash);
                    assertEquals(BufferType.NATIVE, compressed.type());
                    assertEquals(BufferType.NATIVE, decoded.type());
                    assertArrayEquals(payload, bytes(decoded));
                }
            }
        }
    }

    @Test
    void smallHashHonorsBoundsAndArrayOffsets() {
        var bytes = new byte[Blake3.MAX_SMALL_INPUT + 7];
        new java.util.Random(42).nextBytes(bytes);
        for (var size : new int[] {0, 1, Blake3.MAX_SMALL_INPUT}) {
            var array = ArrayBuffer.borrow(bytes, 5, size);
            try (var nativeBytes = array.copyNative()) {
                assertArrayEquals(Blake3.computeHash(nativeBytes), Blake3.computeSmallHash(array));
            }
        }
        assertThrows(IllegalArgumentException.class, () -> Blake3.computeSmallHash(ArrayBuffer.borrow(bytes)));
    }

    @Test
    void classifiesInvalidCompressedDataAsContentFailure() {
        var payload = new byte[4096];
        Arrays.fill(payload, (byte)7);
        var hash = new byte[Blake3.HASH_SIZE];
        byte[] compressedBytes;
        try (var source = ArrayBuffer.borrow(payload).copyNative();
            var compressed = Zstd.compressAndHash(source, hash, 16)) {
            compressedBytes = bytes(compressed);
        }

        var corruptFrame = compressedBytes.clone();
        corruptFrame[0] ^= 0x7f;
        try (var source = ArrayBuffer.borrow(corruptFrame).copyNative()) {
            assertThrows(Zstd.InvalidDataException.class,
                () -> Zstd.decompressAndValidate(source, payload.length, hash));
        }

        try (var source = ArrayBuffer.borrow(compressedBytes).copyNative()) {
            assertThrows(Zstd.InvalidDataException.class,
                () -> Zstd.decompressAndValidate(source, payload.length + 1, hash));
        }

        try (var source = ArrayBuffer.borrow(compressedBytes).copyNative()) {
            assertThrows(Zstd.InvalidDataException.class,
                () -> Zstd.decompressAndValidate(source, payload.length - 1, hash));
        }

        var incorrectHash = hash.clone();
        incorrectHash[0] ^= 0x7f;
        try (var source = ArrayBuffer.borrow(compressedBytes).copyNative()) {
            assertThrows(Zstd.InvalidDataException.class,
                () -> Zstd.decompressAndValidate(source, payload.length, incorrectHash));
        }
    }

    @Test
    @Tag("gc-stress")
    void temporaryNativeOwnerSurvivesConcurrentGcDuringJniCall() throws Exception {
        var payload = new byte[4 * 1024 * 1024];
        for (var index = 0; index < payload.length; index++) {
            payload[index] = (byte)(index * 31);
        }
        var running = new AtomicBoolean(true);
        var gc = new Thread(() -> {
            while (running.get()) {
                System.gc();
                Thread.onSpinWait();
            }
        }, "zstd-owner-gc-pressure");
        gc.setDaemon(true);
        gc.start();
        try {
            for (var iteration = 0; iteration < 4; iteration++) {
                var hash = new byte[Blake3.HASH_SIZE];
                try (var compressed = compressTemporaryNative(payload, hash);
                    var decoded = Zstd.decompressAndValidate(compressed, payload.length, hash)) {
                    assertArrayEquals(payload, bytes(decoded));
                }
            }
        } finally {
            running.set(false);
            gc.join();
        }
    }

    private static NativeStorage compressTemporaryNative(byte[] payload, byte[] hash) {
        return Zstd.compressAndHash(SharedNativeBuffer.copyOf(ArrayBuffer.borrow(payload)), hash, 16);
    }

    private static byte[] bytes(UniBuffer buffer) {
        var result = new byte[buffer.size()];
        buffer.nio().get(result);
        return result;
    }
}
