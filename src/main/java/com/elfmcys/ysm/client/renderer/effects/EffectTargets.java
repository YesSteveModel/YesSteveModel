package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.client.GlOwner;
import com.elfmcys.ysm.client.GlOwner.Kind;
import com.elfmcys.ysm.client.renderer.effects.gl.GlCapabilityProbe.Main;
import com.elfmcys.ysm.client.renderer.effects.gl.GlStateGuard;
import com.elfmcys.ysm.client.renderer.effects.gl.GlTargetChecks;
import com.elfmcys.ysm.client.renderer.effects.gl.GlTargetChecks.Layout;
import com.elfmcys.ysm.client.renderer.effects.gl.GlTargetChecks.Target;
import com.elfmcys.ysm.client.renderer.effects.gl.PixelUnpackGuard;
import com.elfmcys.ysm.proto.mixel.asset.model.data.TempResolution;
import com.elfmcys.ysm.util.Closeable;
import java.util.EnumSet;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.system.MemoryStack;

import static org.lwjgl.opengl.GL41C.*;

/**
 * One exclusive set per active world call. An outer mask can still be live when a hand callback renders another world.
 * Keep only one idle set and never give its FBOs to a different main generation.
 * <p>
 * Seam: [work images](docs/architecture/rendering/effects-pipeline.md#目标寿命).
 */
final class EffectTargets implements Closeable {
    static final class Pool {
        private EffectTargets idle;
        private long generation;

        EffectTargets acquire(EffectMainTarget target) {
            var available = idle;
            idle = null;
            if (available != null) {
                if (available.owner == GlOwner.current() && available.main.equals(target.main()))
                    return available;
                available.destroy();
            }
            return new EffectTargets(this, target);
        }

        void reset() {
            generation++;
            if (idle != null) {
                idle.destroy();
                idle = null;
            }
        }
    }

    private enum Image {
        HOST, PING, DEPTH, LIGHT, FULL, OPACITY, GROUPS, HALF, M1, M2, M3, M4, ZERO, HALF_SECOND, QUARTER_SECOND
    }

    // FULL, HALF and LEVEL_1 reuse accum, M0 and M1 only after the last resolve read.
    enum Output {
        MAIN(Layout.COLOR, Image.HOST), PING(Layout.COLOR, Image.PING), DEPTH(Layout.DEPTH_COPY, Image.DEPTH),
        OVERLAY(Layout.DIRECT, Image.HOST), EMISSION(Layout.EMISSION, Image.LIGHT),
        DUAL(Layout.DUAL, Image.HOST, Image.LIGHT), WEIGHTED(Layout.WEIGHTED, Image.FULL, Image.OPACITY),
        WEIGHTED_LIGHT(Layout.WEIGHTED_EMISSION, Image.FULL, Image.OPACITY, Image.LIGHT),
        MASK(Layout.MASK, Image.GROUPS), FULL(Layout.HDR, Image.FULL), HALF(Layout.HDR, 1, Image.HALF),
        LEVEL_1(Layout.HDR, 2, Image.M1), LEVEL_2(Layout.HDR, 3, Image.M2), LEVEL_3(Layout.HDR, 4, Image.M3),
        LEVEL_4(Layout.HDR, 5, Image.M4), HALF_SECOND(Layout.HDR, 1, Image.HALF_SECOND),
        QUARTER_SECOND(Layout.HDR, 2, Image.QUARTER_SECOND), COLOR_LIGHT(Layout.COLOR_LIGHT, Image.HOST, Image.LIGHT);

        final Layout layout;
        private final Image[] images;
        private final int shift;

        Output(Layout layout, Image... images) {
            this(layout, 0, images);
        }

        Output(Layout layout, int shift, Image... images) {
            this.layout = layout;
            this.images = images;
            this.shift = shift;
        }

        int size(int full) {
            return ((full - 1) >> shift) + 1;
        }

        static Output temporary(TempResolution resolution, @Nullable Output previous) {
            // The composite still needs both images even when all dimensions round to one.
            return switch (resolution) {
                case FULL -> FULL;
                case HALF -> previous == HALF ? HALF_SECOND : HALF;
                case QUARTER -> previous == LEVEL_1 ? QUARTER_SECOND : LEVEL_1;
                default -> throw new AssertionError(resolution);
            };
        }
    }

    static final Output[] PYRAMID = {Output.HALF, Output.LEVEL_1, Output.LEVEL_2, Output.LEVEL_3, Output.LEVEL_4};

    final Main main;
    final int width;
    final int height;
    final int levels;
    final int screenTextureUnits;
    final float min;
    final float max;
    final boolean encodeBloom;
    private final GlOwner owner = GlOwner.require();
    private final Pool pool;
    private final long generation;
    private final GlTargetChecks checks;
    private final int[] textures = new int[Image.values().length];
    private final Target[] targets = new Target[Output.values().length];
    private final EnumSet<Output> rejected = EnumSet.noneOf(Output.class);
    private int vao;
    private boolean zeroRejected;
    private EffectCoverage coverage;
    private Contours.Tables contours;

    Contours.Tables contours() {
        if (contours == null)
            contours = new Contours.Tables(width, height);
        return contours;
    }

    private EffectTargets(Pool pool, EffectMainTarget target) {
        this.pool = pool;
        generation = pool.generation;
        main = target.main();
        width = main.color().width();
        height = main.color().height();
        levels = levels(Math.min(width, height));
        screenTextureUnits = target.capabilities().screenTextureUnits();
        checks = new GlTargetChecks(target.capabilities(), main);
        // The normal Minecraft and Oculus targets contain display values in UNORM storage. SRGB textures
        // automatically decode to linear samples; use matching conversion on every color write.
        int format = main.color().format();
        boolean floating = format == GL_RGBA16F || format == GL_RGBA32F;
        encodeBloom = !floating && main.color().encoding() != GL_SRGB;
        max = floating ? (format == GL_RGBA16F ? 65504f : Float.MAX_VALUE) : 1f;
        min = floating ? -max : 0;
    }

    static int levels(int shortSide) {
        int limit = shortSide >= 1800 ? 5 : 4;
        int count = 1;
        while (count < limit && PYRAMID[count - 1].size(shortSide) > 32)
            count++;
        return count;
    }

    EffectCoverage coverage() {
        if (coverage == null)
            coverage = new EffectCoverage(width, height, levels);
        coverage.reset();
        return coverage;
    }

    boolean supports(GlStateGuard guard, Output out) {
        return !rejected.contains(out) && checks.supports(guard, out.layout);
    }

    boolean prepare(GlStateGuard guard, Output out) {
        if (targets[out.ordinal()] != null)
            return true;
        if (!supports(guard, out))
            return false;
        int w = out.size(width);
        int h = out.size(height);
        int[] attachments = new int[out.images.length];
        for (int i = 0; i < attachments.length; i++) {
            var image = out.images[i];
            if (image == Image.HOST) {
                attachments[i] = main.color().texture();
                continue;
            }
            if (textures[image.ordinal()] == 0)
                textures[image.ordinal()] = allocate(guard, image, w, h);
            if ((attachments[i] = textures[image.ordinal()]) == 0) {
                rejected.add(out);
                return false;
            }
        }

        int fbo = glGenFramebuffers();
        Target configured = null;
        try {
            if (fbo != 0)
                configured = checks.configure(guard, fbo, out.layout, w, h, attachments);
            if (configured == null) {
                rejected.add(out);
                return false;
            }
            targets[out.ordinal()] = configured;
            return true;
        } finally {
            if (configured == null && fbo != 0)
                owner.retire(Kind.FRAMEBUFFER, fbo);
        }
    }

    boolean supportsZero() {
        return !zeroRejected;
    }

    boolean prepareZero(GlStateGuard guard) {
        if (textures[Image.ZERO.ordinal()] == 0)
            textures[Image.ZERO.ordinal()] = allocate(guard, Image.ZERO, 1, 1);
        zeroRejected = textures[Image.ZERO.ordinal()] == 0;
        return !zeroRejected;
    }

    private int allocate(GlStateGuard guard, Image image, int w, int h) {
        int format = switch (image) {
            case PING -> main.color().format();
            case DEPTH -> main.depth().format();
            case OPACITY -> GL_R32F;
            case GROUPS, ZERO -> GL_R8UI;
            default -> GL_RGBA16F;
        };
        guard.touchUnit(0);
        int id = glGenTextures();
        if (id == 0)
            return 0;
        boolean ready = false;
        try (var ignored = PixelUnpackGuard.open()) {
            glBindTexture(GL_TEXTURE_2D, id);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, 0);
            if (image == Image.ZERO) {
                try (var stack = MemoryStack.stackPush()) {
                    glTexImage2D(GL_TEXTURE_2D, 0, format, 1, 1, 0, GL_RED_INTEGER, GL_UNSIGNED_BYTE, stack.calloc(1));
                }
            } else {
                GlTargetChecks.allocateStorage(format, w, h);
            }
            // Only fresh storage is checked here. Attachment combinations have a separate failure domain.
            ready = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH) == w;
            return ready ? id : 0;
        } finally {
            if (!ready)
                owner.retire(Kind.TEXTURE, id);
        }
    }

    int image(Output out) {
        var image = out.images[0];
        return image == Image.HOST ? main.color().texture() : textures[image.ordinal()];
    }

    int opacity() {
        return textures[Image.OPACITY.ordinal()];
    }

    int mask(boolean zero) {
        return textures[(zero ? Image.ZERO : Image.GROUPS).ordinal()];
    }

    Target target(Output out) {
        return targets[out.ordinal()];
    }

    int fullscreenVao() {
        if (vao == 0)
            vao = glGenVertexArrays();
        return vao;
    }

    // Stage B only needs MAIN. Deleting the borrowed containers also works outside the GL guard on skip.
    void finishA() {
        for (int i = 0; i < targets.length; i++) {
            var target = targets[i];
            if (target != null && i != Output.MAIN.ordinal() && target.borrowsHost()) {
                owner.retire(Kind.FRAMEBUFFER, target.fbo());
                targets[i] = null;
            }
        }
    }

    @Override
    public void close() {
        if (generation != pool.generation || owner != GlOwner.current()) {
            destroy();
        } else {
            finishA();
            var color = target(Output.MAIN);
            if (color != null) {
                owner.retire(Kind.FRAMEBUFFER, color.fbo());
                targets[Output.MAIN.ordinal()] = null;
            }
            if (pool.idle != null)
                pool.idle.destroy();
            pool.idle = this;
        }
    }

    private void destroy() {
        for (var fbo : targets)
            if (fbo != null)
                owner.retire(Kind.FRAMEBUFFER, fbo.fbo());
        owner.retire(Kind.TEXTURE, textures);
        owner.retire(Kind.VERTEX_ARRAY, vao);
    }
}
