package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.buffer.UniBufferIO;
import net.minecraft.network.FriendlyByteBuf;

public final class ForgeUniBufferIO {
    private ForgeUniBufferIO() {}

    public static void write(FriendlyByteBuf target, UniBuffer source) {
        UniBufferIO.writeToNetty(target, source);
    }

    public static NativeStorage readNative(FriendlyByteBuf source, int length) {
        if (length < 0 || length > source.readableBytes()) {
            throw new IndexOutOfBoundsException();
        }
        var target = NativeBuffer.allocate(length);
        try {
            UniBufferIO.copyFromNetty(source, source.readerIndex(), target, 0, length);
            source.skipBytes(length);
            return target;
        } catch (Throwable error) {
            target.close();
            throw error;
        }
    }
}
