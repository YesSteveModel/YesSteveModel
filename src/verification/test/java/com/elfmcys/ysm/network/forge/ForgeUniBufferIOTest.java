package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.buffer.UniBufferIO;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class ForgeUniBufferIOTest {
    @Test
    void transfersDirectRangesThroughSlicedHeapPackets() {
        var bytes = new byte[96];
        var packet = new FriendlyByteBuf(Unpooled.wrappedBuffer(bytes, 64, 8).clear());
        try {
            var source = ByteBuffer.allocateDirect(6);
            source.put(1, new byte[] {1, 2, 3}).position(1).limit(4);
            packet.writeByte(42);
            ForgeUniBufferIO.write(packet, NativeBuffer.borrow(source));
            var expected = new byte[96];
            System.arraycopy(new byte[] {42, 1, 2, 3}, 0, expected, 64, 4);
            assertArrayEquals(expected, bytes);
            assertEquals(4, packet.writerIndex());
            assertEquals(1, source.position());

            packet.readerIndex(1);
            var target = ByteBuffer.allocateDirect(5);
            UniBufferIO.copyFromNetty(packet, packet.readerIndex(), NativeBuffer.borrow(target), 1, 3);
            var actual = new byte[5];
            target.get(actual);
            assertArrayEquals(new byte[] {0, 1, 2, 3, 0}, actual);
            assertEquals(1, packet.readerIndex());
        } finally {
            packet.release();
        }
    }

    @Test
    void copiesFromCompositeNettyBufferIntoNativeOffset() {
        var source = Unpooled.compositeBuffer();
        source.addComponents(true, Unpooled.wrappedBuffer(new byte[] {1, 2}),
            Unpooled.wrappedBuffer(new byte[] {3, 4}));
        try {
            var target = NativeBuffer.borrow(ByteBuffer.allocateDirect(6));
            UniBufferIO.copyFromNetty(source, 1, target, 2, 3);

            var actual = new byte[6];
            target.nio().get(actual);
            assertArrayEquals(new byte[] {0, 0, 2, 3, 4, 0}, actual);
        } finally {
            source.release();
        }
    }
}
