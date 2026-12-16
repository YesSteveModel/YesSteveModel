package com.elfmcys.ysm.expression.host.builtin;

import com.elfmcys.ysm.api.annotation.MolangNullable;
import com.elfmcys.ysm.api.molang.MolangContextView;
import com.elfmcys.ysm.api.molang.MolangEffect;
import com.elfmcys.ysm.client.animation.physics.FirstOrder;
import com.elfmcys.ysm.client.animation.physics.SecondOrder;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.client.entity.CustomFirstPersonArmEntity;
import com.elfmcys.ysm.expression.annotation.BuiltinComponent;
import com.elfmcys.ysm.expression.annotation.BuiltinFunction;
import com.elfmcys.ysm.expression.host.BuiltinStrings.ModelName;
import com.elfmcys.ysm.expression.host.EntityComponent;
import com.elfmcys.ysm.expression.host.MolangVector;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.util.StringPool;
import it.unimi.dsi.fastutil.ints.Int2ReferenceOpenHashMap;
import net.minecraft.world.entity.Entity;
import org.joml.Matrix4f;
import org.joml.Vector3f;

@BuiltinComponent("ysm")
public final class ModelBuiltins implements EntityComponent<Entity> {
    private static final MolangVector ZERO = new MolangVector(0, 0, 0);

    private final AnimatableEntity<?> owner;
    private final Int2ReferenceOpenHashMap<MolangVector> absPivotCache = new Int2ReferenceOpenHashMap<>(0);

    public ModelBuiltins(AnimatableEntity<Entity> owner) {
        this.owner = owner;
    }

    private AnimationEvent<?> event;

    @Override
    public void beginEval(AnimationEvent<?> event) {
        this.event = event;
    }

    @Override
    public void update(float previousTime, float currentTime, float partialTicks) {
        absPivotCache.clear();
    }

    @Override
    public void setRenderTarget(ModelRenderTarget target) {
        absPivotCache.clear();
    }

    @Override
    public void endEval() {
        event = null;
    }

    @BuiltinFunction(value = "bone_pos", alwaysOrigin = true)
    @MolangNullable
    public MolangVector position(MolangContextView<Entity> context, ModelName name) {
        var bone = owner.getBone(name.id());
        return bone == null ? null : new MolangVector(bone.getPositionX(), bone.getPositionY(), bone.getPositionZ());
    }

    @BuiltinFunction(value = "bone_scale", alwaysOrigin = true)
    @MolangNullable
    public MolangVector scale(MolangContextView<Entity> context, ModelName name) {
        var bone = owner.getBone(name.id());
        return bone == null ? null : new MolangVector(bone.getScaleX(), bone.getScaleY(), bone.getScaleZ());
    }

    @BuiltinFunction(value = "bone_rot", alwaysOrigin = true)
    public MolangVector boneRotation(MolangContextView<Entity> context, ModelName name) {
        var bone = owner.getBone(name.id());
        return bone == null ? ZERO : new MolangVector(-(float)Math.toDegrees(bone.getRotationX()),
            -(float)Math.toDegrees(bone.getRotationY()), (float)Math.toDegrees(bone.getRotationZ()));
    }

    @BuiltinFunction(value = "bone_pivot_abs", alwaysOrigin = true)
    @MolangNullable
    public MolangVector bonePivotAbsolute(MolangContextView<Entity> context, ModelName name) {
        if (owner instanceof CustomFirstPersonArmEntity || event != null && event.getRenderContext().firstPersonMod()) {
            return null;
        }
        if (event == null) {
            return ZERO;
        }

        var model = owner.getLoadedGeoModel();
        var state = owner.outputs.previousModelState();
        if (model == null || state == null) {
            return ZERO;
        }

        var boneName = name.id();
        var bone = model.getBoneMap().get(boneName);
        if (bone == null) {
            return ZERO;
        }

        return absPivotCache.computeIfAbsent(boneName, n -> {
            var pivot = new Vector3f(bone.getPivot()).mul(1f / 16f);
            state.getNativeState().getBonePoses().getPose(bone.getBoneIndex(), new Matrix4f()).transformPosition(pivot);
            if (pivot.isFinite()) {
                return new MolangVector(-pivot.x * 16f, pivot.y * 16f, pivot.z * 16f);
            } else {
                return ZERO;
            }
        });
    }

    @BuiltinFunction(value = "first_order", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    @MolangNullable
    public float firstOrder(MolangContextView<Entity> context, ModelName name, float input) {
        return physics(name.id(), input, true, 1, 1, 1);
    }

    @BuiltinFunction(value = "first_order", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    @MolangNullable
    public float firstOrder(MolangContextView<Entity> context, ModelName name, float input, float a) {
        return physics(name.id(), input, true, a, 1, 1);
    }

    @BuiltinFunction(value = "first_order", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    @MolangNullable
    public float firstOrder(MolangContextView<Entity> context, ModelName name, float input, float a, float b) {
        return physics(name.id(), input, true, a, b, 1);
    }

    @BuiltinFunction(value = "first_order", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    @MolangNullable
    public float firstOrder(MolangContextView<Entity> context, ModelName name, float input, float a, float b, float c) {
        return physics(name.id(), input, true, a, b, c);
    }

    @BuiltinFunction(value = "first_order", alwaysOrigin = true, effect = MolangEffect.CONTEXT, minArgs = 6)
    @MolangNullable
    public float firstOrder(MolangContextView<Entity> context, int argc, ModelName name, float input,
        float... coefficients) {
        return physics(name.id(), input, true, coefficients[0], coefficients[1], coefficients[2]);
    }

    @BuiltinFunction(value = "second_order", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    @MolangNullable
    public float secondOrder(MolangContextView<Entity> context, ModelName name, float input) {
        return physics(name.id(), input, false, 1, 1, 1);
    }

    @BuiltinFunction(value = "second_order", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    @MolangNullable
    public float secondOrder(MolangContextView<Entity> context, ModelName name, float input, float a) {
        return physics(name.id(), input, false, a, 1, 1);
    }

    @BuiltinFunction(value = "second_order", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    @MolangNullable
    public float secondOrder(MolangContextView<Entity> context, ModelName name, float input, float a, float b) {
        return physics(name.id(), input, false, a, b, 1);
    }

    @BuiltinFunction(value = "second_order", alwaysOrigin = true, effect = MolangEffect.CONTEXT)
    @MolangNullable
    public float secondOrder(MolangContextView<Entity> context, ModelName name, float input, float a, float b,
        float c) {
        return physics(name.id(), input, false, a, b, c);
    }

    @BuiltinFunction(value = "second_order", alwaysOrigin = true, effect = MolangEffect.CONTEXT, minArgs = 6)
    @MolangNullable
    public float secondOrder(MolangContextView<Entity> context, int argc, ModelName name, float input,
        float... coefficients) {
        return physics(name.id(), input, false, coefficients[0], coefficients[1], coefficients[2]);
    }

    private float physics(int key, float value, boolean first, float a, float b, float c) {
        if (key == StringPool.EMPTY)
            return 0;
        var manager = owner.getPhysicsManager(event);
        var current = manager.get(key);
        if (current == null) {
            current = first ? new FirstOrder(value, a) : new SecondOrder(value, a, b, c);
            manager.put(key, current);
            return value;
        }
        current.setArgs(value, a, b, c);
        return current.getValue();
    }
}
