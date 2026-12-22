package com.elfmcys.ysm.format.schema.model.effects;

import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsBindPose;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.natives.NativeShaderValidator;
import com.elfmcys.ysm.natives.NativeShaderValidator.Inputs;
import com.elfmcys.ysm.natives.NativeShaderValidator.Request;
import com.elfmcys.ysm.natives.NativeShaderValidator.Snippet;
import com.elfmcys.ysm.natives.NativeShaderValidator.Texture;
import com.elfmcys.ysm.natives.NativeShaderValidator.Variant;
import com.elfmcys.ysm.natives.render.GeometryBakeOptions.EffectBone;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BuiltinStarSpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectBlend;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectColorSpace;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectCullMode;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectDefinitionProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectFilter;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectParameterProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectParameterType;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectPhase;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectRoute;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectStarShape;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectTextureProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectWrap;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ShaderEntry;
import com.elfmcys.ysm.proto.mixel.asset.model.data.TempResolution;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetProto;
import com.elfmcys.ysm.util.ProtoBytes;
import dev.semaweave.program.ProgramStructuralException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.OptionalInt;
import org.jetbrains.annotations.Nullable;
import us.hebi.quickbuf.ProtoSource;

/**
 * Skin-independent target admission. Geometry and per-entry indices use main's baked preorder. The caller supplies the
 * actual skin and owns image validation. No completed shader text or driver state is retained here.
 */
public record EffectPlan(List<EffectBone> bones, List<Entry> entries, List<Integer> starBones) {

    public static final int MAX_STAR_POINTS = 32;

    public static final EffectPlan EMPTY = new EffectPlan(List.of(), List.of(), List.of());

    public record Layout(int parameterBytes, List<Integer> offsets) {
        private static final Layout EMPTY = new Layout(0, List.of());
    }

    public record Entry(EffectDefinitionProto definition, List<Integer> boneSlots, List<Pass> passes,
        @Nullable EffectPreset preset) {
        public List<EffectParameterProto> parameters() {
            return EffectPlan.parameters(definition);
        }

        public Layout layout() {
            if (preset != null)
                return preset.kind().layout;
            if (passes.isEmpty())
                return Layout.EMPTY;
            var prepared = passes.get(0).prepared();
            return new Layout(prepared.parameterBytes(), prepared.offsets());
        }
    }

    /**
     * Each reference retains its own position and paths even if the program is shared. A TEMP writes the next image
     * after the visible prefix. Resolution is the resolved output size, independent of the sampled images.
     */
    public record Pass(String effect, Variant role, int visibleTemps, TempResolution resolution,
        @Nullable String vertexPath, String fragmentPath, NativeShaderValidator.Prepared prepared) {
    }

    public static List<EffectParameterProto> parameters(EffectDefinitionProto effect) {
        return switch (effect.bodyCase()) {
            case GEOMETRY -> effect.geometry().parameters();
            case SCREEN -> effect.screen().parameters();
            case FRESNEL -> effect.fresnel().parameters();
            case MATCAP -> effect.matcap().parameters();
            case DISSOLVE -> effect.dissolve().parameters();
            case STAR -> effect.star().parameters();
            case CONTOUR -> effect.contour().parameters();
            case DISTORTION, NONE -> List.of();
        };
    }

    public static void validate(RenderTargetProto target, ModelDataProto definition) throws IOException {
        admit(target, definition, null, false);
    }

    public static EffectPlan prepare(RenderTargetProto target, ModelDataProto definition) throws IOException {
        return admit(target, definition, null, true);
    }

    public static EffectPlan admit(RenderTargetProto target, ModelDataProto definition,
        @Nullable PhysicsBindPose existing, boolean prepare) throws IOException {
        if (!definition.hasEffects())
            return EMPTY;
        try {
            if (existing == null) {
                var main = definition.geoModels().get("main");
                require(main != null, "Effects require main geometry");
                existing = PhysicsBindPose.from(GeoModelProto.parseFrom(ProtoSource.newInstance(main)));
            }
            return new Admission(target, definition.effectsUnsafe(), existing).build(prepare);
        } catch (IllegalArgumentException | IOException error) {
            throw AssetLoadException.content("Invalid effects for " + target.targetId() + ": " + error.getMessage(),
                error);
        }
    }

    private static void require(boolean valid, String message) {
        if (!valid)
            throw new IllegalArgumentException(message);
    }

    private static final class Admission {
        private record Selection(EffectDefinitionProto effect, List<Integer> bones, @Nullable EffectPreset preset,
            int first, int end) {
        }

        private record PendingPass(Request request, TempResolution resolution) {
            Pass bind(NativeShaderValidator.Prepared prepared) {
                return new Pass(request.effect(), request.maximal(), request.inputs().visibleTemps(), resolution,
                    request.sourcePath(1), request.sourcePath(2), prepared);
            }
        }

        private final RenderTargetProto target;
        private final EffectsModelProto model;
        private final HashMap<String, Integer> slots = new HashMap<>();
        private final PhysicsBindPose pose;
        private final List<Integer> order;
        private final List<Integer> starBones;
        private final boolean[] targeted;
        private final Snippet[] snippets;
        private final ArrayList<PendingPass> pending = new ArrayList<>();

        Admission(RenderTargetProto target, EffectsModelProto model, PhysicsBindPose pose) {
            this.target = target;
            this.model = model;
            this.pose = pose;
            order = pose.preorder();
            for (int slot = 0; slot < order.size(); slot++)
                slots.put(pose.bone(order.get(slot)).name(), slot);
            starBones = collectStarBones();
            targeted = new boolean[order.size()];
            require(model.shaderSnippets().size() <= 32, "More than 32 shader entries");
            snippets = new Snippet[model.shaderSnippets().size()];
        }

        private List<Integer> collectStarBones() {
            ArrayList<Integer> indices = null;
            for (var effect : model.effects()) {
                if (!effect.hasStar())
                    continue;
                if (indices == null)
                    indices = new ArrayList<>();
                var points = effect.star().points();
                require(!points.isEmpty() && points.size() <= MAX_STAR_POINTS - indices.size(),
                    effect.name() + ": expected star points within target limit of " + MAX_STAR_POINTS);
                for (var point : points) {
                    require(point.hasBone(), "Missing star bone");
                    indices.add(slot(point.boneUnsafe()));
                }
            }
            return indices == null ? List.of() : indices.stream().distinct().sorted().toList();
        }

        private EffectPreset.Star bindStar(BuiltinStarSpecProto spec) {
            var shape = spec.shape().orElse(EffectStarShape.CROSS);
            require(shape != EffectStarShape.UNRECOGNIZED, "Unknown star shape");
            var points = new ArrayList<EffectPreset.Point>();
            for (var point : spec.points()) {
                int bone = slot(point.boneUnsafe());
                var pivot = pose.bone(order.get(bone)).geometryPivotPixels();
                var offset = point.offset();
                require(offset.isEmpty() || offset.size() == 3, "Invalid star offset size");
                double x = pivot.x(), y = pivot.y(), z = pivot.z();
                if (!offset.isEmpty()) {
                    // GeoBuilder already mirrored the pivot. The wire offset still uses editor axes.
                    x -= offset.getFloat(0);
                    y += offset.getFloat(1);
                    z += offset.getFloat(2);
                    require(Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z), "Non-finite star offset");
                }
                points.add(new EffectPreset.Point(bone, (float)(x / 16), (float)(y / 16), (float)(z / 16),
                    starBones.indexOf(bone)));
            }
            return new EffectPreset.Star(List.copyOf(points), shape == EffectStarShape.CROSS);
        }

        EffectPlan build(boolean prepare) throws IOException {
            var hidden = new boolean[order.size()];
            for (var name : model.hideBaseBones())
                hidden[slot(name)] = true;
            var groups = new int[order.size()];
            for (var group : model.boneGroups()) {
                require(group.hasBone(), "Missing grouped bone");
                int slot = slot(group.boneUnsafe());
                int id = group.groupId().orElse(0);
                require(id >= 1 && id <= 255 && (groups[slot] == 0 || groups[slot] == id),
                    "Invalid or conflicting group ID");
                groups[slot] = id;
            }

            var names = new HashSet<String>();
            var selections = new ArrayList<Selection>();
            for (var effect : model.effects()) {
                require(!effect.name().isEmpty() && names.add(effect.name()), "Missing or duplicate effect name");
                try {
                    if (effect.hasActive())
                        program(effect.activeUnsafe());
                    int first = pending.size();
                    var preset = EffectPreset.resolve(effect, name -> hidden[slot(name)], this::bindStar);
                    var bones = check(effect, preset);
                    selections.add(new Selection(effect, bones, preset, first, pending.size()));
                } catch (IllegalArgumentException | IOException error) {
                    throw new IOException(effect.name() + ": " + error.getMessage(), error);
                }
            }
            for (var snippet : snippets)
                require(snippet != null, "Unreferenced shader entry");
            var requests = pending.stream().map(PendingPass::request).toList();
            if (!prepare) {
                NativeShaderValidator.validateOnly(requests);
                return EMPTY;
            }
            var results = NativeShaderValidator.prepare(requests);
            var bones = new ArrayList<EffectBone>();
            for (int i = 0; i < order.size(); i++) {
                int group = groups[i] == 0 && !hidden[i] ? 1 : groups[i];
                bones.add(new EffectBone(order.get(i), group, hidden[i], targeted[i]));
            }
            var entries = new ArrayList<Entry>();
            for (var selection : selections) {
                var passes = new ArrayList<Pass>(selection.end - selection.first);
                for (int i = selection.first; i < selection.end; i++)
                    passes.add(pending.get(i).bind(results.get(i)));
                entries.add(new Entry(selection.effect, selection.bones, List.copyOf(passes), selection.preset));
            }
            return new EffectPlan(List.copyOf(bones), List.copyOf(entries), starBones);
        }

        private int slot(String name) {
            var slot = slots.get(name);
            require(slot != null, "Unknown main bone: " + name);
            return slot;
        }

        private List<Integer> select(List<String> names) {
            require(!names.isEmpty(), "Missing geometry bones");
            var result = new ArrayList<Integer>();
            for (var name : names) {
                int slot = slot(name);
                targeted[slot] = true;
                result.add(slot);
            }
            return List.copyOf(result);
        }

        private List<Integer> check(EffectDefinitionProto effect, @Nullable EffectPreset preset) throws IOException {
            if (preset != null) {
                if (preset.textureKey() != null)
                    texture(preset.textureKey());
                for (var parameter : parameters(effect))
                    validateParameter(parameter);
                return preset.star() != null || preset.contour() != null ? List.of() : select(preset.bones());
            }
            if (effect.hasDistortion()) {
                var spec = effect.distortion();
                float scale = spec.effectScale().orElse(-1f);
                require(Float.isFinite(scale) && scale >= 0 && spec.cullModeUnsafe() != EffectCullMode.UNRECOGNIZED,
                    "Invalid distortion scale or culling");
                texture(spec.flowTextureKey());
                return select(spec.bones());
            }
            var parameters = new ArrayList<NativeShaderValidator.Parameter>();
            var names = new HashSet<String>();
            for (var parameter : parameters(effect)) {
                require(names.add(parameter.name()), "Duplicate parameter");
                var type = validateParameter(parameter);
                parameters.add(new NativeShaderValidator.Parameter(NativeShaderValidator.Type.valueOf(type.name()),
                    parameter.name()));
            }
            if (effect.hasGeometry()) {
                var spec = effect.geometry();
                var blend = spec.blend().orElse(EffectBlend.ALPHA);
                require(blend != EffectBlend.UNRECOGNIZED && spec.cullModeUnsafe() != EffectCullMode.UNRECOGNIZED,
                    "Invalid blend or culling");
                boolean weighted = blend == EffectBlend.WEIGHTED_OIT;
                var variant = switch (spec.route().orElse(EffectRoute.UNRECOGNIZED)) {
                    case OVERLAY -> weighted ? Variant.WBOIT_2ATT : Variant.DIRECT_OVERLAY;
                    case EMISSION -> {
                        require(!weighted, "Pure emission cannot use weighted transparency");
                        yield Variant.DIRECT_EMISSION;
                    }
                    case OVERLAY_AND_EMISSION -> weighted ? Variant.WBOIT_3ATT : Variant.DIRECT_DUAL;
                    default -> throw new IllegalArgumentException("Invalid geometry route");
                };
                var inputs = new Inputs(spec.usesSceneColor(), spec.usesDepth(), false, 0, textures(spec.textures()),
                    parameters);
                var request = new Request(target.targetId(), effect.name(), variant, inputs,
                    spec.hasVertex() ? snippet(spec.vertex(), ShaderEntry.VERTEX) : null,
                    snippet(spec.fragment(), ShaderEntry.FRAGMENT));
                pending.add(new PendingPass(request, TempResolution.FULL));
                return select(spec.bones());
            }
            require(effect.hasScreen() && target.kind() == RenderTargetKind.PLAYER,
                "Missing body or non-player screen effect");
            var spec = effect.screen();
            require(!spec.hasTemp2() || spec.hasTemp(), "temp2 requires temp");
            require(!spec.hasResolution() || spec.hasTemp(), "resolution requires temp");
            require(!spec.hasResolution2() || spec.hasTemp2(), "resolution2 requires temp2");
            require(spec.resolutionUnsafe() != TempResolution.UNRECOGNIZED, "Unknown resolution");
            require(spec.resolution2Unsafe() != TempResolution.UNRECOGNIZED, "Unknown resolution2");
            var first = spec.resolution().orElse(TempResolution.FULL);
            var second = spec.resolution2().orElse(first);
            require(!spec.hasTemp2() || (first != TempResolution.FULL && second != TempResolution.FULL),
                "Both temporary images must be HALF or QUARTER");
            var textures = textures(spec.textures());
            int start = pending.size();
            if (spec.hasTemp()) {
                screenPass(effect, textures, parameters, start, spec.temp(), Variant.TEMP, first);
                if (spec.hasTemp2())
                    screenPass(effect, textures, parameters, start, spec.temp2(), Variant.TEMP, second);
            }
            screenPass(effect, textures, parameters, start, spec.composite(), Variant.COMPOSITE, TempResolution.FULL);
            return List.of();
        }

        private void screenPass(EffectDefinitionProto effect, List<Texture> textures,
            List<NativeShaderValidator.Parameter> parameters, int start, OptionalInt reference, Variant role,
            TempResolution resolution) throws IOException {
            var spec = effect.screen();
            int visible = pending.size() - start;
            var inputs = new Inputs(true, spec.usesDepth(), spec.usesPlayerMask(), visible, textures, parameters);
            var entry = role == Variant.TEMP ? ShaderEntry.TEMP : ShaderEntry.COMPOSITE;
            final Snippet source;
            try {
                source = snippet(reference, entry);
            } catch (IllegalArgumentException | IOException error) {
                String label = role == Variant.TEMP ? "TEMP" + (visible + 1) : role.name();
                throw new IOException(label + ": " + error.getMessage(), error);
            }
            var request = new Request(target.targetId(), effect.name(), role, inputs, null, source);
            pending.add(new PendingPass(request, resolution));
        }

        private Snippet snippet(OptionalInt reference, ShaderEntry entry) throws IOException {
            int index = reference.orElse(-1);
            require(index >= 0 && index < snippets.length, "Invalid shader index for " + entry);
            var source = model.shaderSnippets().get(index);
            require(source.entryUnsafe() == entry, "Wrong shader entry: " + source.path());
            if (snippets[index] == null) {
                String path = new ModelPath(source.path().replace('\\', '/')).value();
                require(source.source().remaining() <= 65536, "Shader exceeds 64 KiB: " + path);
                StandardCharsets.UTF_8.newDecoder().decode(source.source().duplicate());
                snippets[index] = new Snippet(path, ProtoBytes.copy(source.source()));
            }
            return snippets[index];
        }

        private void texture(String key) {
            require(!key.isEmpty() && target.effectTextures().containsKey(key), "Unknown effect texture: " + key);
        }

        private List<Texture> textures(List<EffectTextureProto> declarations) {
            var slots = new Texture[] {Texture.ABSENT, Texture.ABSENT, Texture.ABSENT, Texture.ABSENT};
            for (var item : declarations) {
                texture(item.key());
                int slot = item.slot().orElse(-1);
                require(slot >= 0 && slot < slots.length && slots[slot] == Texture.ABSENT, "Invalid texture slot");
                require(item.hasWrap() && item.wrapUnsafe() != EffectWrap.UNRECOGNIZED && item.hasFilter()
                    && item.filterUnsafe() != EffectFilter.UNRECOGNIZED, "Invalid texture sampler");
                slots[slot] = switch (item.colorSpace().orElse(EffectColorSpace.UNRECOGNIZED)) {
                    case COLOR -> Texture.COLOR;
                    case DATA -> Texture.DATA;
                    default -> throw new IllegalArgumentException("Invalid texture color space");
                };
            }
            return List.of(slots);
        }

        private static EffectParameterType validateParameter(EffectParameterProto field) throws IOException {
            var type = field.type().orElse(EffectParameterType.UNRECOGNIZED);
            var phase = field.phase().orElse(EffectPhase.CONSTANT);
            require(phase != EffectPhase.UNRECOGNIZED && type != EffectParameterType.UNRECOGNIZED,
                "Unknown parameter type or phase");
            int size = switch (type) {
                case VEC2 -> 2;
                case VEC3 -> 3;
                case VEC4 -> 4;
                default -> 1;
            };
            var values = field.floatDefault();
            require((!field.hasBoolDefault() || type == EffectParameterType.BOOL)
                && (!field.hasIntDefault() || type == EffectParameterType.INT)
                && (values.isEmpty()
                    || (type != EffectParameterType.INT && type != EffectParameterType.BOOL && values.size() == size)),
                "Invalid default: " + field.name());
            for (int i = 0; i < values.size(); i++)
                require(Float.isFinite(values.getFloat(i)), "Non-finite default: " + field.name());
            require(field.programs().size() == (phase == EffectPhase.CONSTANT ? 0 : size),
                "Invalid component count: " + field.name());
            for (var source : field.programs())
                program(source);
            return type;
        }

        private static void program(ProgramProto program) throws IOException {
            require(program.format() == 1 && program.hasBytecode(), "Expected Portable Program v1");
            try {
                EncodedProgramMapper.fromProto(program);
            } catch (ProgramStructuralException invalid) {
                throw new IOException("Invalid effect program", invalid);
            }
        }
    }
}
