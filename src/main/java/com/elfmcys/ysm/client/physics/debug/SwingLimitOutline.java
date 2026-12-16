package com.elfmcys.ysm.client.physics.debug;

import org.joml.Vector3f;

final class SwingLimitOutline {
    private static final double STEP = Math.PI / 24;

    private SwingLimitOutline() {}

    static void trace(float minY, float maxY, float minZ, float maxZ, Segment output) {
        side(minY, minZ, maxZ, true, output);
        if (maxY != minY) {
            if (maxZ != minZ)
                side(maxY, minZ, maxZ, true, output);
            side(minZ, minY, maxY, false, output);
            if (maxZ != minZ)
                side(maxZ, minY, maxY, false, output);
        }
    }

    private static void side(float fixed, float min, float max, boolean fixedY, Segment output) {
        int steps = Math.max(1, (int)Math.ceil((max - min) / STEP));
        var previous = fixedY ? direction(fixed, min) : direction(min, fixed);
        for (int i = 1; i <= steps; i++) {
            float angle = i == steps ? max : min + (max - min) * i / steps;
            var next = fixedY ? direction(fixed, angle) : direction(angle, fixed);
            output.draw(previous, next);
            previous = next;
        }
    }

    static Vector3f direction(float y, float z) {
        if (Math.abs(y) >= (float)Math.PI || Math.abs(z) >= (float)Math.PI)
            return new Vector3f(-1, 0, 0);
        // Invert 2 atan2(swing.{y,z}, swing.w) using bounded half-angle products near the reverse pole.
        double cy = Math.cos(y * 0.5), cz = Math.cos(z * 0.5);
        double sy = Math.sin(y * 0.5) * cz;
        double sz = Math.sin(z * 0.5) * cy;
        double sw = cy * cz;
        double squared = sy * sy + sz * sz + sw * sw;
        return new Vector3f((float)((sw * sw - sy * sy - sz * sz) / squared), (float)(2 * sw * sz / squared),
            (float)(-2 * sw * sy / squared));
    }

    @FunctionalInterface
    interface Segment {
        void draw(Vector3f from, Vector3f to);
    }
}
