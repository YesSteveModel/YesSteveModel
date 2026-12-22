package com.elfmcys.ysm.client.renderer.effects.gl;

import com.elfmcys.ysm.client.GlOwner;
import static org.lwjgl.opengl.GL41C.*;

/**
 * Requires: tightly packed 2D uploads or storage allocation inside a {@link GlStateGuard}. A null client pointer would
 * otherwise mean offset zero into the host's unpack buffer.
 * <p>
 * Execution: open and close once on the same render context.
 */
public final class PixelUnpackGuard implements AutoCloseable {
    private final GlOwner owner = GlOwner.require();
    private final int buffer = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
    private final int alignment = glGetInteger(GL_UNPACK_ALIGNMENT);
    private final int rowLength = glGetInteger(GL_UNPACK_ROW_LENGTH);
    private final int rows = glGetInteger(GL_UNPACK_SKIP_ROWS);
    private final int pixels = glGetInteger(GL_UNPACK_SKIP_PIXELS);
    private final int swap = glGetInteger(GL_UNPACK_SWAP_BYTES);

    private PixelUnpackGuard() {
        if (buffer != 0)
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
        if (alignment != 1)
            glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
        if (rowLength != 0)
            glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
        if (rows != 0)
            glPixelStorei(GL_UNPACK_SKIP_ROWS, 0);
        if (pixels != 0)
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, 0);
        if (swap != 0)
            glPixelStorei(GL_UNPACK_SWAP_BYTES, 0);
    }

    public static PixelUnpackGuard open() {
        return new PixelUnpackGuard();
    }

    @Override
    public void close() {
        if (owner != GlOwner.current())
            return;
        if (swap != 0)
            glPixelStorei(GL_UNPACK_SWAP_BYTES, swap);
        if (pixels != 0)
            glPixelStorei(GL_UNPACK_SKIP_PIXELS, pixels);
        if (rows != 0)
            glPixelStorei(GL_UNPACK_SKIP_ROWS, rows);
        if (rowLength != 0)
            glPixelStorei(GL_UNPACK_ROW_LENGTH, rowLength);
        if (alignment != 1)
            glPixelStorei(GL_UNPACK_ALIGNMENT, alignment);
        if (buffer != 0)
            glBindBuffer(GL_PIXEL_UNPACK_BUFFER, buffer);
    }
}
