package com.elfmcys.ysm.natives;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Headless, synchronous validation of a target closure. The caller owns resource checks, including the snippet quota,
 * image bindings and paths. Pass one request per declared pass, even for disabled routes. Prepared programs are
 * immutable and portable across threads. No GL context or native handle is retained.
 */
public final class NativeShaderValidator {
    private NativeShaderValidator() {}

    // Ordinals are the private JNI contract with shader/templates.h.
    public enum Variant {
        DIRECT_OVERLAY, DIRECT_EMISSION, DIRECT_DUAL, WBOIT_2ATT, WBOIT_3ATT, TEMP, COMPOSITE, BLOOM_BASE,
        BLOOM_EMISSIVE, BLOOM_FIRST, BLOOM_DOWN, BLOOM_UP, BLOOM_RESOLVE, WBOIT_RESOLVE, DISTORTION, PLAYER_MASK, UBER,
        FRESNEL, FRESNEL_DUAL, FRESNEL_SHELL, FRESNEL_SHELL_DUAL, MATCAP, NOISE, NOISE_DUAL, STAR, STAR_DUAL,
        CONTOUR_SOURCE, CONTOUR_COMPOSITE
    }

    public enum Texture {
        ABSENT, COLOR, DATA
    }

    public enum Type {
        FLOAT, VEC2, VEC3, VEC4, INT, BOOL
    }

    public enum UniformType {
        FLOAT, VEC2, BOOL, IVEC4, IVEC2, UINT_ARRAY_18
    }

    public enum Stage {
        PROGRAM, VERTEX, FRAGMENT
    }

    public record Parameter(Type type, String name) {
    }

    public record Inputs(boolean sceneColor, boolean depth, boolean playerMask, int visibleTemps,
        List<Texture> textures, List<Parameter> parameters) {
        public Inputs {
            if (visibleTemps < 0 || visibleTemps > 2)
                throw new IllegalArgumentException("Invalid number of visible temporary images");
            textures = List.copyOf(textures);
            parameters = List.copyOf(parameters);
            if (textures.size() > 4)
                throw new IllegalArgumentException("At most four shader texture slots");
        }

        public static final Inputs EMPTY = new Inputs(false, false, false, 0, List.of(), List.of());
    }

    private static final class Content {
        static final Content EMPTY = new Content(new byte[0]);
        final byte[] bytes;
        final int hash;

        Content(byte[] owned) {
            bytes = owned;
            hash = Arrays.hashCode(bytes);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Content c && Arrays.equals(bytes, c.bytes);
        }
    }

    /** Reuse a snippet object for every reference to the same source. */
    public static final class Snippet {
        private final String path;
        private final Content content;

        public Snippet(String path, byte[] source) {
            this.path = Objects.requireNonNull(path);
            content = new Content(source.clone());
        }

        public String path() {
            return path;
        }
    }

    /**
     * The maximal output is determined by the declaration. Only geometry may supply a vertex hook. Numeric source IDs 1
     * and 2 map to this reference's vertex and fragment, including on driver errors.
     */
    public record Request(String target, String effect, Variant maximal, Inputs inputs, Snippet vertex,
        Snippet fragment) {
        public Request {
            Objects.requireNonNull(fragment);
            if (maximal.compareTo(Variant.COMPOSITE) > 0)
                throw new IllegalArgumentException("Use builtin() for engine programs");
        }

        public String passName() {
            return maximal == Variant.TEMP ? "TEMP" + (inputs.visibleTemps + 1) : maximal.name();
        }

        public String sourcePath(int id) {
            if (id == 1 && vertex != null)
                return vertex.path;
            return id == 2 ? fragment.path : null;
        }
    }

    public static final class Rejected extends IllegalArgumentException {
        public final Request request;
        public final Stage stage;
        public final int line;

        private Rejected(Request request, Stage stage, int line, String detail) {
            super(request.target + "/" + request.effect + " " + request.passName() + " " + stage
                + (line > 0 ? " " + request.sourcePath(stage.ordinal()) + ":" + line : "") + " " + detail);
            this.request = request;
            this.stage = stage;
            this.line = line;
        }
    }

    public record Block(String name, int slot, int bytes) {
    }

    public record Sampler(String name, int unit, boolean unsignedInteger) {
    }

    public record Uniform(String name, UniformType type) {
    }

    public static final int TEMPLATE_VERSION = 5;
    public static final long BUILTIN_PREPARATION_BYTES = 128L * 1024;

    /** Both arrays belong to the same admitted program. Never modify either after transfer. */
    public record Sources(byte[] vertex, byte[] fragment) {
    }

    /** Scalar packing after vec3 is checked against the driver before any upload. */
    public record PackedField(String name, int offset) {
    }

    private record Effective(int flags, byte[] params, Content vertex, Content fragment, List<PackedField> packed) {
    }

    public static final class Program {
        private final Effective effective;
        private final byte[] hash;
        public final int templateVersion;
        public final Variant variant;
        public final int vertexBytes;
        public final int fragmentBytes;
        public final String digest;
        public final List<Block> blocks;
        public final List<Sampler> samplers;
        public final List<Uniform> uniforms;
        /** One past the highest declared unit. Link-time optimization does not relax the device requirement. */
        public final int requiredTextureUnits;
        /** The second temporary image occupies a free unit, or -1 when absent. */
        public final int temp2Unit;

        public List<PackedField> packedFields() {
            return effective.packed;
        }

        private Program(ByteBuffer data, int version, Effective effective) {
            this.effective = effective;
            templateVersion = version;
            variant = Variant.values()[data.getInt()];
            hash = new byte[32];
            data.get(hash);
            vertexBytes = data.getInt();
            fragmentBytes = data.getInt();
            digest = HexFormat.of().formatHex(hash);
            blocks = list(data, () -> new Block(text(data), data.getInt(), data.getInt()));
            samplers = list(data, () -> new Sampler(text(data), data.getInt(), data.getInt() != 0));
            int units = 0;
            int second = -1;
            for (var sampler : samplers) {
                units = Math.max(units, sampler.unit + 1);
                if (sampler.name.equals("ysm_priv_temp2Tex"))
                    second = sampler.unit;
            }
            requiredTextureUnits = units;
            temp2Unit = second;
            uniforms = list(data, () -> new Uniform(text(data), UniformType.values()[data.getInt()]));
        }

        /** Peak payload reservation before dispatch. Assembly and the single-stage GL copy run at separate times. */
        public long preparationBytes() {
            // JNI copies snippets once. Parameter names also enter the native interface. Reserve room for
            // growing template strings alongside the exact Java stages and bounded digest scratch.
            return 16384L + effective.vertex.bytes.length + effective.fragment.bytes.length
                + 2L * effective.params.length + 4L * (vertexBytes + (long)fragmentBytes);
        }

        /** Call on a worker only after exhausting eligible regional sources. */
        public Sources assembleVariant() {
            byte[] vertex = new byte[vertexBytes];
            byte[] fragment = new byte[fragmentBytes];
            if (!nAssemble((byte)variant.ordinal(), effective.flags, effective.params, effective.vertex.bytes,
                effective.fragment.bytes, hash, vertex, fragment))
                throw new IllegalStateException("Native shader assembly failed");
            return new Sources(vertex, fragment);
        }
    }

    public record Prepared(int parameterBytes, List<Integer> offsets, List<Program> programs) {
        public Program program(Variant output) {
            for (var program : programs)
                if (program.variant == output)
                    return program;
            throw new IllegalArgumentException("Unreachable shader output " + output);
        }
    }

    private record Key(Variant variant, Inputs inputs, Content vertex, Content fragment, boolean vertexOffset) {
        int flags() {
            // Bits 5 through 19 already encode textures and the resolved hook signature.
            int value = (vertexOffset ? 1 : 0) | (inputs.sceneColor ? 2 : 0) | (inputs.depth ? 4 : 0)
                | (inputs.playerMask ? 8 : 0) | (inputs.visibleTemps >= 1 ? 16 : 0)
                | (inputs.visibleTemps == 2 ? 1 << 20 : 0);
            for (int i = 0; i < inputs.textures.size(); i++)
                value |= inputs.textures.get(i).ordinal() << (5 + 2 * i);
            return value;
        }
    }

    /** A successful server or export request returns no shader bytes or descriptors. */
    public static void validateOnly(List<Request> requests) {
        validate(requests, true);
    }

    /** Results preserve reference order. Only successful equivalent interfaces share prepared state. */
    public static List<Prepared> prepare(List<Request> requests) {
        return validate(requests, false);
    }

    public static Program builtin(Variant output) {
        if (output.compareTo(Variant.COMPOSITE) <= 0)
            throw new IllegalArgumentException("Author pass requires validation");
        return run(new Key(output, Inputs.EMPTY, Content.EMPTY, Content.EMPTY, false), null, false, Map.of())
            .program(output);
    }

    private static List<Prepared> validate(List<Request> requests, boolean validateOnly) {
        var results = new ArrayList<Prepared>();
        var validated = new HashMap<Key, Prepared>();
        var expansions = new HashMap<Content, Content>();
        for (var request : requests) {
            var key = new Key(request.maximal, request.inputs,
                request.vertex == null ? Content.EMPTY : request.vertex.content, request.fragment.content,
                request.vertex != null);
            var prepared = validated.computeIfAbsent(key, k -> run(k, request, validateOnly, expansions));
            if (!validateOnly)
                results.add(prepared);
        }
        return List.copyOf(results);
    }

    private static Prepared run(Key key, Request request, boolean validateOnly, Map<Content, Content> expansions) {
        var params = new ByteArrayOutputStream();
        for (var parameter : key.inputs.parameters) {
            if (parameter.name.indexOf('\0') >= 0)
                throw new Rejected(request, Stage.PROGRAM, 0, "Invalid parameter name");
            params.write(parameter.type.ordinal());
            params.writeBytes(parameter.name.getBytes(StandardCharsets.UTF_8));
            params.write(0);
        }
        var layout = params.toByteArray();
        var data = reply(nPrepare((byte)key.variant.ordinal(), key.flags(), layout, key.vertex.bytes,
            key.fragment.bytes, validateOnly));
        if (validateOnly && !data.hasRemaining())
            return VALID;
        int error = data.getInt();
        if (error != 0)
            throw new Rejected(request, Stage.values()[error - 1], data.getInt(), text(data));
        int version = data.getInt();
        if (version != TEMPLATE_VERSION)
            throw new IllegalStateException("Shader template version mismatch");
        int flags = key.flags() | data.getInt();
        var vertex = expanded(data, key.vertex, expansions);
        var fragment = expanded(data, key.fragment, expansions);
        int size = data.getInt();
        var offsets = new ArrayList<Integer>();
        var fields = key.inputs.parameters;
        var packed = new ArrayList<PackedField>();
        for (int i = 0; i < fields.size(); i++) {
            int offset = data.getInt();
            offsets.add(offset);
            if (i > 0 && fields.get(i - 1).type == Type.VEC3 && offset == offsets.get(i - 1) + 12) {
                packed.add(new PackedField(fields.get(i - 1).name, offset - 12));
                packed.add(new PackedField(fields.get(i).name, offset));
            }
        }
        var effective = new Effective(flags, layout, vertex, fragment, List.copyOf(packed));
        return new Prepared(size, List.copyOf(offsets), list(data, () -> new Program(data, version, effective)));
    }

    private static final Prepared VALID = new Prepared(0, List.of(), List.of());

    private static ByteBuffer reply(byte[] bytes) {
        if (bytes == null)
            throw new IllegalStateException("Native shader operation failed");
        return ByteBuffer.wrap(bytes);
    }

    private static <T> List<T> list(ByteBuffer data, Supplier<T> read) {
        int count = data.getInt();
        var values = new ArrayList<T>(count);
        for (int i = 0; i < count; i++)
            values.add(read.get());
        return List.copyOf(values);
    }

    private static Content expanded(ByteBuffer data, Content original, Map<Content, Content> expansions) {
        int size = data.getInt();
        if (size == 0)
            return original;
        var bytes = new byte[size];
        data.get(bytes);
        return expansions.computeIfAbsent(new Content(bytes), c -> c);
    }

    private static String text(ByteBuffer data) {
        int size = data.getInt();
        var value = new String(data.array(), data.position(), size, StandardCharsets.UTF_8);
        data.position(data.position() + size);
        return value;
    }

    private static native byte[] nPrepare(byte variant, int flags, byte[] params, byte[] vertex, byte[] fragment,
        boolean validateOnly);

    private static native boolean nAssemble(byte variant, int flags, byte[] params, byte[] vertex, byte[] fragment,
        byte[] expected, byte[] vertexOut, byte[] fragmentOut);
}
