package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.expression.aot.BooleanProgram;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime.Evaluation;
import com.elfmcys.ysm.expression.inventory.ProgramRole;
import com.elfmcys.ysm.expression.inventory.ProgramSourcePath;
import com.elfmcys.ysm.format.schema.model.effects.EffectPlan;
import com.elfmcys.ysm.format.schema.model.effects.EffectPreset;
import com.elfmcys.ysm.natives.render.GeometryBakeOptions.EffectBone;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectDefinitionProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectParameterType;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectPhase;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jetbrains.annotations.Nullable;

/**
 * Tied to one prepared MAIN generation. Only the instance owns writable parameter words. Offsets come from the same
 * std140 layout that generated the shader, including vec3 tail reuse and trailing padding.
 */
public final class EffectParameterPlan {
    public static final EffectParameterPlan EMPTY = new EffectParameterPlan(EffectPlan.EMPTY, List.of(), Map.of());
    private final EffectPlan plan;
    private final List<Entry> entries;
    private final Map<String, Entry> names;
    private final @Nullable short[] starBones;

    private EffectParameterPlan(EffectPlan plan, List<Entry> entries, Map<String, Entry> names) {
        this.plan = plan;
        this.entries = entries;
        this.names = names;
        var stars = plan.starBones();
        starBones = stars.isEmpty() ? null : new short[stars.size()];
        if (starBones != null)
            for (int i = 0; i < stars.size(); i++)
                starBones[i] = stars.get(i).shortValue();
    }

    /** Read-only, strictly increasing unsigned preorder indices. */
    public @Nullable short[] starBones() {
        return starBones;
    }

    public EffectPlan plan() {
        return plan;
    }

    public List<Entry> entries() {
        return entries;
    }

    public @Nullable Entry find(String name) {
        return names.get(name);
    }

    public static EffectParameterPlan bind(EffectPlan plan, AnimationProtoMapper.ProgramBinder binder) {
        if (plan == EffectPlan.EMPTY)
            return EMPTY;
        var entries = new ArrayList<Entry>();
        var names = new HashMap<String, Entry>();
        for (var source : plan.entries()) {
            var entry = new Entry(entries.size(), source, plan.bones(), binder);
            entries.add(entry);
            names.put(source.definition().name(), entry);
        }
        return new EffectParameterPlan(plan, List.copyOf(entries), Map.copyOf(names));
    }

    @FunctionalInterface
    private interface Write {
        void apply(Evaluation evaluation, int[] words);
    }

    public static final class Entry {
        private final int index;
        private final EffectDefinitionProto definition;
        private final byte[] selected;
        private final @Nullable byte[] shell;
        private final @Nullable EffectPreset preset;
        private final @Nullable BooleanProgram condition;
        private final int[] defaults;
        private final Write[] startup;
        private final Write[] dynamic;

        private Entry(int index, EffectPlan.Entry entry, List<EffectBone> bones,
            AnimationProtoMapper.ProgramBinder binder) {
            this.index = index;
            definition = entry.definition();
            preset = entry.preset();
            shell = preset != null && preset.usesShell() ? new byte[bones.size()] : null;
            selected = new byte[definition.hasScreen() || preset != null && !preset.usesSkin() ? 0 : bones.size()];
            for (int slot : entry.boneSlots()) {
                if (shell != null && bones.get(slot).hideBase())
                    shell[slot] = 1;
                else
                    selected[slot] = 1;
            }
            condition = definition.hasActive() ? binder.bindBoolean(ProgramSourcePath.effectActive(index),
                ProgramRole.EFFECT_CONDITION, "", definition.activeUnsafe()) : null;
            var initial = new ArrayList<Write>();
            var updates = new ArrayList<Write>();
            var fields = entry.parameters();
            var layout = entry.layout();
            defaults = new int[layout.parameterBytes() / 4];
            if (preset != null && preset.kind() == EffectPreset.Kind.DISSOLVE)
                defaults[7] = Float.floatToRawIntBits(1f);
            for (int i = 0; i < fields.size(); i++) {
                int offset = layout.offsets().get(i) / 4;
                var field = fields.get(i);
                var type = field.typeUnsafe();
                var range = preset == null ? null : preset.fields().get(i);
                if (type == EffectParameterType.INT)
                    defaults[offset] = field.intDefault().orElse(0);
                else if (type == EffectParameterType.BOOL)
                    defaults[offset] = field.boolDefault().orElse(false) ? 1 : 0;
                else
                    for (int j = 0; j < field.floatDefault().size(); j++) {
                        float value = field.floatDefault().getFloat(j);
                        defaults[offset + j] = Float.floatToRawIntBits(range == null ? value : range.normalize(value));
                    }
                if (field.programs().isEmpty())
                    continue;
                var destination = field.phaseUnsafe() == EffectPhase.STARTUP ? initial : updates;
                var path = ProgramSourcePath.effectParameter(index, i, field.phaseUnsafe());
                var role = ProgramRole.effectParameter(type);
                for (int j = 0; j < field.programs().size(); j++) {
                    int slot = offset + j;
                    var source = field.programs().get(j);
                    var component = Integer.toString(j);
                    if (type == EffectParameterType.BOOL) {
                        var program = binder.bindBoolean(path, role, component, source);
                        destination.add((evaluation, words) -> words[slot] = evaluation.evaluate(program) ? 1 : 0);
                    } else {
                        var program = binder.bindFloat(path, role, component, source);
                        int fallback = defaults[slot];
                        destination.add((evaluation, words) -> {
                            float value = evaluation.evaluate(program);
                            if (!Float.isFinite(value)) {
                                words[slot] = fallback;
                                return;
                            }
                            if (range != null)
                                value = range.normalize(value);
                            words[slot] = type == EffectParameterType.INT ? (int)value : Float.floatToRawIntBits(value);
                        });
                    }
                }
            }
            startup = initial.toArray(Write[]::new);
            dynamic = updates.toArray(Write[]::new);
        }

        public int index() {
            return index;
        }

        public EffectDefinitionProto definition() {
            return definition;
        }

        /** Read-only native selection, indexed in the same baked order as the effect parameter arrays. */
        public byte[] selected() {
            return selected;
        }

        public @Nullable EffectPreset preset() {
            return preset;
        }

        public @Nullable byte[] shell() {
            return shell;
        }

        public boolean hasCondition() {
            return condition != null;
        }

        public boolean active(Evaluation evaluation) {
            return condition != null && evaluation.evaluate(condition);
        }

        public boolean hasDynamic() {
            return dynamic.length != 0;
        }

        public int[] newParameters() {
            return defaults.length == 0 ? defaults : defaults.clone();
        }

        public void startup(Evaluation evaluation, int[] words) {
            for (var write : startup)
                write.apply(evaluation, words);
        }

        public void dynamic(Evaluation evaluation, int[] words) {
            for (var write : dynamic)
                write.apply(evaluation, words);
        }
    }
}
