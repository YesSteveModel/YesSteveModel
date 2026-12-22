package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.client.GlOwner;
import com.elfmcys.ysm.client.GlOwner.Kind;
import com.elfmcys.ysm.client.renderer.trace.RenderTrace;
import com.elfmcys.ysm.client.entity.EffectSnapshot.Instance;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Body;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Source;
import com.elfmcys.ysm.client.renderer.effects.gl.ShaderProgramManager.Linked;
import com.elfmcys.ysm.natives.NativeShaderValidator.Variant;
import com.elfmcys.ysm.natives.render.NativeEffectExtractor;
import com.elfmcys.ysm.natives.render.NativeEffectExtractor.Batch;
import com.elfmcys.ysm.natives.render.NativeEffectExtractor.CullMode;
import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import org.jetbrains.annotations.Nullable;

import static org.lwjgl.opengl.GL41C.*;

/**
 * Device-owned streams. Record selected passes inside one stage guard, upload once, then bind or draw by index with the
 * selected program current. Always end the stage before returning the guard or releasing its slices and pins.
 *
 * <p>
 * Seam: [GL state isolation](docs/architecture/rendering/effects-gl-state.md#宿主状态).
 */
final class EffectStreams {
    private static final Batch[] BATCHES = Batch.values();
    private static final int INDEXED_VERTICES = 1 << 16;

    private record Pass(Linked program, int frame, int parameters, @Nullable NativeEffectExtractor slice,
        int firstVertex, @Nullable StarPoints.Batch stars) {
        long byteSize() {
            return stars == null ? (long)slice.vertexCount() * slice.stride() : stars.data().length * Float.BYTES;
        }
    }

    private final GlOwner owner = GlOwner.require();
    private final EffectUniforms uniforms = new EffectUniforms();
    private final ArrayList<Pass> passes = new ArrayList<>();
    private final IdentityHashMap<Object, Pass> vertices = new IdentityHashMap<>();
    private final int[] samplers = new int[4];
    private EffectMainTarget target;
    private long vertexBytes;
    private int vbo, ebo, basicVao, builtinVao, starVao;
    private int starFrameBytes, starFrame;

    void begin(EffectMainTarget target, EffectView view, boolean firstPersonNoBody, float hostMin, float hostMax) {
        this.target = target;
        uniforms.begin(view, target.capabilities().uboAlignment(), firstPersonNoBody, hostMin, hostMax);
    }

    int geometry(Body body, @Nullable Instance instance, NativeEffectExtractor slice, Variant variant, Linked program) {
        return geometry(body, instance, slice, variant, program, null);
    }

    int geometry(Body body, @Nullable Instance instance, NativeEffectExtractor slice, Variant variant, Linked program,
        @Nullable int[] tags) {
        boolean custom = instance != null && body.source().entry(instance).definition().hasGeometry();
        var source = body.source();
        var color = target.main().color();
        int frame = uniforms.frame(program.frameBytes, source, body, custom ? instance : null, color.width(),
            color.height(), custom && source.entry(instance).definition().geometry().usesDepth());
        int params = 0;
        if (program.parameterBytes != 0) {
            params = variant == Variant.DISTORTION
                ? uniforms.distortion(program.parameterBytes,
                    source.entry(instance).definition().distortion().effectScale().orElseThrow())
                : uniforms.parameters(program.parameterBytes, tags != null ? tags : instance.parameters());
        }

        // Pulses share an extraction. Base-vertex indexing lets both strides use one stream without repacking.
        var previous = vertices.get(slice);
        int stride = slice.stride();
        int first = previous != null ? previous.firstVertex : Math.toIntExact((vertexBytes + stride - 1) / stride);
        var pass = new Pass(program, frame, params, slice, first, null);
        if (previous == null) {
            vertices.put(slice, pass);
            vertexBytes = ((long)first + slice.vertexCount()) * stride;
        }
        passes.add(pass);
        return passes.size() - 1;
    }

    int stars(StarPoints.Batch batch, Linked program) {
        // No body or instance inputs in the shader. Both variants read the same view fog.
        if (starFrameBytes < program.frameBytes) {
            var color = target.main().color();
            starFrameBytes = program.frameBytes;
            starFrame = uniforms.frame(starFrameBytes, null, null, null, color.width(), color.height(), true);
        }
        int stride = StarPoints.Batch.STRIDE;
        int first = Math.toIntExact((vertexBytes + stride - 1) / stride);
        var pass = new Pass(program, starFrame, 0, null, first, batch);
        vertexBytes = ((long)first + batch.count()) * stride;
        vertices.put(batch, pass);
        passes.add(pass);
        return passes.size() - 1;
    }

    int screen(@Nullable Source source, @Nullable Instance instance, Linked program, int width, int height,
        boolean depth, @Nullable int[] builtinParams) {
        int frame = uniforms.frame(program.frameBytes, source, null, instance, width, height, depth);
        int params =
            uniforms.parameters(program.parameterBytes, instance == null ? builtinParams : instance.parameters());
        passes.add(new Pass(program, frame, params, null, 0, null));
        return passes.size() - 1;
    }

    void upload() {
        try (var row = RenderTrace.enabled() && (vertexBytes != 0 || uniforms.uploadBytes() != 0)
            ? RenderTrace.begin("StreamUpload", true) : null) {
            if (row != null) {
                long bytes = uniforms.uploadBytes();
                for (var pass : vertices.values())
                    bytes += pass.byteSize();
                row.work(0, 0, 0, bytes, 0);
            }
            submit();
        }
    }

    private void submit() {
        uniforms.upload();
        if (vertexBytes == 0)
            return;
        if (vbo == 0)
            vbo = glGenBuffers();
        glBindBuffer(GL_ARRAY_BUFFER, vbo);
        glBufferData(GL_ARRAY_BUFFER, vertexBytes, GL_STREAM_DRAW);
        for (var pass : vertices.values()) {
            if (pass.stars != null) {
                glBufferSubData(GL_ARRAY_BUFFER, (long)pass.firstVertex * StarPoints.Batch.STRIDE, pass.stars.data());
                if (starVao == 0) {
                    starVao = glGenVertexArrays();
                    glBindVertexArray(starVao);
                    for (int i = 0; i < 3; i++) {
                        glVertexAttribDivisor(i, 1);
                        glEnableVertexAttribArray(i);
                    }
                }
                continue;
            }
            var slice = pass.slice;
            try {
                glBufferSubData(GL_ARRAY_BUFFER, (long)pass.firstVertex * slice.stride(), slice.vertices().nio());
            } finally {
                Reference.reachabilityFence(slice);
            }
            if (slice.stride() == 40 && basicVao == 0)
                basicVao = createVao(40);
            if (slice.stride() == 56 && builtinVao == 0)
                builtinVao = createVao(56);
        }
    }

    private int createVao(int stride) {
        int vao = glGenVertexArrays();
        try {
            glBindVertexArray(vao);
            glVertexAttribPointer(0, 3, GL_FLOAT, false, stride, 0L);
            glVertexAttribPointer(1, 3, GL_FLOAT, false, stride, 12L);
            glVertexAttribPointer(2, 2, GL_FLOAT, false, stride, 24L);
            glVertexAttribPointer(3, 4, GL_UNSIGNED_BYTE, true, stride, 32L);
            glVertexAttribIPointer(4, 1, GL_UNSIGNED_INT, stride, 36L);
            if (stride == 56)
                glVertexAttribPointer(5, 4, GL_FLOAT, false, stride, 40L);
            for (int i = 0; i < (stride == 56 ? 6 : 5); i++)
                glEnableVertexAttribArray(i);
            if (ebo == 0)
                ebo = createIndices();
            else
                glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, ebo);
            return vao;
        } catch (RuntimeException | Error e) {
            owner.retire(Kind.VERTEX_ARRAY, vao);
            throw e;
        }
    }

    private int createIndices() {
        var indices = new short[INDEXED_VERTICES / 4 * 6];
        for (int v = 0, i = 0; v < INDEXED_VERTICES; v += 4) {
            indices[i++] = (short)v;
            indices[i++] = (short)(v + 1);
            indices[i++] = (short)(v + 2);
            indices[i++] = (short)(v + 2);
            indices[i++] = (short)(v + 3);
            indices[i++] = (short)v;
        }
        int buffer = glGenBuffers();
        try {
            glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, buffer);
            glBufferData(GL_ELEMENT_ARRAY_BUFFER, indices, GL_STATIC_DRAW);
            return buffer;
        } catch (RuntimeException | Error e) {
            owner.retire(Kind.BUFFER, buffer);
            throw e;
        }
    }

    void bind(int index) {
        var pass = passes.get(index);
        uniforms.bind(0, pass.frame, pass.program.frameBytes);
        uniforms.bind(1, pass.parameters, pass.program.parameterBytes);
    }

    void draw(int index) {
        var pass = passes.get(index);
        var slice = pass.slice;
        bind(index);
        if (pass.stars != null) {
            drawStars(pass.firstVertex, pass.stars);
            return;
        }
        var mask = slice.maskMaterial();
        if (mask != null) {
            glUniform1f(pass.program.location(0), mask.alphaCutoff());
            glUniform1i(pass.program.location(1), mask.cutoffAfterModulation() ? 1 : 0);
        }
        glBindVertexArray(slice.stride() == 40 ? basicVao : builtinVao);
        int first = pass.firstVertex;
        int count = 0;
        CullMode mode = null;
        for (var batch : BATCHES) {
            int length = slice.vertexCount(batch);
            if (length == 0)
                continue;
            var next = slice.cull(batch);
            if (count > 0 && mode != next) {
                drawRange(mode, first, count);
                first += count;
                count = 0;
            }
            count += length;
            mode = next;
        }
        if (count > 0)
            drawRange(mode, first, count);
    }

    private void drawStars(int first, StarPoints.Batch batch) {
        glBindVertexArray(starVao);
        glBindBuffer(GL_ARRAY_BUFFER, vbo);
        // Keep gl_VertexID local to the strip. GL 4.1 has no base instance.
        int stride = StarPoints.Batch.STRIDE;
        for (int i = 0; i < 3; i++)
            glVertexAttribPointer(i, 4, GL_FLOAT, false, stride, (long)first * stride + i * 16);
        int count = batch.cross() ? 10 : 4;
        if (RenderTrace.enabled())
            RenderTrace.countDraw(count * batch.count());
        try (var range = RenderTrace.detail() ? RenderTrace.begin("DrawRange", true) : null) {
            if (range != null)
                range.draw(0, CullMode.NONE.ordinal(), first, count, batch.count(), 0, 0, 1);
            glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, count, batch.count());
        }
    }

    private static void drawRange(CullMode mode, int first, int count) {
        if (mode == CullMode.NONE) {
            glDisable(GL_CULL_FACE);
        } else {
            glEnable(GL_CULL_FACE);
            glCullFace(mode == CullMode.BACK ? GL_BACK : GL_FRONT);
        }
        // Primitive restart is disabled by the stage A guard, so index 65535 remains usable.
        while (count > 0) {
            int vertices = Math.min(count, INDEXED_VERTICES);
            if (RenderTrace.enabled())
                RenderTrace.countDraw(vertices);
            try (var range = RenderTrace.detail() ? RenderTrace.begin("DrawRange", true) : null) {
                if (range != null)
                    range.draw(0, mode.ordinal(), first, vertices, 1, 0, 0, 1);
                glDrawElementsBaseVertex(GL_TRIANGLES, vertices / 4 * 6, GL_UNSIGNED_SHORT, 0L, first);
            }
            count -= vertices;
            first += vertices;
        }
    }

    void texture(int unit, int id, boolean linear, boolean repeat) {
        target.guard().touchUnit(unit);
        int key = (linear ? 1 : 0) | (repeat ? 2 : 0);
        if (samplers[key] == 0) {
            int sampler = glGenSamplers();
            int filter = linear ? GL_LINEAR : GL_NEAREST;
            int wrap = repeat ? GL_REPEAT : GL_CLAMP_TO_EDGE;
            try {
                glSamplerParameteri(sampler, GL_TEXTURE_WRAP_S, wrap);
                glSamplerParameteri(sampler, GL_TEXTURE_WRAP_T, wrap);
                glSamplerParameteri(sampler, GL_TEXTURE_MIN_FILTER, filter);
                glSamplerParameteri(sampler, GL_TEXTURE_MAG_FILTER, filter);
                glSamplerParameteri(sampler, GL_TEXTURE_COMPARE_MODE, GL_NONE);
                samplers[key] = sampler;
            } catch (RuntimeException | Error e) {
                owner.retire(Kind.SAMPLER, sampler);
                throw e;
            }
        }
        glBindTexture(GL_TEXTURE_2D, id);
        glBindSampler(unit, samplers[key]);
    }

    void end() {
        passes.clear();
        vertices.clear();
        vertexBytes = 0;
        starFrameBytes = starFrame = 0;
        target = null;
        uniforms.end();
    }

    void reset() {
        end();
        uniforms.reset(owner);
        if (vbo != 0) {
            owner.retire(Kind.VERTEX_ARRAY, basicVao);
            owner.retire(Kind.VERTEX_ARRAY, builtinVao);
            owner.retire(Kind.VERTEX_ARRAY, starVao);
            owner.retire(Kind.BUFFER, vbo);
            owner.retire(Kind.BUFFER, ebo);
        }
        basicVao = builtinVao = starVao = vbo = ebo = 0;
        for (int i = 0; i < samplers.length; i++) {
            if (samplers[i] != 0)
                owner.retire(Kind.SAMPLER, samplers[i]);
            samplers[i] = 0;
        }
    }
}
