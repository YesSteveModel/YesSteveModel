package com.elfmcys.ysm.client.renderer.effects.gl;

import com.elfmcys.ysm.model.resource.client.ModelTextureLimit;
import org.lwjgl.opengl.GL;

import static org.lwjgl.opengl.GL43C.*;

/**
 * Execution: query at service startup on the render thread. Replace on context change. No storage, rendering or
 * readback is needed to inspect device limits.
 * <p>
 * Seam: [device facts](docs/architecture/rendering/effects-gl-state.md#设备与附件).
 */
public record GlCapabilityProbe(boolean available, int uboAlignment, int maxTextureSize, int outputs,
    boolean opacityBlend, boolean integerMask, int screenTextureUnits) {

    public static GlCapabilityProbe query() {
        var caps = GL.getCapabilities();
        if (!caps.OpenGL41 || !caps.OpenGL33 || !caps.OpenGL30 || !caps.OpenGL31 || !caps.OpenGL32
            || (glGetInteger(GL_CONTEXT_PROFILE_MASK) & GL_CONTEXT_CORE_PROFILE_BIT) == 0) {
            return new GlCapabilityProbe(false, 0, 0, 0, false, false, 0);
        }
        int alignment = glGetInteger(GL_UNIFORM_BUFFER_OFFSET_ALIGNMENT);
        int size = ModelTextureLimit.maximum();
        int outputs = Math.min(glGetInteger(GL_MAX_COLOR_ATTACHMENTS), glGetInteger(GL_MAX_DRAW_BUFFERS));
        if (!indexedFactors())
            outputs = Math.min(outputs, 1);
        int combined = glGetInteger(GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS);
        int screenUnits = Math.min(combined, glGetInteger(GL_MAX_TEXTURE_IMAGE_UNITS));
        boolean core = alignment > 0 && outputs >= 1 && glGetInteger(GL_MAX_UNIFORM_BUFFER_BINDINGS) >= 2
            && glGetInteger(GL_MAX_UNIFORM_BLOCK_SIZE) >= 1024 && glGetInteger(GL_MAX_VERTEX_UNIFORM_BLOCKS) >= 2
            && glGetInteger(GL_MAX_FRAGMENT_UNIFORM_BLOCKS) >= 2 && glGetInteger(GL_MAX_VERTEX_ATTRIBS) >= 6
            && glGetInteger(GL_MAX_VERTEX_TEXTURE_IMAGE_UNITS) >= 4 && screenUnits >= 8 && combined >= 11
            && renderable(GL_RGBA16F) && supports(GL_RGBA16F, GL_FRAMEBUFFER_BLEND) && supports(GL_RGBA16F, GL_FILTER);
        return new GlCapabilityProbe(core, alignment, size, outputs,
            core && outputs >= 2 && renderable(GL_R32F) && supports(GL_R32F, GL_FRAMEBUFFER_BLEND),
            core && renderable(GL_R8UI), screenUnits);
    }

    static boolean indexedFactors() {
        var caps = GL.getCapabilities();
        return caps.glBlendFuncSeparatei != 0 && caps.glBlendEquationSeparatei != 0;
    }

    // The formats used here are required desktop color formats. On newer contexts
    // allow reported limitations to veto the core guarantee without a probe draw.
    private static boolean renderable(int format) {
        return supports(format, GL_INTERNALFORMAT_SUPPORTED) && supports(format, GL_FRAMEBUFFER_RENDERABLE);
    }

    private static boolean supports(int format, int operation) {
        var caps = GL.getCapabilities();
        return !(caps.OpenGL43 || caps.GL_ARB_internalformat_query2)
            || glGetInternalformati(GL_TEXTURE_2D, format, operation) != GL_NONE;
    }

    public boolean independentBlend() {
        return available && outputs >= 2;
    }

    /**
     * Requires: the supplied names identify the host's GL_TEXTURE_2D storage, with zero for absent depth. The host
     * generation must advance on replacement even when GL reuses a name.
     *
     * @return current main target, or null if the color target is not usable. Depth can fail independently.
     */
    public Main inspectMain(GlStateGuard guard, long generation, int fbo, int colorId, int depthId) {
        if (!available || !bindSingleSample(fbo) || glGetInteger(GL_DRAW_BUFFER0) != GL_COLOR_ATTACHMENT0)
            return null;
        Image color = inspect(guard, GL_COLOR_ATTACHMENT0, colorId);
        if (color == null || !color.color())
            return null;
        return new Main(generation, fbo, color, inspectDepth(guard, color, depthId));
    }

    /** A separate depth source replaces unusable main depth. Its failure leaves only color available. */
    public Main inspectWorldDepth(GlStateGuard guard, Main main, long generation, int fbo, int depthId) {
        Image depth = bindSingleSample(fbo) ? inspectDepth(guard, main.color(), depthId) : null;
        return new Main(main.generation(), main.fbo(), main.color(), depth, generation, fbo);
    }

    private static boolean bindSingleSample(int fbo) {
        if (fbo == 0 || !glIsFramebuffer(fbo))
            return false;
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
        return glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE
            && glGetInteger(GL_SAMPLES) == 0;
    }

    private static Image inspectDepth(GlStateGuard guard, Image color, int depthId) {
        Image depth = inspect(guard, GL_DEPTH_ATTACHMENT, depthId);
        return depth != null && depth.depth() && color.sameSize(depth) ? depth : null;
    }

    /** Either host storage can recycle all names on resize, invalidating cached attachments. */
    public record Main(long generation, int fbo, Image color, Image depth, long depthGeneration, int depthFbo) {
        public Main(long generation, int fbo, Image color, Image depth) {
            this(generation, fbo, color, depth, generation, fbo);
        }
    }

    /** Single-sample image. Format is sized even for an unsized host depth declaration. */
    public record Image(int texture, int level, int format, int width, int height, int encoding, boolean sampleable) {
        public boolean sameSize(Image other) {
            return width == other.width && height == other.height;
        }

        public boolean color() {
            return format == GL_RGBA8 || format == GL_SRGB8_ALPHA8 || format == GL_RGBA16F || format == GL_RGBA32F
                || format == GL_RGB10_A2 || format == GL_RGB8;
        }

        public boolean depth() {
            return format == GL_DEPTH_COMPONENT24 || format == GL_DEPTH_COMPONENT32F || format == GL_DEPTH24_STENCIL8
                || format == GL_DEPTH32F_STENCIL8 || format == GL_DEPTH_COMPONENT16 || format == GL_DEPTH_COMPONENT32;
        }
    }

    static int attachment(int point, int parameter) {
        return glGetFramebufferAttachmentParameteri(GL_DRAW_FRAMEBUFFER, point, parameter);
    }

    static Image inspect(GlStateGuard guard, int point, int id) {
        if (id == 0 || attachment(point, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE) != GL_TEXTURE
            || attachment(point, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME) != id)
            return null;
        int level = attachment(point, GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_LEVEL);
        int encoding = attachment(point, GL_FRAMEBUFFER_ATTACHMENT_COLOR_ENCODING);
        guard.touchUnit(0);
        glBindTexture(GL_TEXTURE_2D, id);
        int format = glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_INTERNAL_FORMAT);
        int width = glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_WIDTH);
        int height = glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_HEIGHT);
        if (format == GL_DEPTH_COMPONENT || format == GL_DEPTH_STENCIL) {
            int depth = glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_DEPTH_SIZE);
            int stencil = glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_STENCIL_SIZE);
            int type = glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_DEPTH_TYPE);
            format = depthFormat(depth, stencil, type);
        }
        boolean sampleable = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_BASE_LEVEL) == level
            && glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_R) == GL_RED;
        if (point != GL_DEPTH_ATTACHMENT) {
            sampleable &= glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_G) == GL_GREEN
                && glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_B) == GL_BLUE
                && glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_A) == GL_ALPHA;
        } else if ((format == GL_DEPTH24_STENCIL8 || format == GL_DEPTH32F_STENCIL8)
            && (GL.getCapabilities().OpenGL43 || GL.getCapabilities().GL_ARB_stencil_texturing)) {
            sampleable &= glGetTexParameteri(GL_TEXTURE_2D, GL_DEPTH_STENCIL_TEXTURE_MODE) == GL_DEPTH_COMPONENT;
        }
        return new Image(id, level, format, width, height, encoding, sampleable);
    }

    static int depthFormat(int depth, int stencil, int type) {
        if (type == GL_UNSIGNED_NORMALIZED) {
            if (depth == 24 && stencil == 8)
                return GL_DEPTH24_STENCIL8;
            if (stencil != 0)
                return GL_NONE;
            return switch (depth) {
                case 16 -> GL_DEPTH_COMPONENT16;
                case 24 -> GL_DEPTH_COMPONENT24;
                case 32 -> GL_DEPTH_COMPONENT32;
                default -> GL_NONE;
            };
        }
        if (type == GL_FLOAT && depth == 32) {
            if (stencil == 8)
                return GL_DEPTH32F_STENCIL8;
            if (stencil == 0)
                return GL_DEPTH_COMPONENT32F;
        }
        return GL_NONE;
    }
}
