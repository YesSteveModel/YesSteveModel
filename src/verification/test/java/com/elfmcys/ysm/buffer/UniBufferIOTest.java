package com.elfmcys.ysm.buffer;

import java.nio.ByteBuffer;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UniBufferIOTest {
    @Test
    void copiesBetweenSlicedArraysAndDirectBuffersWithoutTouchingAdjacentBytes() {
        var bytes = new byte[128];
        Arrays.fill(bytes, (byte)0x55);
        var array = ArrayBuffer.borrow(bytes, 64, 16);
        var backing = ByteBuffer.allocateDirect(24).position(3).limit(19);
        var direct = NativeBuffer.borrow(backing);
        array.nio().put(2, new byte[] {1, 2, 3, 4});
        var expected = bytes.clone();

        UniBufferIO.copy(array, 2, direct, 5, 4);
        assertEquals(0, backing.get(7));
        assertEquals(0, backing.get(12));
        assertTrue(UniBufferIO.equals(direct, 5, new byte[] {1, 2, 3, 4}, 0, 4));
        UniBufferIO.copy(direct, 5, array, 9, 4);
        System.arraycopy(expected, 66, expected, 73, 4);
        assertArrayEquals(expected, bytes);
        assertTrue(UniBufferIO.equals(array, 9, direct, 5, 4));
        assertFalse(UniBufferIO.equals(array, 9, direct, 4, 4));
        assertEquals(3, backing.position());
        assertEquals(19, backing.limit());
    }

    @Test
    void respectsDirectViewBoundsAndOverlappingCopies() {
        var backing = ByteBuffer.allocateDirect(8);
        backing.put(0, new byte[] {1, 2, 3, 4});
        var source = NativeBuffer.borrow(backing.asReadOnlyBuffer());
        var target = NativeBuffer.borrow(backing);
        UniBufferIO.copy(source, 0, target, 2, 4);
        assertTrue(UniBufferIO.equals(target, 0, new byte[] {1, 2, 1, 2, 3, 4, 0, 0}, 0, 8));
        UniBufferIO.copy(source, 8, target, 8, 0);
        assertThrows(IndexOutOfBoundsException.class, () -> UniBufferIO.copy(source, 0, target, 7, 2));
        UniBufferIO.copy(source, 2, target, 0, 4);
        assertTrue(UniBufferIO.equals(target, 0, new byte[] {1, 2, 3, 4, 3, 4, 0, 0}, 0, 8));
    }

    @Test
    void comparesAlignedWordsAndTailsAcrossStorageTypes() {
        byte[] bytes = new byte[40];
        for (int i = 0; i < bytes.length; i++)
            bytes[i] = (byte)(i * 7);
        var array = ArrayBuffer.borrow(bytes, 8, 31);
        var a = NativeBuffer.borrow(ByteBuffer.allocateDirect(31));
        var b = NativeBuffer.borrow(ByteBuffer.allocateDirect(32));
        UniBufferIO.copy(array, 0, a, 0, 31);
        UniBufferIO.copy(a, 0, b, 0, 31);
        assertTrue(UniBufferIO.equals(a, 0, b, 0, 31));
        assertTrue(UniBufferIO.equals(a, 0, array, 0, 31));
        assertTrue(UniBufferIO.equals(array, 0, bytes, 8, 31));
        for (int i = 0; i < 31; i++) {
            b.nio().put(i, (byte)~bytes[i + 8]);
            assertFalse(UniBufferIO.equals(a, 0, b, 0, 31));
            assertFalse(UniBufferIO.equals(array, 0, b, 0, 31));
            assertTrue(UniBufferIO.equals(a, 0, b, 0, i));
            b.nio().put(i, bytes[i + 8]);
        }
    }
}
