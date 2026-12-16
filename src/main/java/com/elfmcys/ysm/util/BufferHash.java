package com.elfmcys.ysm.util;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.natives.Blake3;

/** Adapts metadata and externally supplied bytes at boundaries that admit either backing. */
public final class BufferHash {
    private BufferHash() {}

    public static byte[] blake3(UniBuffer input) {
        if (input instanceof NativeBuffer direct)
            return Blake3.computeHash(direct);
        if (input instanceof ArrayBuffer array && input.size() <= Blake3.MAX_SMALL_INPUT)
            return Blake3.computeSmallHash(array);
        try (var copy = input.copyNative()) {
            return Blake3.computeHash(copy);
        }
    }

    public static boolean matches(UniBuffer input, byte[] expected) {
        if (input instanceof NativeBuffer direct)
            return Blake3.validateHash(direct, expected);
        return java.util.Arrays.equals(blake3(input), expected);
    }
}
