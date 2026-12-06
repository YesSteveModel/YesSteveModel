package com.elfmcys.ysm.natives.image;

import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.buffer.SharedNativeBuffer;
import com.elfmcys.ysm.mixin.client.NativeImageAccessor;
import com.elfmcys.ysm.natives.buffer.NativeHeapBuffer;
import com.mojang.blaze3d.platform.NativeImage;

import java.io.IOException;
import java.lang.ref.Reference;
import java.nio.ByteBuffer;

public class ImageEncoder {
    public static Image encodeLossy(NativeBuffer pixels, int width, int height, int maxWidth, int maxHeight)
        throws IOException {
        return encode(pixels.ptr(), pixels.size(), pixels, width, height, false, maxWidth, maxHeight);
    }

    public static Image encodeLossless(NativeBuffer pixels, int width, int height) throws IOException {
        return encode(pixels.ptr(), pixels.size(), pixels, width, height, true, 0, 0);
    }

    public static Image encodeLossy(NativeImage image, int maxWidth, int maxHeight) throws IOException {
        if (image.format() != NativeImage.Format.RGBA) {
            throw new UnsupportedOperationException("Image format not supported");
        }
        var accessor = (NativeImageAccessor)(Object)image;
        return encode(accessor.ysm$pixels(), accessor.ysm$size(), image, image.getWidth(), image.getHeight(), false,
            maxWidth, maxHeight);
    }

    public static Image encodeLossless(NativeImage image) throws IOException {
        if (image.format() != NativeImage.Format.RGBA) {
            throw new UnsupportedOperationException("Image format not supported");
        }
        var accessor = (NativeImageAccessor)(Object)image;
        return encode(accessor.ysm$pixels(), accessor.ysm$size(), image, image.getWidth(), image.getHeight(), true, 0,
            0);
    }

    private static Image encode(long pixels, long available, Object pixelsOwner, int width, int height,
        boolean lossless, int maxWidth, int maxHeight) throws IOException {
        if (available < requiredPixelBytes(width, height)) {
            throw new IllegalArgumentException("Illegal pixels buffer size");
        }
        var info = new int[3];
        final ByteBuffer encoded;
        try {
            encoded = nEncode(pixels, width, height, available, lossless, maxWidth, maxHeight, info);
        } finally {
            Reference.reachabilityFence(pixelsOwner);
        }
        if (encoded == null) {
            throw new IOException(lossless ? "Failed to encode lossless image" : "Failed to encode lossy image");
        }
        var data = SharedNativeBuffer.adopt(NativeHeapBuffer.adopt(encoded));
        return new Image(Image.Format.VALUES.get(info[2]), info[0], info[1], data);
    }

    private static long requiredPixelBytes(int width, int height) {
        if (width < 0 || height < 0) {
            throw new IllegalArgumentException("Invalid image dimensions");
        }
        return Math.multiplyExact(Math.multiplyExact((long)width, height), 4L);
    }

    private static native ByteBuffer nEncode(long pixels, int width, int height, long available, boolean lossless,
        int maxWidth, int maxHeight, int[] info);
}
