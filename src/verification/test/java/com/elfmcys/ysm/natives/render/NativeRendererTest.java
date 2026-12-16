package com.elfmcys.ysm.natives.render;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class NativeRendererTest {
    @Test
    void convertsJavaArgbToNativeLowRedRgba() {
        assertEquals(0xAADDCCBB, NativeRenderer.packColor(0xAABBCCDD));
        assertEquals(0xFF0000FF, NativeRenderer.packColor(0xFFFF0000));
        assertEquals(0xFFFF0000, NativeRenderer.packColor(0xFF0000FF));
    }

    @Test
    void fallbackReplaysTheReservedNativeRangeInHostByteOrder() {
        com.elfmcys.ysm.testutil.NativeLibraryExtension.loadNativeLibrary();
        var range = FallbackVertexWriter.getVertexData(2);
        assertSame(range, FallbackVertexWriter.getVertexData(1));
        var data = org.lwjgl.system.MemoryUtil.memByteBuffer(range.address(), range.byteCapacity());
        data.putInt(0xFF00FF00).putInt(0x007F0081);
        data.putFloat(1.5f).putFloat(-2.0f).putFloat(3.0f).putFloat(0.25f).putFloat(0.75f).putInt(456);
        var calls = new java.util.ArrayList<Object[]>();
        var consumer = (com.mojang.blaze3d.vertex.VertexConsumer)java.lang.reflect.Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[] {com.mojang.blaze3d.vertex.VertexConsumer.class},
            (proxy, method, arguments) -> {
                calls.add(arguments);
                return null;
            });
        FallbackVertexWriter.write(consumer, 1, 123);
        assertEquals(1, calls.size());
        org.junit.jupiter.api.Assertions.assertArrayEquals(
            new Object[] {1.5f, -2f, 3f, 0f, 1f, 0f, 1f, 0.25f, 0.75f, 123, 456, -1f, 0f, 1f}, calls.get(0));
    }

    @Test
    void fallbackConsumerFailurePropagatesWithoutAStageRelay() {
        com.elfmcys.ysm.testutil.NativeLibraryExtension.loadNativeLibrary();
        FallbackVertexWriter.getVertexData(1);
        for (var failure : new Throwable[] {new OutOfMemoryError("host consumer"),
            new IllegalStateException("host consumer")}) {
            var consumer = (com.mojang.blaze3d.vertex.VertexConsumer)java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {com.mojang.blaze3d.vertex.VertexConsumer.class},
                (proxy, method, arguments) -> {
                    throw failure;
                });
            assertSame(failure, assertThrows(failure.getClass(), () -> FallbackVertexWriter.write(consumer, 1, 0)));
        }
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var next = (com.mojang.blaze3d.vertex.VertexConsumer)java.lang.reflect.Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[] {com.mojang.blaze3d.vertex.VertexConsumer.class},
            (proxy, method, arguments) -> {
                calls.incrementAndGet();
                return null;
            });
        FallbackVertexWriter.write(next, 1, 0);
        assertEquals(1, calls.get());
    }
}
