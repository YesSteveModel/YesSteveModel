package com.elfmcys.ysm.client.renderer.effects.gl;

import com.elfmcys.ysm.client.GlOwner;
import com.elfmcys.ysm.client.renderer.trace.RenderTrace;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL43C;
import org.lwjgl.opengl.GL46C;

import static org.lwjgl.opengl.GL41C.*;

/**
 * Requires: the render thread has a qualified core context. Only mutate private VAOs, FBOs and texture objects. Use
 * indexed viewport and scissor calls on index zero. Do not enter host rendering or its caching wrappers inside the
 * scope.
 * <p>
 * Execution: close once before giving the same context back to the host.
 * <p>
 * Seam: [GL state isolation](docs/architecture/rendering/effects-gl-state.md#宿主状态).
 */
public final class GlStateGuard implements AutoCloseable {
    private final GlOwner owner = GlOwner.require();
    private final int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
    private final int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    private final int program = glGetInteger(GL_CURRENT_PROGRAM);
    private final int active = glGetInteger(GL_ACTIVE_TEXTURE);
    private final int[] textures = new int[9];
    private final int[] samplers = new int[9];
    private int touchedUnitsMask;
    private final Raster raster;
    private final Geometry geometry;

    private GlStateGuard(boolean render, boolean stageA) {
        raster = render ? new Raster() : null;
        geometry = stageA ? new Geometry() : null;
        if (render)
            raster.prepare();
        if (stageA)
            geometry.prepare();
    }

    /** Protects program, FBO and touched unit bindings. Does not set up drawing state. */
    public static GlStateGuard cold() {
        return new GlStateGuard(false, false);
    }

    /** Geometry and fullscreen. Call {@link #touchBlend} before modifying any slot. */
    public static GlStateGuard stageA() {
        return new GlStateGuard(true, true);
    }

    /** Fullscreen only. Leaves blend equations, depth parameters and higher slots untouched. */
    public static GlStateGuard stageB() {
        return new GlStateGuard(true, false);
    }

    /** Activates an ABI unit (0..8) before changing either texture or sampler. */
    public void touchUnit(int unit) {
        glActiveTexture(GL_TEXTURE0 + unit);
        if ((touchedUnitsMask & (1 << unit)) == 0) {
            textures[unit] = glGetInteger(GL_TEXTURE_BINDING_2D);
            samplers[unit] = glGetInteger(GL_SAMPLER_BINDING);
            touchedUnitsMask |= 1 << unit;
        }
    }

    /** Stage A only. Before indexed enable and write mask changes. */
    public void touchBlend(int slot) {
        if (geometry.slots[slot] == null)
            geometry.slots[slot] = new Blend(slot);
    }

    /** Stage A can reject all blended output before it allocates any work images. */
    public boolean canBlend() {
        return geometry.indexed || geometry.uniformFactors;
    }

    /**
     * Stage A only. Use for all blend factors and equations, including single-output passes.
     *
     * @return false if no available setter can preserve the host's heterogeneous factors. Skip this output without
     *         issuing its draw.
     */
    public boolean blendFunc(int slot, int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
        touchBlend(slot);
        if (geometry.indexed) {
            glBlendEquationSeparatei(slot, GL_FUNC_ADD, GL_FUNC_ADD);
            glBlendFuncSeparatei(slot, srcRgb, dstRgb, srcAlpha, dstAlpha);
        } else {
            if (slot != 0 || !geometry.uniformFactors)
                return false;
            glBlendEquationSeparate(GL_FUNC_ADD, GL_FUNC_ADD);
            glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
        }
        return true;
    }

    @Override
    public void close() {
        if (owner != GlOwner.current())
            return;
        try (var scope = RenderTrace.begin("RestoreState", false)) {
            restoreState();
        }
    }

    private void restoreState() {
        if (geometry != null)
            geometry.restore();
        if (raster != null)
            raster.restore();
        for (int mask = touchedUnitsMask; mask != 0; mask &= mask - 1) {
            int unit = Integer.numberOfTrailingZeros(mask);
            glActiveTexture(GL_TEXTURE0 + unit);
            glBindTexture(GL_TEXTURE_2D, textures[unit]);
            glBindSampler(unit, samplers[unit]);
        }
        if (touchedUnitsMask != 0)
            glActiveTexture(active);
        glUseProgram(program);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
    }

    private static void enable(int cap, boolean enabled) {
        if (enabled)
            glEnable(cap);
        else
            glDisable(cap);
    }

    private static void blend(int slot, boolean enabled, int[] mask) {
        if (enabled)
            glEnablei(GL_BLEND, slot);
        else
            glDisablei(GL_BLEND, slot);
        glColorMaski(slot, mask[0] != 0, mask[1] != 0, mask[2] != 0, mask[3] != 0);
    }

    private record UniformBuffer(int index, int binding, long start, long size) {
        UniformBuffer(int index) {
            this(index, glGetIntegeri(GL_UNIFORM_BUFFER_BINDING, index),
                glGetInteger64i(GL_UNIFORM_BUFFER_START, index), glGetInteger64i(GL_UNIFORM_BUFFER_SIZE, index));
        }

        void restore() {
            if (binding == 0 || size == 0)
                glBindBufferBase(GL_UNIFORM_BUFFER, index, binding);
            else
                glBindBufferRange(GL_UNIFORM_BUFFER, index, binding, start, size);
        }
    }

    private static final class Raster {
        private static final int[] DISABLE = {GL_STENCIL_TEST, GL_DEPTH_TEST, GL_CULL_FACE, GL_RASTERIZER_DISCARD,
            GL_COLOR_LOGIC_OP, GL_POLYGON_SMOOTH, GL_SAMPLE_ALPHA_TO_COVERAGE, GL_SAMPLE_ALPHA_TO_ONE,
            GL_SAMPLE_COVERAGE, GL_SAMPLE_MASK, GL_DEPTH_CLAMP, GL_DITHER};
        private final int vao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        private final int ubo = glGetInteger(GL_UNIFORM_BUFFER_BINDING);
        private final UniformBuffer frame = new UniformBuffer(0);
        private final UniformBuffer params = new UniformBuffer(1);
        private final boolean srgb = glIsEnabled(GL_FRAMEBUFFER_SRGB);
        private final boolean scissor = glIsEnabledi(GL_SCISSOR_TEST, 0);
        private final float[] viewport = new float[4];
        private final int[] box = new int[4];
        private final int[] polygon = new int[2];
        private final int[] color = new int[4];
        private final boolean blend = glIsEnabledi(GL_BLEND, 0);
        private final boolean[] clip = new boolean[glGetInteger(GL_MAX_CLIP_DISTANCES)];
        private int enabled;

        Raster() {
            glGetFloati_v(GL_VIEWPORT, 0, viewport);
            glGetIntegeri_v(GL_SCISSOR_BOX, 0, box);
            glGetIntegerv(GL_POLYGON_MODE, polygon);
            glGetIntegeri_v(GL_COLOR_WRITEMASK, 0, color);
            for (int i = 0; i < DISABLE.length; i++) {
                if (glIsEnabled(DISABLE[i]))
                    enabled |= 1 << i;
            }
            for (int i = 0; i < clip.length; i++)
                clip[i] = glIsEnabled(GL_CLIP_DISTANCE0 + i);
        }

        void prepare() {
            for (int i = 0; i < DISABLE.length; i++) {
                if ((enabled & (1 << i)) != 0)
                    glDisable(DISABLE[i]);
            }
            for (int i = 0; i < clip.length; i++)
                if (clip[i])
                    glDisable(GL_CLIP_DISTANCE0 + i);
            if (polygon[0] != GL_FILL)
                glPolygonMode(GL_FRONT_AND_BACK, GL_FILL);
            glDisablei(GL_SCISSOR_TEST, 0);
            glDisablei(GL_BLEND, 0);
            glColorMaski(0, true, true, true, true);
        }

        void restore() {
            blend(0, blend, color);
            if (scissor)
                glEnablei(GL_SCISSOR_TEST, 0);
            else
                glDisablei(GL_SCISSOR_TEST, 0);
            glScissorIndexed(0, box[0], box[1], box[2], box[3]);
            glViewportIndexedf(0, viewport[0], viewport[1], viewport[2], viewport[3]);
            if (polygon[0] != GL_FILL)
                glPolygonMode(GL_FRONT_AND_BACK, polygon[0]);
            for (int i = 0; i < clip.length; i++)
                if (clip[i])
                    glEnable(GL_CLIP_DISTANCE0 + i);
            for (int i = 0; i < DISABLE.length; i++) {
                // Geometry may have enabled depth testing or culling.
                if (DISABLE[i] == GL_DEPTH_TEST || DISABLE[i] == GL_CULL_FACE || (enabled & (1 << i)) != 0)
                    enable(DISABLE[i], (enabled & (1 << i)) != 0);
            }
            enable(GL_FRAMEBUFFER_SRGB, srgb);
            frame.restore();
            params.restore();
            // Indexed binds also change the generic binding.
            glBindBuffer(GL_UNIFORM_BUFFER, ubo);
            glBindVertexArray(vao);
        }
    }

    private static final class Blend {
        private final boolean enabled;
        private final int[] color = new int[4];
        private final int srcRgb, dstRgb, srcAlpha, dstAlpha, eqRgb, eqAlpha;

        Blend(int slot) {
            enabled = glIsEnabledi(GL_BLEND, slot);
            glGetIntegeri_v(GL_COLOR_WRITEMASK, slot, color);
            srcRgb = glGetIntegeri(GL_BLEND_SRC_RGB, slot);
            dstRgb = glGetIntegeri(GL_BLEND_DST_RGB, slot);
            srcAlpha = glGetIntegeri(GL_BLEND_SRC_ALPHA, slot);
            dstAlpha = glGetIntegeri(GL_BLEND_DST_ALPHA, slot);
            eqRgb = glGetIntegeri(GL_BLEND_EQUATION_RGB, slot);
            eqAlpha = glGetIntegeri(GL_BLEND_EQUATION_ALPHA, slot);
        }

        boolean sameFactors(Blend other) {
            return srcRgb == other.srcRgb && dstRgb == other.dstRgb && srcAlpha == other.srcAlpha
                && dstAlpha == other.dstAlpha && eqRgb == other.eqRgb && eqAlpha == other.eqAlpha;
        }

        void restore(int slot, boolean indexed, boolean uniform) {
            if (indexed) {
                glBlendFuncSeparatei(slot, srcRgb, dstRgb, srcAlpha, dstAlpha);
                glBlendEquationSeparatei(slot, eqRgb, eqAlpha);
            } else if (uniform && slot == 0) {
                glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
                glBlendEquationSeparate(eqRgb, eqAlpha);
            }
            if (slot != 0)
                blend(slot, enabled, color);
        }
    }

    private static final class Geometry {
        private final Blend[] slots = new Blend[3];
        private final boolean indexed = GlCapabilityProbe.indexedFactors();
        private boolean uniformFactors;
        private final int array = glGetInteger(GL_ARRAY_BUFFER_BINDING);
        private final int depthFunc = glGetInteger(GL_DEPTH_FUNC);
        private final boolean write = glGetBoolean(GL_DEPTH_WRITEMASK);
        private final boolean offset = glIsEnabled(GL_POLYGON_OFFSET_FILL);
        private final float factor = glGetFloat(GL_POLYGON_OFFSET_FACTOR);
        private final float units = glGetFloat(GL_POLYGON_OFFSET_UNITS);
        private final float clamp = (GL.getCapabilities().OpenGL46 || GL.getCapabilities().GL_ARB_polygon_offset_clamp)
            ? glGetFloat(GL46C.GL_POLYGON_OFFSET_CLAMP) : 0;
        private final int front = glGetInteger(GL_FRONT_FACE);
        private final int cull = glGetInteger(GL_CULL_FACE_MODE);
        private final boolean restart = glIsEnabled(GL_PRIMITIVE_RESTART);
        private final boolean fixedRestart =
            (GL.getCapabilities().OpenGL43 || GL.getCapabilities().GL_ARB_ES3_compatibility)
                && glIsEnabled(GL43C.GL_PRIMITIVE_RESTART_FIXED_INDEX);
        private final double[] depthRange = new double[2];

        Geometry() {
            glGetDoublei_v(GL_DEPTH_RANGE, 0, depthRange);
            // Non-indexed setters broadcast even to slots outside this framebuffer.
            if (!indexed) {
                slots[0] = new Blend(0);
                uniformFactors = true;
                int count = glGetInteger(GL_MAX_DRAW_BUFFERS);
                for (int i = 1; i < count; i++)
                    uniformFactors &= slots[0].sameFactors(new Blend(i));
            }
        }

        void prepare() {
            if (restart)
                glDisable(GL_PRIMITIVE_RESTART);
            if (fixedRestart)
                glDisable(GL43C.GL_PRIMITIVE_RESTART_FIXED_INDEX);
            glDepthRangeIndexed(0, 0, 1);
            glDepthMask(false);
            glDepthFunc(GL_LEQUAL);
            glFrontFace(GL_CCW);
        }

        void restore() {
            for (int i = 0; i < slots.length; i++)
                if (slots[i] != null)
                    slots[i].restore(i, indexed, uniformFactors);
            if (restart)
                glEnable(GL_PRIMITIVE_RESTART);
            if (fixedRestart)
                glEnable(GL43C.GL_PRIMITIVE_RESTART_FIXED_INDEX);
            glFrontFace(front);
            glCullFace(cull);
            if (clamp != 0)
                GL46C.glPolygonOffsetClamp(factor, units, clamp);
            else
                glPolygonOffset(factor, units);
            enable(GL_POLYGON_OFFSET_FILL, offset);
            glDepthRangeIndexed(0, depthRange[0], depthRange[1]);
            glDepthMask(write);
            glDepthFunc(depthFunc);
            glBindBuffer(GL_ARRAY_BUFFER, array);
        }
    }
}
