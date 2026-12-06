package com.elfmcys.ysm.natives.image;

import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.buffer.BufferStorage;
import com.elfmcys.ysm.buffer.SharedBuffer;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.natives.buffer.BufferArgument;
import com.elfmcys.ysm.mixin.client.NativeImageAccessor;
import com.elfmcys.ysm.util.ScopeGuard;
import com.mojang.blaze3d.platform.NativeImage;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import it.unimi.dsi.fastutil.objects.ReferenceLists;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.lang.ref.Reference;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

public final class Image implements AutoCloseable {
    private static final int SUCCESS = 1;
    private static final int MEDIA_REJECTED = 2;

    private final Format format;
    private final int width;
    private final int height;
    private SharedBuffer data;

    /** Establishes GC ownership before allocating the image carrier. */
    public static Image adopt(Format format, int width, int height, BufferStorage data) {
        var owner = SharedBuffer.adopt(data);
        return new Image(format, width, height, owner);
    }

    /** Retains the supplied GC view without copying its bytes. */
    public Image(Format format, int width, int height, SharedBuffer data) {
        this.format = format;
        this.width = width;
        this.height = height;
        this.data = java.util.Objects.requireNonNull(data);
    }

    public Format format() {
        return format;
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    public SharedBuffer data() {
        if (data == null)
            throw new IllegalStateException("Image is closed");
        return data;
    }

    public Image share() {
        return new Image(format, width, height, data());
    }

    @SuppressWarnings("DataFlowIssue")
    public NativeImage decode() throws IOException {
        pixelByteCount(Long.MAX_VALUE);
        var data = data();
        var args = BufferArgument.packInput(data);
        try (var dstScope = ScopeGuard.create(new NativeImage(NativeImage.Format.RGBA, width, height, false))) {
            var dst = dstScope.get();
            var dstAccessor = (NativeImageAccessor)(Object)dst;
            try {
                requireSuccess(Native.nDecode(args.obj(), args.flags(), format.id, width, height,
                    dstAccessor.ysm$pixels(), dstAccessor.ysm$size()), "decode");
            } finally {
                Reference.reachabilityFence(data);
                Reference.reachabilityFence(dst);
            }
            return dstScope.release();
        }
    }

    public NativeStorage decodeToBuffer() throws IOException {
        var size = (int)pixelByteCount(UniBuffer.MAX_SIZE);
        var data = data();
        var args = BufferArgument.packInput(data);
        try (var dstScope = NativeBuffer.allocateWithScope(size)) {
            var dst = dstScope.get();
            try {
                requireSuccess(
                    Native.nDecode(args.obj(), args.flags(), format.id, width, height, dst.ptr(), dst.size()),
                    "decode");
            } finally {
                Reference.reachabilityFence(data);
                Reference.reachabilityFence(dst);
            }
            return dstScope.release();
        }
    }

    private long pixelByteCount(long capacity) throws IOException {
        var pixels = (long)width * height;
        if (width <= 0 || height <= 0 || pixels > capacity / 4)
            throw new IOException("Image dimensions exceed the pixel buffer range: " + width + "x" + height);
        return pixels * 4;
    }

    public static Image probe(UniBuffer buffer) throws IOException {
        return probe(buffer, false, null);
    }

    /** Runs the caller's dimension check before narrowing the probed unsigned dimensions for an Image. */
    public static Image probe(UniBuffer buffer, DimensionCheck dimensions) throws IOException {
        return probe(buffer, false, dimensions);
    }

    public static Image probeStatic(UniBuffer buffer) throws IOException {
        return probe(buffer, true, null);
    }

    public static Image probeStatic(UniBuffer buffer, DimensionCheck dimensions) throws IOException {
        return probe(buffer, true, dimensions);
    }

    private static Image probe(UniBuffer buffer, boolean requireStatic, @Nullable DimensionCheck dimensions)
        throws IOException {
        var args = BufferArgument.packInput(buffer);
        var info = new int[4];
        try {
            requireSuccess(Native.nProbe(args.obj(), args.flags(), info), "read");
        } finally {
            Reference.reachabilityFence(buffer);
        }
        if (requireStatic && info[3] != 0)
            throw new MediaRejection("Image must be static");
        var width = Integer.toUnsignedLong(info[0]);
        var height = Integer.toUnsignedLong(info[1]);
        if (dimensions != null)
            dimensions.check(width, height);
        if (width == 0 || height == 0 || width > Integer.MAX_VALUE || height > Integer.MAX_VALUE)
            throw new IOException("Image dimensions exceed the Java range: " + width + "x" + height);
        return new Image(Format.VALUES.get(info[2]), (int)width, (int)height, buffer.share());
    }

    private static void requireSuccess(int status, String operation) throws IOException {
        if (status == SUCCESS)
            return;
        var message = "Failed to " + operation + " image";
        if (status == MEDIA_REJECTED)
            throw new MediaRejection(message);
        throw new IOException(message + " (native status " + status + ")");
    }

    @Override
    public void close() {
        data = null;
    }

    private static class Native {
        private static native int nProbe(Object input, long input_flags, int[] info);

        private static native int nDecode(Object input, long input_flags, int format, int width, int height, long dst,
            long dst_size);
    }

    @FunctionalInterface
    public interface DimensionCheck {
        void check(long width, long height) throws IOException;
    }

    /** A deterministic refusal to interpret the input as the requested image representation. */
    public static final class MediaRejection extends UnsupportedEncodingException {
        private MediaRejection(String message) {
            super(message);
        }
    }

    public enum Format {
        RGBA(0), PNG(1), JPEG(2), WEBP(3), AVIF(4), ZTX(5);

        private final int id;

        Format(int value) {
            id = value;
        }

        public int id() {
            return id;
        }

        public static final List<Format> VALUES = ReferenceLists.unmodifiable(ReferenceArrayList
            .wrap(Arrays.stream(Format.values()).sorted(Comparator.comparingInt(f -> f.id)).toArray(Format[]::new)));
    }
}
