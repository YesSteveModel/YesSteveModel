package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.natives.render.NativeEffectExtractor.Bounds;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4fc;

/** Half-open pixel range in one target. Only the absence of submissions leaves the rectangle empty. */
final class EffectBounds {
    private final int width, height;
    private int x0, y0, x1, y1;

    EffectBounds(int width, int height) {
        this.width = width;
        this.height = height;
    }

    void clear() {
        x0 = y0 = x1 = y1 = 0;
    }

    boolean full() {
        return x0 == 0 && y0 == 0 && x1 == width && y1 == height;
    }

    void include(EffectBounds other) {
        if (other.x1 != 0)
            include(other.x0, other.y0, other.x1, other.y1);
    }

    private void include(int left, int bottom, int right, int top) {
        x0 = x1 == 0 ? left : Math.min(x0, left);
        y0 = y1 == 0 ? bottom : Math.min(y0, bottom);
        x1 = Math.max(x1, right);
        y1 = Math.max(y1, top);
    }

    void include(float cx, float cy, float dx, float dy) {
        include(Math.max(0, (int)Math.floor(cx - dx)), Math.max(0, (int)Math.floor(cy - dy)),
            Math.min(width, (int)Math.ceil(cx + dx)), Math.min(height, (int)Math.ceil(cy + dy)));
    }

    void firstLevel(EffectBounds source) {
        // The first shader fetches integer 2x2 blocks, including a repeated final texel on odd axes.
        x0 = source.x0 / 2;
        y0 = source.y0 / 2;
        x1 = (source.x1 + 1) >>> 1;
        y1 = (source.y1 + 1) >>> 1;
    }

    void filtered(EffectBounds source, int pad) {
        // Later taps use normalized coordinates. Rounding the dimensions up changes their ratio on odd axes.
        x0 = lower(source.x0, pad, source.width, width);
        y0 = lower(source.y0, pad, source.height, height);
        x1 = upper(source.x1, pad, source.width, width);
        y1 = upper(source.y1, pad, source.height, height);
    }

    private static int lower(int begin, int pad, int from, int to) {
        return (int)((long)Math.max(0, begin - pad) * to / from);
    }

    private static int upper(int end, int pad, int from, int to) {
        return (int)((Math.min(from, (long)end + pad) * to + from - 1) / from);
    }

    void include(Matrix4fc projection, Matrix4fc root, @Nullable Bounds box) {
        if (full())
            return;
        if (box == null || !project(projection, root, box)) {
            x0 = y0 = 0;
            x1 = width;
            y1 = height;
        }
    }

    private boolean project(Matrix4fc p, Matrix4fc r, Bounds b) {
        double x = Math.max(Math.abs(b.minX()), Math.abs(b.maxX()));
        double y = Math.max(Math.abs(b.minY()), Math.abs(b.maxY()));
        double z = Math.max(Math.abs(b.minZ()), Math.abs(b.maxZ()));

        // Bound both float dot products by sums of absolute terms. Using the result's ulp would miss cancellation
        // (e.g. a large root translation against the bone position). Reject extreme operands where overflow or
        // flushed subnormals amplified by the next multiply could dominate the bound.
        if (!(Math.max(x, Math.max(y, z)) <= 1e10 && ordinary(r) && ordinary(p)))
            return false;
        double rx = magnitude(r, 0, x, y, z);
        double ry = magnitude(r, 1, x, y, z);
        double rz = magnitude(r, 2, x, y, z);
        double peak = 1;
        for (int row = 0; row < 4; row++)
            peak = Math.max(peak, magnitude(p, row, rx, ry, rz));
        double error = peak * 0x1p-18;

        // Positive w makes the extrema of each projected coordinate occur at box corners. Expand for rounding
        // in the numerator AND the denominator, then add a rasterization margin in window coordinates.
        double left = Double.POSITIVE_INFINITY, bottom = Double.POSITIVE_INFINITY;
        double right = Double.NEGATIVE_INFINITY, top = Double.NEGATIVE_INFINITY;
        for (int corner = 0; corner < 8; corner++) {
            x = (corner & 1) == 0 ? b.minX() : b.maxX();
            y = (corner & 2) == 0 ? b.minY() : b.maxY();
            z = (corner & 4) == 0 ? b.minZ() : b.maxZ();
            rx = dot(r, 0, x, y, z);
            ry = dot(r, 1, x, y, z);
            rz = dot(r, 2, x, y, z);
            double w = dot(p, 3, rx, ry, rz);
            if (w <= error || dot(p, 2, rx, ry, rz) + w <= 2 * error)
                return false;
            double u = dot(p, 0, rx, ry, rz) / w;
            double v = dot(p, 1, rx, ry, rz) / w;
            double pad = error * (1 + Math.max(Math.abs(u), Math.abs(v))) / (w - error);
            left = Math.min(left, u - pad);
            bottom = Math.min(bottom, v - pad);
            right = Math.max(right, u + pad);
            top = Math.max(top, v + pad);
        }
        int minX = Math.max(0, (int)Math.floor((left + 1) * width * 0.5 - 1));
        int minY = Math.max(0, (int)Math.floor((bottom + 1) * height * 0.5 - 1));
        int maxX = Math.min(width, (int)Math.ceil((right + 1) * width * 0.5 + 1));
        int maxY = Math.min(height, (int)Math.ceil((top + 1) * height * 0.5 + 1));
        if (maxX <= minX || maxY <= minY)
            return false;
        include(minX, minY, maxX, maxY);
        return true;
    }

    private static boolean ordinary(Matrix4fc m) {
        for (int column = 0; column < 4; column++)
            for (int row = 0; row < 4; row++)
                if (!(Math.abs(m.get(column, row)) <= 1e10))
                    return false;
        return true;
    }

    private static double magnitude(Matrix4fc m, int row, double x, double y, double z) {
        return Math.abs(m.get(0, row)) * x + Math.abs(m.get(1, row)) * y + Math.abs(m.get(2, row)) * z
            + Math.abs(m.get(3, row));
    }

    private static double dot(Matrix4fc m, int row, double x, double y, double z) {
        return m.get(0, row) * x + m.get(1, row) * y + m.get(2, row) * z + m.get(3, row);
    }

    int x0() {
        return x0;
    }

    int y0() {
        return y0;
    }

    int x1() {
        return x1;
    }

    int y1() {
        return y1;
    }
}
