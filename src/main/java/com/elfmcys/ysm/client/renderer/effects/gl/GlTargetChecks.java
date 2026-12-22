package com.elfmcys.ysm.client.renderer.effects.gl;

import com.elfmcys.ysm.client.GlOwner;
import com.elfmcys.ysm.client.GlOwner.Kind;
import com.elfmcys.ysm.client.renderer.effects.gl.GlCapabilityProbe.Image;
import com.elfmcys.ysm.client.renderer.effects.gl.GlCapabilityProbe.Main;

import static org.lwjgl.opengl.GL41C.*;

/**
 * Requires: render thread, a qualified device and main target, private FBOs and ordinary single-sample 2D textures. No
 * texture views or shared backing under different names.
 * <p>
 * Ownership: retain with the target pool. Discard on main replacement or resource reload. No GL objects survive a
 * capability test. The caller owns all actual objects.
 * <p>
 * Seam: [attachment checks](docs/architecture/rendering/effects-gl-state.md#设备与附件).
 */
public final class GlTargetChecks {
    private final GlCapabilityProbe device;
    private final Main main;
    private int tried;
    private int passed;

    public GlTargetChecks(GlCapabilityProbe device, Main main) {
        this.device = device;
        this.main = main;
    }

    public enum Layout {
        COLOR(false, 1), HDR(false, 1), DEPTH_COPY(false, 0), DIRECT(true, 1), EMISSION(true, 1), DUAL(true, 2),
        WEIGHTED(true, 2), WEIGHTED_EMISSION(true, 3), MASK(true, 1), COLOR_LIGHT(false, 2);

        private final boolean testDepth;
        private final int outputs;

        Layout(boolean testDepth, int outputs) {
            this.testDepth = testDepth;
            this.outputs = outputs;
        }

        boolean allowed(GlCapabilityProbe device, Main main) {
            if (!device.available() || outputs > device.outputs())
                return false;
            if ((testDepth || this == DEPTH_COPY) && main.depth() == null)
                return false;
            return switch (this) {
                case MASK -> device.integerMask();
                case WEIGHTED, WEIGHTED_EMISSION -> device.opacityBlend();
                default -> true;
            };
        }

        private boolean hostColor() {
            return this == DIRECT || this == DUAL || this == COLOR_LIGHT;
        }

        int format(Main main, int slot) {
            return switch (this) {
                case COLOR, DIRECT -> main.color().format();
                case DUAL, COLOR_LIGHT -> slot == 0 ? main.color().format() : GL_RGBA16F;
                case HDR, EMISSION -> GL_RGBA16F;
                case WEIGHTED, WEIGHTED_EMISSION -> slot == 1 ? GL_R32F : GL_RGBA16F;
                case MASK -> GL_R8UI;
                case DEPTH_COPY -> main.depth().format();
            };
        }
    }

    /** Cold check for a requested configuration. Does not require programs or full-size work images. */
    public boolean supports(GlStateGuard guard, Layout layout) {
        int bit = 1 << layout.ordinal();
        if ((tried & bit) == 0) {
            if (layout.allowed(device, main) && (layout != Layout.WEIGHTED_EMISSION || supports(guard, Layout.WEIGHTED))
                && test(guard, layout))
                passed |= bit;
            tried |= bit;
        }
        return (passed & bit) != 0;
    }

    private boolean test(GlStateGuard guard, Layout layout) {
        var owner = GlOwner.require();
        int[] work = new int[3];
        int fbo = glGenFramebuffers();
        if (fbo == 0)
            return false;
        try (var ignored = PixelUnpackGuard.open()) {
            guard.touchUnit(0);
            int[] colors = new int[layout.outputs];
            for (int i = 0; i < layout.outputs; i++) {
                if (i == 0 && layout.hostColor()) {
                    colors[i] = main.color().texture();
                } else {
                    colors[i] = allocate(work, i, layout.format(main, i));
                }
            }
            int depth = layout == Layout.DEPTH_COPY ? allocate(work, 0, main.depth().format())
                : layout.testDepth ? main.depth().texture() : 0;
            if (layout == Layout.DEPTH_COPY && depth == 0)
                return false;
            // A 1x1 color image can be paired with full-sized host depth. Real
            // attachments still need a separate check, including exact dimensions.
            return mount(guard, fbo, layout, colors, depth, 1, 1);
        } finally {
            owner.retire(Kind.FRAMEBUFFER, fbo);
            owner.retire(Kind.TEXTURE, work);
        }
    }

    private static int allocate(int[] work, int slot, int format) {
        int texture = work[slot] = glGenTextures();
        if (texture == 0)
            return 0;
        glBindTexture(GL_TEXTURE_2D, texture);
        allocateStorage(format, 1, 1);
        return texture;
    }

    /** Requires a fresh, private 2D texture bound inside both the state guard and the unpack guard. */
    public static void allocateStorage(int format, int width, int height) {
        int external = switch (format) {
            case GL_DEPTH_COMPONENT16, GL_DEPTH_COMPONENT24, GL_DEPTH_COMPONENT32, GL_DEPTH_COMPONENT32F ->
                GL_DEPTH_COMPONENT;
            case GL_DEPTH24_STENCIL8, GL_DEPTH32F_STENCIL8 -> GL_DEPTH_STENCIL;
            case GL_R8UI -> GL_RED_INTEGER;
            default -> GL_RGBA;
        };
        int type = switch (format) {
            case GL_DEPTH24_STENCIL8 -> GL_UNSIGNED_INT_24_8;
            case GL_DEPTH32F_STENCIL8 -> GL_FLOAT_32_UNSIGNED_INT_24_8_REV;
            default -> GL_UNSIGNED_BYTE;
        };
        glTexImage2D(GL_TEXTURE_2D, 0, format, width, height, 0, external, type, 0L);
    }

    /**
     * Requires: a fresh private FBO. Supply color textures in output order, or the destination depth texture alone for
     * DEPTH_COPY. Main depth is attached implicitly for depth-tested geometry. Only HDR can use reduced dimensions.
     * <p>
     * Ensures: on success the FBO may be rebound until storage or attachments change. The caller must exclude every
     * sampled texture using {@link Target#disjoint}.
     *
     * @return null on failure. The caller still owns the unqualified FBO.
     */
    public Target configure(GlStateGuard guard, int fbo, Layout layout, int width, int height, int... textures) {
        if (!supports(guard, layout))
            return null;
        if (layout != Layout.HDR && (width != main.color().width() || height != main.color().height()))
            return null;
        int depth = layout.testDepth ? main.depth().texture() : 0;
        int[] colors = textures;
        if (layout == Layout.DEPTH_COPY) {
            if (textures[0] == main.depth().texture())
                return null;
            depth = textures[0];
            colors = new int[0];
        }
        if (layout == Layout.WEIGHTED_EMISSION && !mount(guard, fbo, Layout.WEIGHTED, colors, depth, width, height)) {
            passed &= ~((1 << Layout.WEIGHTED.ordinal()) | (1 << layout.ordinal()));
            return null;
        }
        if (!mount(guard, fbo, layout, colors, depth, width, height)) {
            // The pool can request several independent HDR sizes. A failed full-size
            // allocation says nothing about a half-resolution temporary target.
            if (layout != Layout.HDR)
                passed &= ~(1 << layout.ordinal());
            if (layout == Layout.WEIGHTED)
                passed &= ~(1 << Layout.WEIGHTED_EMISSION.ordinal());
            return null;
        }
        return new Target(fbo, depth, colors.clone(),
            layout.testDepth || colors.length != 0 && colors[0] == main.color().texture());
    }

    public static final class Target {
        private final int fbo;
        private final int depth;
        private final int[] colors;

        private final boolean borrowsHost;

        private Target(int fbo, int depth, int[] colors, boolean borrowsHost) {
            this.borrowsHost = borrowsHost;
            this.fbo = fbo;
            this.depth = depth;
            this.colors = colors;
        }

        public boolean borrowsHost() {
            return borrowsHost;
        }

        public int fbo() {
            return fbo;
        }

        public boolean disjoint(int sampledTexture) {
            if (sampledTexture == depth)
                return false;
            for (int id : colors)
                if (id == sampledTexture)
                    return false;
            return true;
        }
    }

    private boolean mount(GlStateGuard guard, int fbo, Layout layout, int[] colors, int depth, int width, int height) {
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        int[] draws = new int[layout.outputs];
        for (int i = 0; i < draws.length; i++) {
            int id = colors[i];
            if (id == 0 || id == depth)
                return false;
            for (int j = 0; j < i; j++)
                if (id == colors[j])
                    return false;
            boolean host = id == main.color().texture();
            if (layout != Layout.COLOR && host != (i == 0 && layout.hostColor()))
                return false;
            draws[i] = GL_COLOR_ATTACHMENT0 + i;
            glFramebufferTexture2D(GL_FRAMEBUFFER, draws[i], GL_TEXTURE_2D, id, host ? main.color().level() : 0);
        }
        if (depth != 0)
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, depth,
                layout.testDepth ? main.depth().level() : 0);
        if (draws.length == 0)
            glDrawBuffer(GL_NONE);
        else
            glDrawBuffers(draws);
        glReadBuffer(draws.length == 0 ? GL_NONE : draws[0]);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE || glGetInteger(GL_SAMPLES) != 0)
            return false;
        for (int i = 0; i < device.outputs(); i++) {
            if (glGetInteger(GL_DRAW_BUFFER0 + i) != (i < draws.length ? draws[i] : GL_NONE))
                return false;
        }
        for (int i = 0; i < draws.length; i++) {
            Image image = GlCapabilityProbe.inspect(guard, draws[i], colors[i]);
            if (image == null || image.format() != layout.format(main, i))
                return false;
            if (colors[i] == main.color().texture()) {
                if (!image.equals(main.color()))
                    return false;
            } else if (!workImage(image, width, height))
                return false;
        }
        if (layout.testDepth || layout == Layout.DEPTH_COPY) {
            Image image = GlCapabilityProbe.inspect(guard, GL_DEPTH_ATTACHMENT, depth);
            if (layout.testDepth)
                return main.depth().equals(image);
            return image != null && image.format() == main.depth().format() && workImage(image, width, height);
        }
        return true;
    }

    private static boolean workImage(Image image, int width, int height) {
        return image.width() == width && image.height() == height && image.level() == 0 && image.sampleable();
    }
}
