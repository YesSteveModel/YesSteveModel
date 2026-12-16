package com.elfmcys.ysm.buffer;

import com.elfmcys.ysm.util.UnsafeUtil;
import sun.misc.Unsafe;

/** Only for checked, live ranges. A null array denotes an absolute native address. */
final class BufferMemory {
    static final BufferMemory INSTANCE = detect();

    private final Unsafe unsafe;
    private final long arrayBase;

    private BufferMemory(Unsafe unsafe, long arrayBase) {
        this.unsafe = unsafe;
        this.arrayBase = arrayBase;
    }

    private static BufferMemory detect() {
        try {
            // Launchers can invalidate Netty's cached array base while JVM memory access still works.
            var unsafe = UnsafeUtil.getUnsafe();
            int base = unsafe.arrayBaseOffset(byte[].class);
            if (base < 0 || unsafe.arrayIndexScale(byte[].class) != 1)
                return null;
            byte[] probe = {1, 0};
            unsafe.copyMemory(probe, base, probe, base + 1L, 1);
            return probe[1] == 1 ? new BufferMemory(unsafe, base) : null;
        } catch (LinkageError | RuntimeException unavailable) {
            return null;
        }
    }

    void copy(byte[] src, long from, byte[] dst, long to, int length) {
        if (src != null && dst != null) {
            System.arraycopy(src, (int)from, dst, (int)to, length);
            return;
        }
        if (src == null && dst == null) {
            // Unsafe has no portable overlap contract. Aliases can come from distinct views.
            long delta = to - from;
            if (delta > -length && delta < length) {
                if (delta > 0) {
                    for (int i = length - 1; i >= 0; i--)
                        unsafe.putByte(to + i, unsafe.getByte(from + i));
                } else if (delta < 0) {
                    for (int i = 0; i < length; i++)
                        unsafe.putByte(to + i, unsafe.getByte(from + i));
                }
                return;
            }
        }
        unsafe.copyMemory(src, offset(src, from), dst, offset(dst, to), length);
    }

    boolean equalBytes(byte[] left, long from, byte[] right, long to, int length) {
        long a = offset(left, from);
        long b = offset(right, to);
        int i = 0;
        if (((a | b) & 7) == 0) {
            for (; i <= length - Long.BYTES; i += Long.BYTES) {
                if (unsafe.getLong(left, a + i) != unsafe.getLong(right, b + i))
                    return false;
            }
        }
        for (; i < length; i++) {
            if (unsafe.getByte(left, a + i) != unsafe.getByte(right, b + i))
                return false;
        }
        return true;
    }

    private long offset(byte[] array, long index) {
        return array == null ? index : arrayBase + index;
    }
}
