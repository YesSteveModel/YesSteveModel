package com.elfmcys.ysm.natives.render;

import com.elfmcys.ysm.accessor.ReservedVertexRange;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.natives.NativeProfiler;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

/**
 * Replays completed native output to an unknown host consumer layout.
 *
 * <p>
 * Execution: shares one process-wide carrier. NativeRenderer's caller excludes overlapping allocation, native fill, and
 * replay, with no nested rendering from a consumer callback.
 *
 * <p>
 * Seam: implements the fallback branch of the [host output
 * handoff](docs/architecture/rendering/overview.md#rendertypecontext-与-vertexkind).
 */
class FallbackVertexWriter {
    private static final int STRIDE = 8;

    private static final int INDEX_COLOR = 0;
    private static final int INDEX_NORMAL = 1;
    private static final int INDEX_X = 2;
    private static final int INDEX_Y = 3;
    private static final int INDEX_Z = 4;
    private static final int INDEX_TEX_U = 5;
    private static final int INDEX_TEX_V = 6;
    private static final int INDEX_LIGHT = 7;

    private static ReservedVertexRange range;
    private static IntBuffer words;

    /** Share the host output ABI so native workers can finish without pinning the Java heap. */
    static ReservedVertexRange getVertexData(int vertexCount) {
        var size = Math.multiplyExact(vertexCount, STRIDE * Integer.BYTES);
        if (range == null || range.byteCapacity() < size) {
            var storage = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
            var next = new ReservedVertexRange(NativeBuffer.borrow(storage).ptr(), size, storage);
            words = storage.asIntBuffer();
            range = next;
        }
        return range;
    }

    /**
     * <p>
     * Requires: native rendering succeeded for exactly this prefix of the current carrier.
     *
     * <p>
     * Failure: consumer exceptions propagate unchanged after any already accepted prefix. The caller must not replay
     * that prefix as a recovery attempt.
     */
    static void write(VertexConsumer vertexBuffer, int vertexCount, int overlayUv) {
        try (var ignored = NativeProfiler.beginFallbackVertexWrite()) {
            var vertexData = words;
            for (int i = 0; i < vertexCount; i++) {
                var offset = i * STRIDE;

                var color = vertexData.get(offset + INDEX_COLOR);
                var r = (color & 0xFF) / 255f;
                var g = ((color >>> 8) & 0xFF) / 255f;
                var b = ((color >>> 16) & 0xFF) / 255f;
                var a = (color >>> 24) / 255f;

                var normal = vertexData.get(offset + INDEX_NORMAL);
                var normalX = ((byte)((normal & 0xFF))) / 127f;
                var normalY = ((byte)((normal >>> 8) & 0xFF)) / 127f;
                var normalZ = ((byte)((normal >>> 16) & 0xFF)) / 127f;

                vertexBuffer.vertex(Float.intBitsToFloat(vertexData.get(offset + INDEX_X)),
                    Float.intBitsToFloat(vertexData.get(offset + INDEX_Y)),
                    Float.intBitsToFloat(vertexData.get(offset + INDEX_Z)), r, g, b, a,
                    Float.intBitsToFloat(vertexData.get(offset + INDEX_TEX_U)),
                    Float.intBitsToFloat(vertexData.get(offset + INDEX_TEX_V)), overlayUv,
                    vertexData.get(offset + INDEX_LIGHT), normalX, normalY, normalZ);
            }
        }
    }
}
