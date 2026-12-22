package com.elfmcys.ysm.expression.host;

import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.client.entity.GuiExpressionTestEntity;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.geckolib3.core.processor.AnimationProcessor;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import dev.semaweave.ProviderInstanceTable;
import dev.semaweave.compilation.BindingPlan;

import java.util.HashMap;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import net.minecraft.world.entity.Entity;

/** Test-only construction of instance-local generated component linkage. */
public final class TestComponentHolders {
    private TestComponentHolders() {}

    public static ProviderInstanceTable providers(ExpressionHost host) {
        return providers(host, host.expressionBinding().bindingPlan());
    }

    public static ProviderInstanceTable providers(ExpressionHost host, BindingPlan plan) {
        return providers(host, plan, null, new HashMap<>());
    }

    private static ProviderInstanceTable providers(ExpressionHost host, BindingPlan plan, AnimatableEntity<?> owner,
        HashMap<Class<?>, Object> instancesByClass) {
        var required = plan.providerIds(host.registry());
        var instances = new TreeMap<String, Object>();
        for (var descriptor : host.builtins()) {
            if (descriptor.providerId().isEmpty() || !required.contains(descriptor.providerId().orElseThrow())) {
                continue;
            }
            var component = instancesByClass.computeIfAbsent(descriptor.componentClass(),
                type -> instantiate(type, owner == null ? owner(null) : owner));
            instances.put(descriptor.providerId().orElseThrow(), component);
        }
        return ProviderInstanceTable.create(host.registry(), plan, instances);
    }

    // Storage tests need provider linkage without an entity lifecycle.
    public static ComponentScope linkageScope() {
        return linkageScope(null);
    }

    public static ComponentScope linkageScope(AnimatableEntity<?> owner) {
        var components = new HashMap<Class<?>, Object>();
        return new ComponentScope() {
            public AnimatableEntity<?> owner() {
                return owner;
            }

            public Entity subject() {
                return null;
            }

            public void setRenderTarget(ModelRenderTarget target, BooleanSupplier current) {}

            public void evaluate(AnimationEvent<?> event, BooleanSupplier current, Runnable body) {
                body.run();
            }

            public void tick(int previous, int next, BooleanSupplier current) {}

            public void update(float previous, float next, float partial, BooleanSupplier current) {}

            public void invalidate() {}

            public <T> Optional<T> exact(Class<T> type) {
                return Optional.ofNullable(type.cast(components.get(type)));
            }

            public ProviderInstanceTable providers(ExpressionHost host, BindingPlan plan) {
                components.clear();
                return TestComponentHolders.providers(host, plan, owner, components);
            }
        };
    }

    @SuppressWarnings("unchecked")
    public static <E extends Entity> AnimatableEntity<E> owner(E entity) {
        return (AnimatableEntity<E>)(AnimatableEntity<?>)new Owner(entity);
    }

    public static void setBone(AnimatableEntity<?> owner, com.elfmcys.ysm.geckolib3.core.processor.BoneView bone) {
        ((Owner)owner).bone = bone;
    }

    public static void setNamedBone(AnimatableEntity<?> owner, com.elfmcys.ysm.geckolib3.core.processor.BoneView bone) {
        setBone(owner, bone);
        ((Owner)owner).boneName = bone.getPooledName();
    }

    public static void setEntity(AnimatableEntity<Entity> owner, Entity subject) {
        setField(owner, AnimatableEntity.class, "entity", subject);
        owner.getStateTracker().setEntity(subject);
    }

    public static void installProcessor(AnimatableEntity<?> owner, net.minecraft.util.RandomSource random,
        com.elfmcys.ysm.client.sound.instance.SoundInstanceManager sounds) {
        try {
            var processor = new AnimationProcessor<>(owner);
            setField(processor, AnimationProcessor.class, "random", random);
            setField(processor, AnimationProcessor.class, "globalSoundManager", sounds);
            ((Owner)owner).installProviderProcessor(processor);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static void setField(Object object, Class<?> owner, String name, Object value) {
        try {
            var field = owner.getDeclaredField(name);
            field.setAccessible(true);
            field.set(object, value);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static Object instantiate(Class<?> type, AnimatableEntity<?> owner) {
        try {
            return type.getConstructor(AnimatableEntity.class).newInstance(owner);
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError("cannot create test component " + type.getName(), exception);
        }
    }

    static class Owner extends GuiExpressionTestEntity {
        private com.elfmcys.ysm.geckolib3.core.processor.BoneView bone;
        private int boneName;

        public com.elfmcys.ysm.geckolib3.core.processor.BoneView getBone(int id) {
            return boneName == 0 || boneName == id ? bone : null;
        }

        Owner(Entity subject) {
            // Linkage-only providers have no live subject and must not trigger Minecraft class initialization.
            super(subject);
        }

        @Override
        protected ModelResourcePurpose resourcePurpose() {
            return ModelResourcePurpose.FULL;
        }

        @Override
        public int getFrameRateLimit() {
            return 60;
        }

        public net.minecraft.resources.ResourceLocation getTextureLocation() {
            return null;
        }

        public float getWidthScale() {
            return 1;
        }

        public float getHeightScale() {
            return 1;
        }

        public com.elfmcys.ysm.geckolib3.core.builder.Animation getAnimation(String name) {
            return null;
        }
    }
}
