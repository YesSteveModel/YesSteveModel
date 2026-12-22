package com.elfmcys.ysm.format.schema.model;

import com.elfmcys.ysm.diagnostics.TraceText;

/** One Manifest reference, independent of the source file, selected skin and current device. */
public record TextureDimensions(String target, String key, String role, int blobId, int width, int height) {

    public static final int MAX_EDGE = 16384;
    public static final int WARNING_EDGE = 4096;
    private static final int MAX_PIXELS = 16777216;

    public int longestEdge() {
        return Math.max(width, height);
    }

    public String location() {
        return location(target, key, role, blobId);
    }

    static String location(String target, String key, String role, int id) {
        return TraceText.field(target, 256) + "/" + TraceText.field(key, 1024) + "/" + role + " blob-"
            + Integer.toUnsignedLong(id);
    }

    /** Accepts the original unsigned probe values before narrowing or allocating pixels. */
    public static void require(long width, long height) {
        if (width < 1 || height < 1 || width > MAX_EDGE || height > MAX_EDGE)
            throw new Invalid(width, height, "expected each edge in 1.." + MAX_EDGE);
        if (width * height > MAX_PIXELS)
            throw new Invalid(width, height, "exceeds " + MAX_PIXELS + " pixels");
    }

    /** Only model-relative labels and measured values are safe to forward to scan feedback. */
    public static final class Invalid extends IllegalArgumentException {
        private Invalid(long width, long height, String reason) {
            super("Invalid texture " + width + "x" + height + ", " + reason);
        }

        Invalid(String location, Invalid error) {
            super(location + " " + error.getMessage(), error);
        }
    }
}
