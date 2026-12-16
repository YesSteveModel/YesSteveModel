package com.elfmcys.ysm.buffer;

import io.netty.buffer.ByteBuf;

import java.lang.ref.Reference;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** Callers must keep both ranges live and ensure every destination is writable for the entire transfer. */
public final class UniBufferIO {
    private static final BufferMemory MEMORY = BufferMemory.INSTANCE;

    private UniBufferIO() {}

    public static void copy(UniBuffer source, int sourceOffset, UniBuffer target, int targetOffset, int length) {
        try {
            checkRange(source.size(), sourceOffset, length);
            checkRange(target.size(), targetOffset, length);
            if (length == 0)
                return;
            if (source instanceof ArrayBuffer src && target instanceof ArrayBuffer dst) {
                System.arraycopy(src.array(), src.arrayOffset() + sourceOffset, dst.array(),
                    dst.arrayOffset() + targetOffset, length);
            } else if (MEMORY != null) {
                MEMORY.copy(array(source), start(source) + sourceOffset, array(target), start(target) + targetOffset,
                    length);
            } else if (source instanceof ArrayBuffer src) {
                target.nio().put(targetOffset, src.array(), src.arrayOffset() + sourceOffset, length);
            } else if (target instanceof ArrayBuffer dst) {
                source.nio().get(sourceOffset, dst.array(), dst.arrayOffset() + targetOffset, length);
            } else {
                target.nio().put(targetOffset, source.nio(), sourceOffset, length);
            }
        } finally {
            Reference.reachabilityFence(source);
            Reference.reachabilityFence(target);
        }
    }

    public static void writeToNetty(ByteBuf target, UniBuffer source) {
        try {
            int length = source.size();
            if (length == 0)
                return;
            target.ensureWritable(length);
            // Growth can relocate the allocation, so resolve the backing storage only afterwards.
            if (MEMORY != null && (target.hasMemoryAddress() || target.hasArray())) {
                int index = target.writerIndex();
                MEMORY.copy(array(source), start(source), array(target), start(target) + index, length);
                target.writerIndex(index + length);
            } else {
                target.writeBytes(source.nio());
            }
        } finally {
            Reference.reachabilityFence(source);
            Reference.reachabilityFence(target);
        }
    }

    public static void copyFromNetty(ByteBuf source, int sourceIndex, NativeBuffer target, int targetOffset,
        int length) {
        try {
            checkRange(source.writerIndex(), sourceIndex, length);
            checkRange(target.size(), targetOffset, length);
            if (length == 0)
                return;
            if (MEMORY != null && (source.hasMemoryAddress() || source.hasArray())) {
                MEMORY.copy(array(source), start(source) + sourceIndex, null, target.ptr() + targetOffset, length);
            } else {
                source.getBytes(sourceIndex, target.nio().slice(targetOffset, length));
            }
        } finally {
            Reference.reachabilityFence(source);
            Reference.reachabilityFence(target);
        }
    }

    public static boolean equals(UniBuffer source, int sourceOffset, byte[] target, int targetOffset, int length) {
        try {
            checkRange(source.size(), sourceOffset, length);
            checkRange(target.length, targetOffset, length);
            if (source instanceof ArrayBuffer src) {
                int from = src.arrayOffset() + sourceOffset;
                return Arrays.equals(src.array(), from, from + length, target, targetOffset, targetOffset + length);
            }
            if (MEMORY != null)
                return MEMORY.equalBytes(null, start(source) + sourceOffset, target, targetOffset, length);
            return source.nio().slice(sourceOffset, length).equals(ByteBuffer.wrap(target, targetOffset, length));
        } finally {
            Reference.reachabilityFence(source);
            Reference.reachabilityFence(target);
        }
    }

    public static boolean equals(UniBuffer left, int leftOffset, UniBuffer right, int rightOffset, int length) {
        try {
            checkRange(left.size(), leftOffset, length);
            checkRange(right.size(), rightOffset, length);
            if (right instanceof ArrayBuffer dst)
                return equals(left, leftOffset, dst.array(), dst.arrayOffset() + rightOffset, length);
            if (MEMORY != null)
                return MEMORY.equalBytes(array(left), start(left) + leftOffset, null, start(right) + rightOffset,
                    length);
            return left.nio().slice(leftOffset, length).equals(right.nio().slice(rightOffset, length));
        } finally {
            Reference.reachabilityFence(left);
            Reference.reachabilityFence(right);
        }
    }

    private static byte[] array(UniBuffer buffer) {
        return buffer instanceof ArrayBuffer heap ? heap.array() : null;
    }

    private static long start(UniBuffer buffer) {
        return buffer instanceof ArrayBuffer heap ? heap.arrayOffset() : ((NativeBuffer)buffer).ptr();
    }

    private static byte[] array(ByteBuf buffer) {
        return buffer.hasArray() ? buffer.array() : null;
    }

    private static long start(ByteBuf buffer) {
        return buffer.hasArray() ? buffer.arrayOffset() : buffer.memoryAddress();
    }

    private static void checkRange(int size, int offset, int length) {
        if (offset < 0 || length < 0 || offset > size - length)
            throw new IndexOutOfBoundsException();
    }
}
