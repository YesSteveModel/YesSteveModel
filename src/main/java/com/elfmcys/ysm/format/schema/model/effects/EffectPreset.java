package com.elfmcys.ysm.format.schema.model.effects;

import com.elfmcys.ysm.proto.mixel.asset.model.data.BuiltinContourSpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BuiltinStarSpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectContourStyle;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectCullMode;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectDefinitionProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectDissolveMode;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectParameterType;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import org.jetbrains.annotations.Nullable;

/** Material requirements are a union over the selected bones, independent of this frame's visibility. */
public record EffectPreset(Kind kind, List<String> bones, EffectCullMode cullMode, @Nullable String textureKey,
    boolean usesSkin, boolean usesShell, boolean bloomReachable, @Nullable Star star, @Nullable Contour contour) {

    /** Bone is the baked preorder index. Slot addresses the compact per-extract validity table. */
    public record Point(int bone, float x, float y, float z, int slot) {
    }

    public record Star(List<Point> points, boolean cross) {
    }

    /** Bit g names the original body group. Per-view style indices never enter the asset plan. */
    public static final class Contour {
        private final long[] groups = new long[4];

        private Contour(BuiltinContourSpecProto spec) {
            if (spec.groups().isEmpty()) {
                Arrays.fill(groups, -1L);
                groups[0] &= ~1L;
                return;
            }
            for (int group : spec.groups()) {
                if (group < 1 || group > 255 || selects(group))
                    throw new IllegalArgumentException("Invalid or duplicate contour group: " + group);
                groups[group >>> 6] |= 1L << group;
            }
        }

        public long word(int index) {
            return groups[index];
        }

        public boolean selects(int group) {
            return (groups[group >>> 6] & (1L << group)) != 0;
        }
    }

    public record Field(String name, EffectParameterType type, float fallback, float min, float max, int offset) {
        public float normalize(float value) {
            return this == ROTATION || this == DIRECTION ? value % 360f : Math.max(min, Math.min(max, value));
        }

        public int components() {
            return type == EffectParameterType.VEC3 ? 3 : 1;
        }
    }

    private static final Field COLOR = new Field("color", EffectParameterType.VEC3, 1, 0, 1, 0);
    private static final Field INTENSITY = new Field("intensity", EffectParameterType.FLOAT, 1, 0, 4, 12);
    private static final Field POWER = new Field("power", EffectParameterType.FLOAT, 3, 0.25f, 16, 16);
    private static final Field PROGRESS = new Field("progress", EffectParameterType.FLOAT, 0, 0, 1, 16);
    private static final Field EDGE_WIDTH = new Field("edge_width", EffectParameterType.FLOAT, 0.08f, 0, 1, 20);
    private static final Field BLOOM = new Field("bloom", EffectParameterType.FLOAT, 0, 0, 4, 24);

    private static final Field LENGTH = new Field("length", EffectParameterType.FLOAT, 60, 0, 128, 16);
    private static final Field WIDTH = new Field("width", EffectParameterType.FLOAT, 1, 0, 8, 20);
    private static final Field ROTATION =
        new Field("rotation", EffectParameterType.FLOAT, 0, -Float.MAX_VALUE, Float.MAX_VALUE, 28);
    private static final Field OPACITY = new Field("opacity", EffectParameterType.FLOAT, 1, 0, 1, 12);
    private static final Field DIRECTION =
        new Field("direction", EffectParameterType.FLOAT, -135, -Float.MAX_VALUE, Float.MAX_VALUE, 16);

    // Declaration order controls evaluation. Offsets address two vec4s and need not be monotonic.
    public enum Kind {
        FRESNEL(POWER, COLOR, INTENSITY, BLOOM), MATCAP(INTENSITY), SCAN(PROGRESS, EDGE_WIDTH, COLOR, INTENSITY, BLOOM),
        DISSOLVE(PROGRESS, EDGE_WIDTH, COLOR, INTENSITY, BLOOM), STAR(LENGTH, WIDTH, ROTATION, COLOR, INTENSITY, BLOOM),
        OUTLINE(COLOR, OPACITY), AURA(COLOR, OPACITY), RIM(COLOR, OPACITY, DIRECTION);

        private final List<Field> fields;
        final EffectPlan.Layout layout;

        Kind(Field... fields) {
            this.fields = List.of(fields);
            layout = new EffectPlan.Layout(32, this.fields.stream().map(Field::offset).toList());
        }

        public List<Field> fields() {
            return fields;
        }

        public static Kind dissolve(EffectDissolveMode mode) {
            return switch (mode) {
                case SCAN -> SCAN;
                case DISSOLVE -> DISSOLVE;
                default -> throw new IllegalArgumentException("Unknown dissolve mode");
            };
        }

        public static Kind contour(EffectContourStyle style) {
            return switch (style) {
                case OUTLINE -> OUTLINE;
                case AURA -> AURA;
                case RIM -> RIM;
                default -> throw new IllegalArgumentException("Unknown contour style");
            };
        }
    }

    public List<Field> fields() {
        return kind.fields();
    }

    static @Nullable EffectPreset resolve(EffectDefinitionProto effect, Predicate<String> hidden,
        Function<BuiltinStarSpecProto, Star> bindStar) {
        return switch (effect.bodyCase()) {
            case FRESNEL -> {
                var spec = effect.fresnel();
                yield surface(effect, hidden, Kind.FRESNEL, spec.bones(), spec.cullMode().orElse(EffectCullMode.AUTO),
                    null);
            }
            case MATCAP -> {
                var spec = effect.matcap();
                yield surface(effect, hidden, Kind.MATCAP, spec.bones(), spec.cullMode().orElse(EffectCullMode.AUTO),
                    spec.matcapTextureKey());
            }
            case DISSOLVE -> {
                var spec = effect.dissolve();
                var kind = Kind.dissolve(spec.mode().orElse(EffectDissolveMode.SCAN));
                yield surface(effect, hidden, kind, spec.bones(), spec.cullMode().orElse(EffectCullMode.AUTO),
                    spec.noiseTextureKey());
            }
            case STAR -> new EffectPreset(Kind.STAR, List.of(), EffectCullMode.AUTO, null, false, false,
                validateFields(effect, Kind.STAR), bindStar.apply(effect.star()), null);
            case CONTOUR -> {
                var spec = effect.contour();
                var kind = Kind.contour(spec.style().orElse(EffectContourStyle.OUTLINE));
                yield new EffectPreset(kind, List.of(), EffectCullMode.AUTO, null, false, false,
                    validateFields(effect, kind), null, new Contour(spec));
            }
            case DISTORTION, GEOMETRY, SCREEN, NONE -> null;
        };
    }

    private static EffectPreset surface(EffectDefinitionProto effect, Predicate<String> hidden, Kind kind,
        List<String> bones, EffectCullMode cull, @Nullable String texture) {
        if (cull == EffectCullMode.UNRECOGNIZED)
            throw new IllegalArgumentException("Unknown cull mode");
        boolean skin = false;
        boolean shell = false;
        for (var bone : bones) {
            boolean dedicated = hidden.test(bone);
            if (kind != Kind.FRESNEL && dedicated != (kind == Kind.DISSOLVE))
                throw new IllegalArgumentException("Incompatible hide_base for " + kind + ": " + bone);
            if (dedicated && kind == Kind.FRESNEL)
                shell = true;
            else
                skin = true;
        }
        return new EffectPreset(kind, bones, cull, texture, skin, shell, validateFields(effect, kind), null, null);
    }

    private static boolean validateFields(EffectDefinitionProto effect, Kind kind) {
        var parameters = EffectPlan.parameters(effect);
        if (parameters.size() != kind.fields.size())
            throw new IllegalArgumentException("Expected complete " + kind + " parameter list");
        boolean bloom = false;
        for (int i = 0; i < parameters.size(); i++) {
            var field = kind.fields.get(i);
            var parameter = parameters.get(i);
            var values = parameter.floatDefault();
            if (!field.name.equals(parameter.name()) || parameter.typeUnsafe() != field.type
                || values.size() != field.components())
                throw new IllegalArgumentException("Expected " + kind + " parameter " + field.name);
            for (int j = 0; j < values.size(); j++) {
                float value = values.getFloat(j);
                if (!(value >= field.min && value <= field.max))
                    throw new IllegalArgumentException("Invalid default: " + field.name);
            }
            if (field == BLOOM)
                bloom = !parameter.programs().isEmpty() || values.getFloat(0) > 0;
        }
        return bloom;
    }
}
