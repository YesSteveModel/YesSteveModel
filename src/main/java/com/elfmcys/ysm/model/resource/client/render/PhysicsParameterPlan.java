package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime.Evaluation;
import com.elfmcys.ysm.expression.inventory.ProgramRole;
import com.elfmcys.ysm.expression.inventory.ProgramSourcePath;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsParameters;
import com.elfmcys.ysm.proto.baked.physics.CompiledInitialField;
import com.elfmcys.ysm.proto.baked.physics.CompiledInitialSlotProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledParameterField;
import com.elfmcys.ysm.proto.baked.physics.CompiledParameterSlotProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSourceProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetProto;
import java.util.ArrayList;
import java.util.List;
import org.jetbrains.annotations.Nullable;

/**
 * One phase of the [MAIN physics programs](docs/architecture/animation/molang-runtime.md#共享产物准备与准入).
 * Immutable under the same preparation pin as the physics binding. Each phase has its own zero-based slot space.
 */
public final class PhysicsParameterPlan {
    /** Only preparation needs the destinations. No declaration in a phase means no plan or scratch for that phase. */
    record Binding(@Nullable PhysicsParameterPlan initial, @Nullable PhysicsParameterPlan sample,
        List<CompiledInitialSlotProto> initialSlots, List<CompiledParameterSlotProto> slots) {
        static final Binding EMPTY = new Binding(null, null, List.of(), List.of());
    }

    private final Source[] sources;
    private final int size;
    private final @Nullable Gravity gravity;

    private PhysicsParameterPlan(Source[] sources, int size, @Nullable Gravity gravity) {
        this.sources = sources;
        this.size = size;
        this.gravity = gravity;
    }

    /** Initial values belong to one pending round. A sample buffer can serve all serial poses of one installation. */
    public float[] newSample() {
        return new float[size];
    }

    /**
     * Borrow the current MAIN evaluation after animation and before releasing its event. Only a true result permits
     * submission, after the caller has finished the evaluation and checked installation eligibility. False stops at the
     * first invalid physical value. Expression failures propagate to the installation.
     */
    public boolean evaluate(Evaluation evaluation, float[] sample) {
        if (gravity != null)
            gravity.reset(sample);
        for (var source : sources) {
            float value = source.input.read(evaluation);
            for (var target : source.targets) {
                float authored = target.base * value;
                if (!Float.isFinite(authored))
                    return false;
                float result = convert(source, authored, target.rest);
                if (!Float.isFinite(result) || target.window != null && !target.window.accepts(result, sample))
                    return false;
                sample[target.slot] = result;
            }
        }
        if (gravity != null)
            gravity.limit(sample);
        return true;
    }

    private static float convert(Source source, float value, double rest) {
        float clamped = switch (source.quantity) {
            case GRAVITY, GRAVITY_SCALE, ACTIVE, TARGET_POSE, LOCAL_POSITION -> value;
            case IMMOBILE, GRAVITY_FALLOFF, RESTITUTION, CHAIN_PULL, CHAIN_SPRING, LINK_SPRING, COMPRESS ->
                Math.min(1f, Math.max(0f, value));
            case CONE_HALF_ANGLE -> Math.min(180f, Math.max(0f, value));
            case TWIST_MIN, TWIST_MAX, SWING_Y_MIN, SWING_Y_MAX, SWING_Z_MIN, SWING_Z_MAX ->
                Math.min(180f, Math.max(-180f, value));
            case LINEAR_DAMPING, ANGULAR_DAMPING -> PhysicsSpecCompiler.decayRate(Math.max(0f, value));
            case LINK_PULL -> value > 0 ? Math.min(1f, value) : Float.NaN;
            case FREQUENCY_HZ, STIFFNESS, RADIUS, CHAIN_RADIUS, MASS, HALF_EXTENTS -> value > 0 ? value : Float.NaN;
            default -> Math.max(0f, value);
        };
        return PhysicsParameters.expand(source.quantity, clamped, rest, source.maxPullFrequencyHz);
    }

    @FunctionalInterface
    private interface Input {
        float read(Evaluation evaluation);
    }

    private record Source(Input input, PhysicsQuantity quantity, float maxPullFrequencyHz, Target[] targets) {
    }

    private record Target(int slot, float base, double rest, @Nullable Window window) {
    }

    private record Window(boolean minimum, int earlierSlot, float constant) {
        // Independent containers can put either endpoint first. A zero entry means neither was written yet.
        static @Nullable Window bind(boolean minimum, @Nullable Float other, int[] first, int index, int slot) {
            if (other != null)
                return new Window(minimum, -1, other);
            if (first[index] != 0)
                return new Window(minimum, first[index] - 1, 0f);
            first[index] = slot + 1;
            return null;
        }

        boolean accepts(float value, float[] sample) {
            float other = earlierSlot < 0 ? constant : sample[earlierSlot];
            return minimum ? value <= other : other <= value;
        }
    }

    private record Gravity(int slot, float x, float y, float z) {
        void reset(float[] sample) {
            // Even constant axes may have been shortened in the previous sample.
            sample[slot] = x;
            sample[slot + 1] = y;
            sample[slot + 2] = z;
        }

        void limit(float[] sample) {
            double a = sample[slot], b = sample[slot + 1], c = sample[slot + 2];
            double squared = a * a + b * b + c * c;
            if (squared > 10000) {
                double factor = 100 / Math.sqrt(squared);
                sample[slot] = (float)(a * factor);
                sample[slot + 1] = (float)(b * factor);
                sample[slot + 2] = (float)(c * factor);
            }
        }
    }

    static Binding bind(PhysicsModelProto definition, AnimationProtoMapper.ProgramBinder binder) {
        if (definition.sources().isEmpty())
            return Binding.EMPTY;
        var initial = new ArrayList<Source>();
        var sample = new ArrayList<Source>();
        var initialSlots = new ArrayList<CompiledInitialSlotProto>();
        var slots = new ArrayList<CompiledParameterSlotProto>();
        var firstAngle = new int[3 * definition.joints().size()];
        var firstLimit = new int[definition.distanceJoints().size()];
        Gravity gravity = null;
        for (int i = 0; i < definition.sources().size(); i++) {
            var source = definition.sources().get(i);
            boolean installation = PhysicsParameters.isInitialization(source.quantity());
            var targets = new Target[source.targets().size()];
            for (int j = 0; j < targets.length; j++) {
                var target = source.targets().get(j);
                if (installation) {
                    targets[j] = bindInitial(definition, target, initialSlots, firstAngle);
                    continue;
                }
                if (target.field() == PhysicsQuantity.GRAVITY) {
                    if (gravity == null) {
                        var g = PhysicsSpecCompiler.gravity(definition);
                        gravity = new Gravity(slots.size(), g.x(), g.y(), g.z());
                        for (int axis = 0; axis < 3; axis++)
                            slots.add(slot(CompiledParameterField.GRAVITY, 0, axis));
                    }
                    targets[j] = new Target(gravity.slot + target.axisUnsafe(), 1f, 0, null);
                    continue;
                }
                int index = target.indexUnsafe();
                int slot = slots.size();
                slots.add(slot(field(target), index, target.axis().orElse(0)));
                Window window = null;
                double rest = 0;
                if (target.field() == PhysicsQuantity.MIN_DISTANCE || target.field() == PhysicsQuantity.MAX_DISTANCE) {
                    var edge = definition.distanceJoints().get(index);
                    boolean min = target.field() == PhysicsQuantity.MIN_DISTANCE;
                    Float other = min ? edge.maxDistanceUnsafe() : edge.minDistanceUnsafe();
                    window = Window.bind(min, other, firstLimit, index, slot);
                    rest = PhysicsParameters.restLength(edge.anchorA(), edge.anchorB());
                }
                targets[j] = new Target(slot, target.base().orElse(1f), rest, window);
            }
            (installation ? initial : sample).add(new Source(bindInput(binder, source, i), source.quantity(),
                source.maxPullFrequencyHz().orElse(PhysicsParameters.DEFAULT_MAX_PULL_FREQUENCY_HZ), targets));
        }
        return new Binding(plan(initial, initialSlots.size(), null), plan(sample, slots.size(), gravity),
            List.copyOf(initialSlots), List.copyOf(slots));
    }

    private static @Nullable PhysicsParameterPlan plan(List<Source> sources, int size, @Nullable Gravity gravity) {
        return sources.isEmpty() ? null : new PhysicsParameterPlan(sources.toArray(Source[]::new), size, gravity);
    }

    private static Target bindInitial(PhysicsModelProto definition, PhysicsTargetProto target,
        List<CompiledInitialSlotProto> slots, int[] firstAngle) {
        int index = target.indexUnsafe();
        int slot = slots.size();
        var field = switch (target.field()) {
            case RADIUS, HALF_HEIGHT, HALF_EXTENTS -> CompiledInitialField.SHAPE_PARAMETER;
            case LOCAL_POSITION -> CompiledInitialField.LOCAL_POSITION;
            case MASS -> CompiledInitialField.MASS;
            case TWIST_MIN, TWIST_MAX, SWING_Y_MIN, SWING_Y_MAX, SWING_Z_MIN, SWING_Z_MAX ->
                CompiledInitialField.ROTATION_LIMIT;
            default -> throw new IllegalArgumentException("Invalid initial physics field");
        };
        int axis = switch (target.field()) {
            case HALF_HEIGHT, TWIST_MAX -> 1;
            case SWING_Y_MIN -> 2;
            case SWING_Y_MAX -> 3;
            case SWING_Z_MIN -> 4;
            case SWING_Z_MAX -> 5;
            default -> target.axis().orElse(0);
        };
        Window window = null;
        if (field == CompiledInitialField.ROTATION_LIMIT) {
            var joint = definition.joints().get(index);
            Float other = switch (axis) {
                case 0 -> joint.hasCone() ? joint.cone().twistMaxUnsafe() : joint.swingTwist().twistMaxUnsafe();
                case 1 -> joint.hasCone() ? joint.cone().twistMinUnsafe() : joint.swingTwist().twistMinUnsafe();
                case 2 -> joint.swingTwist().swingYMaxUnsafe();
                case 3 -> joint.swingTwist().swingYMinUnsafe();
                case 4 -> joint.swingTwist().swingZMaxUnsafe();
                default -> joint.swingTwist().swingZMinUnsafe();
            };
            window = Window.bind((axis & 1) == 0, other, firstAngle, 3 * index + axis / 2, slot);
        }
        slots.add(CompiledInitialSlotProto.newBuilder().setField(field).setIndex(index).setAxis(axis).build());
        return new Target(slot, target.base().orElse(1f), 0, window);
    }

    private static Input bindInput(AnimationProtoMapper.ProgramBinder binder, PhysicsSourceProto source, int index) {
        var role = ProgramRole.physics(source.quantity());
        String path = ProgramSourcePath.physics(index);
        if (role == ProgramRole.PHYSICS_CONDITION) {
            var condition = binder.bindBoolean(path, role, "", source.program());
            return evaluation -> evaluation.evaluate(condition) ? 1f : 0f;
        }
        var program = binder.bindFloat(path, role, "", source.program());
        return evaluation -> evaluation.evaluate(program);
    }

    private static CompiledParameterSlotProto slot(CompiledParameterField field, int index, int axis) {
        return CompiledParameterSlotProto.newBuilder().setField(field).setIndex(index).setAxis(axis).build();
    }

    private static CompiledParameterField field(PhysicsTargetProto target) {
        return switch (target.field()) {
            case ACTIVE -> switch (target.kind()) {
                case BODY -> CompiledParameterField.BODY_ACTIVE;
                case JOINT -> CompiledParameterField.JOINT_ACTIVE;
                case DISTANCE -> CompiledParameterField.DISTANCE_ACTIVE;
                default -> throw new IllegalArgumentException("Invalid active target");
            };
            case GRAVITY_SCALE -> CompiledParameterField.GRAVITY_SCALE;
            case GRAVITY_FALLOFF -> CompiledParameterField.GRAVITY_FALLOFF;
            case IMMOBILE -> CompiledParameterField.IMMOBILE;
            case FRICTION -> CompiledParameterField.FRICTION;
            case RESTITUTION -> CompiledParameterField.RESTITUTION;
            case LINEAR_DAMPING -> CompiledParameterField.LINEAR_DECAY_RATE;
            case ANGULAR_DAMPING -> CompiledParameterField.ANGULAR_DECAY_RATE;
            case TARGET_POSE -> CompiledParameterField.TARGET_POSE;
            case CONE_HALF_ANGLE -> CompiledParameterField.CONE_HALF_ANGLE;
            case LINEAR_FREQUENCY_HZ, LINEAR_STIFFNESS -> CompiledParameterField.LINEAR_SPRING_P1;
            case LINEAR_DAMPING_RATIO, LINEAR_SPRING_DAMPING -> CompiledParameterField.LINEAR_SPRING_P2;
            case ANGULAR_FREQUENCY_HZ, ANGULAR_STIFFNESS -> CompiledParameterField.ANGULAR_SPRING_P1;
            case ANGULAR_DAMPING_RATIO, ANGULAR_SPRING_DAMPING -> CompiledParameterField.ANGULAR_SPRING_P2;
            case MIN_DISTANCE -> CompiledParameterField.MIN_DISTANCE;
            case MAX_DISTANCE -> CompiledParameterField.MAX_DISTANCE;
            case FREQUENCY_HZ, STIFFNESS -> CompiledParameterField.DISTANCE_SPRING_P1;
            case DAMPING_RATIO, DAMPING -> CompiledParameterField.DISTANCE_SPRING_P2;
            default -> throw new IllegalArgumentException("Invalid physics field");
        };
    }
}
