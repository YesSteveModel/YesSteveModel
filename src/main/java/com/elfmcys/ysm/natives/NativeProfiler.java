package com.elfmcys.ysm.natives;

import java.io.Closeable;

public final class NativeProfiler {
    private NativeProfiler() {}

    public static boolean available() {
        return NativeRuntime.isTracyEnabled();
    }

    public static long connectionId() {
        return nConnectionId();
    }

    private static native long nConnectionId();

    public static int openGpu(long connection, long anchor) {
        return nOpenGpu(connection, anchor);
    }

    private static native int nOpenGpu(long connection, long anchor);

    private static native int nGpuEvent(long connection, int context, int operation, int query, long value);

    public static boolean gpuEnd(long connection, int context, int query) {
        return nGpuEvent(connection, context, 1, query, 0) != 0;
    }

    public static boolean gpuTime(long connection, int context, int query, long timestamp) {
        return nGpuEvent(connection, context, 2, query, timestamp) != 0;
    }

    public static void endCpu(long token) {
        if (token != 0)
            nEndZone(token);
    }

    /** One per fixed label. Native locations remain valid for as long as Tracy can request them. */
    public static final class Location {
        private final long handle;

        public Location(String label) {
            handle = nCreateSourceLocation(label, label, "RenderTrace.java", 0);
        }

        public long beginCpu() {
            return nBeginZone(handle);
        }

        public boolean beginGpu(long connection, int context, int query) {
            return nGpuEvent(connection, context, 0, query, handle) != 0;
        }
    }

    public static Scope beginAnimatableUpdate() {
        return NativeRuntime.isTracyEnabled() ? beginZone(JavaZone.ANIMATABLE_UPDATE) : Scope.NOOP;
    }

    public static Scope beginRenderer() {
        return NativeRuntime.isTracyEnabled() ? beginZone(JavaZone.RENDERER) : Scope.NOOP;
    }

    public static Scope beginFallbackVertexWrite() {
        return NativeRuntime.isTracyEnabled() ? beginZone(JavaZone.FALLBACK_VERTEX_WRITER) : Scope.NOOP;
    }

    public static boolean beginFrame() {
        return NativeRuntime.isTracyEnabled() && nBeginFrame() != 0;
    }

    public static void endFrame(boolean active) {
        if (active) {
            nEndFrame();
        }
    }

    private static Scope beginZone(JavaZone zone) {
        var token = nBeginZone(zone.sourceLocation);
        return token == 0 ? Scope.NOOP : new Scope(token);
    }

    private enum JavaZone {
        ANIMATABLE_UPDATE("YSM/Java/AnimatableEntity.update", "AnimatableEntity.update", "AnimatableEntity.java"),
        RENDERER("YSM/Java/NativeRenderer.render", "NativeRenderer.render", "NativeRenderer.java"),
        FALLBACK_VERTEX_WRITER("YSM/Java/FallbackVertexWriter.write", "FallbackVertexWriter.write",
            "FallbackVertexWriter.java");

        private final long sourceLocation;

        JavaZone(String name, String function, String file) {
            sourceLocation = nCreateSourceLocation(name, function, file, 0);
            if (sourceLocation == 0) {
                throw new IllegalStateException("Failed to create native profile source location: " + name);
            }
        }
    }

    public static final class Scope implements Closeable {
        private static final Scope NOOP = new Scope(0);

        private final long token;

        private Scope(long token) {
            this.token = token;
        }

        @Override
        public void close() {
            if (token != 0) {
                nEndZone(token);
            }
        }
    }

    private static native long nCreateSourceLocation(String name, String function, String file, int line);

    private static native long nBeginZone(long sourceLocation);

    private static native void nEndZone(long token);

    private static native long nBeginFrame();

    private static native void nEndFrame();
}
