package com.elfmcys.ysm.client.renderer.effects.gl;

import com.elfmcys.ysm.client.GlOwner;
import com.elfmcys.ysm.client.GlOwner.Kind;
import static org.lwjgl.opengl.GL41C.*;

import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.natives.NativeShaderValidator.Program;
import com.elfmcys.ysm.natives.NativeShaderValidator.Sources;
import com.elfmcys.ysm.natives.NativeShaderValidator.Stage;
import com.elfmcys.ysm.natives.NativeShaderValidator.Variant;
import org.lwjgl.opengl.ARBParallelShaderCompile;
import org.lwjgl.system.MemoryStack;

/** Owns every object from the first allocation until transfer to the program cache, including failed links. */
final class GlProgramLink implements AutoCloseable {
    static boolean parallelSupported() {
        int count = glGetInteger(GL_NUM_EXTENSIONS);
        for (int i = 0; i < count; i++) {
            String extension = glGetStringi(GL_EXTENSIONS, i);
            if ("GL_ARB_parallel_shader_compile".equals(extension)
                || "GL_KHR_parallel_shader_compile".equals(extension))
                return true;
        }
        return false;
    }

    private final GlOwner owner = GlOwner.require();
    private int program;
    private int vertex;
    private int fragment;

    void start(Sources sources) {
        program = glCreateProgram();
        if (program == 0)
            throw new IllegalStateException("Cannot allocate GL program");
        vertex = compile(GL_VERTEX_SHADER, sources.vertex());
        fragment = compile(GL_FRAGMENT_SHADER, sources.fragment());
        glLinkProgram(program);
    }

    private int compile(int type, byte[] source) {
        int shader = glCreateShader(type);
        if (shader == 0)
            throw new IllegalStateException("Cannot allocate GL shader");
        try {
            try (var bytes = NativeBuffer.allocate(source.length); var stack = MemoryStack.stackPush()) {
                var stage = bytes.nio().put(source).flip();
                glShaderSource(shader, stack.pointers(stage), stack.ints(source.length));
            }
            glCompileShader(shader);
            glAttachShader(program, shader);
            return shader;
        } catch (RuntimeException | Error e) {
            owner.retire(Kind.SHADER, shader);
            throw e;
        }
    }

    boolean complete() {
        // The KHR and ARB completion tokens have the same value. Even the log length may block before completion.
        int status = ARBParallelShaderCompile.GL_COMPLETION_STATUS_ARB;
        return glGetProgrami(program, status) != GL_FALSE && glGetShaderi(vertex, status) != GL_FALSE
            && glGetShaderi(fragment, status) != GL_FALSE;
    }

    ShaderProgramManager.Linked finish(Program descriptor) {
        if (glGetProgrami(program, GL_LINK_STATUS) == GL_FALSE) {
            if (glGetShaderi(vertex, GL_COMPILE_STATUS) == GL_FALSE)
                throw new Rejected(Stage.VERTEX, glGetShaderInfoLog(vertex));
            if (glGetShaderi(fragment, GL_COMPILE_STATUS) == GL_FALSE)
                throw new Rejected(Stage.FRAGMENT, glGetShaderInfoLog(fragment));
            throw new Rejected(Stage.PROGRAM, glGetProgramInfoLog(program));
        }
        int frame = 0;
        int parameters = 0;
        for (var block : descriptor.blocks) {
            int index = glGetUniformBlockIndex(program, block.name());
            if (index == GL_INVALID_INDEX)
                continue;
            glUniformBlockBinding(program, index, block.slot());
            int bytes = Math.max(block.bytes(), glGetActiveUniformBlocki(program, index, GL_UNIFORM_BLOCK_DATA_SIZE));
            if (block.slot() == 0)
                frame = bytes;
            else
                parameters = bytes;
        }
        for (var field : descriptor.packedFields()) {
            int index = glGetUniformIndices(program, field.name());
            if (index != GL_INVALID_INDEX && glGetActiveUniformsi(program, index, GL_UNIFORM_OFFSET) != field.offset())
                throw new Rejected(Stage.PROGRAM, "Unsupported std140 layout for " + field.name());
        }
        int sampledUnits = 0;
        boolean samplesBase = false;
        for (var sampler : descriptor.samplers) {
            int location = glGetUniformLocation(program, sampler.name());
            if (location >= 0) {
                glProgramUniform1i(program, location, sampler.unit());
                sampledUnits |= 1 << sampler.unit();
                samplesBase |= sampler.name().equals("ysm_priv_baseTex");
            }
        }
        var locations = new int[descriptor.uniforms.size()];
        for (int i = 0; i < locations.length; i++)
            locations[i] = glGetUniformLocation(program, descriptor.uniforms.get(i).name());
        switch (descriptor.variant) {
            case FRESNEL, FRESNEL_DUAL, FRESNEL_SHELL, FRESNEL_SHELL_DUAL, MATCAP, NOISE, NOISE_DUAL ->
                verifySurface(descriptor.variant, frame, parameters, sampledUnits, locations);
            case STAR, STAR_DUAL -> verifyStar(descriptor.variant, frame, sampledUnits);
            case CONTOUR_SOURCE, CONTOUR_COMPOSITE ->
                verifyContour(descriptor.variant, frame, parameters, sampledUnits, locations);
        }
        var result = new ShaderProgramManager.Linked(owner, program, frame, parameters, sampledUnits, samplesBase,
            descriptor.temp2Unit, locations);
        glDetachShader(program, vertex);
        glDetachShader(program, fragment);
        program = 0;
        return result;
    }

    private void verifySurface(Variant variant, int frame, int parameters, int sampledUnits, int[] locations) {
        boolean shell = variant == Variant.FRESNEL_SHELL || variant == Variant.FRESNEL_SHELL_DUAL;
        boolean detail = variant == Variant.MATCAP || variant == Variant.NOISE || variant == Variant.NOISE_DUAL;
        boolean dual =
            variant == Variant.FRESNEL_DUAL || variant == Variant.FRESNEL_SHELL_DUAL || variant == Variant.NOISE_DUAL;
        int expectedUnits = (shell ? 0 : 1) | (detail ? 1 << 3 : 0);
        if (frame == 0 || parameters == 0 || sampledUnits != expectedUnits
            || (!shell && (locations[0] < 0 || locations[1] < 0)) || glGetFragDataLocation(program, "direct") != 0
            || glGetFragDataLocation(program, "light") != (dual ? 1 : -1))
            throw new Rejected(Stage.PROGRAM, "Incomplete surface interface for " + variant);
        verifyOffset("colorIntensity", 0);
        // MatCap only reads intensity. A linker may remove the unused second vector.
        if (variant != Variant.MATCAP)
            verifyOffset("controls", 16);
    }

    private void verifyContour(Variant variant, int frame, int parameters, int units, int[] locations) {
        boolean source = variant == Variant.CONTOUR_SOURCE;
        if (source != (frame > 0) || parameters < (source ? 1024 : 8192) || units != (source ? 1 : 12)
            || locations[0] < 0 || locations[1] < 0
            || glGetFragDataLocation(program, source ? "ysm_out_groupId" : "result") != 0)
            throw new Rejected(Stage.PROGRAM, "Incomplete contour interface for " + variant);
        verifyArray(source ? "tags[0]" : "tint[0]", 0);
        if (!source)
            verifyArray("style[0]", 4096);
    }

    private void verifyArray(String name, int offset) {
        verifyOffset(name, offset);
        int index = glGetUniformIndices(program, name);
        if (glGetActiveUniformsi(program, index, GL_UNIFORM_ARRAY_STRIDE) != 16)
            throw new Rejected(Stage.PROGRAM, "Unsupported std140 array stride for " + name);
    }

    private void verifyStar(Variant variant, int frame, int sampledUnits) {
        if (frame == 0 || sampledUnits != (1 << 2) || glGetAttribLocation(program, "anchor") != 0
            || glGetAttribLocation(program, "stripe") != 1 || glGetAttribLocation(program, "gain") != 2
            || glGetFragDataLocation(program, "direct") != 0
            || glGetFragDataLocation(program, "light") != (variant == Variant.STAR_DUAL ? 1 : -1))
            throw new Rejected(Stage.PROGRAM, "Incomplete star interface for " + variant);
        verifyOffset("u_fogColor", 400);
        verifyOffset("u_fogStartEnd", 440);
    }

    private void verifyOffset(String name, int offset) {
        int index = glGetUniformIndices(program, name);
        if (index == GL_INVALID_INDEX || glGetActiveUniformsi(program, index, GL_UNIFORM_OFFSET) != offset)
            throw new Rejected(Stage.PROGRAM, "Unsupported std140 layout for " + name);
    }

    @Override
    public void close() {
        if (vertex != 0)
            owner.retire(Kind.SHADER, vertex);
        if (fragment != 0)
            owner.retire(Kind.SHADER, fragment);
        if (program != 0)
            owner.retire(Kind.PROGRAM, program);
    }

    static final class Rejected extends RuntimeException {
        final Stage stage;

        Rejected(Stage stage, String message) {
            super(message);
            this.stage = stage;
        }
    }
}
