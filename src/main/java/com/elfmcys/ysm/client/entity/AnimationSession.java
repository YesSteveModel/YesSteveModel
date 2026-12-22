package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.expression.host.builtin.EffectBuiltins;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.host.ComponentScope;
import com.elfmcys.ysm.expression.host.builtin.PositionComponent;
import com.elfmcys.ysm.geckolib3.core.AnimationState;
import com.elfmcys.ysm.geckolib3.core.manager.AnimationData;
import com.elfmcys.ysm.geckolib3.core.processor.AnimationProcessor;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoModel;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import net.minecraft.world.entity.Entity;
import org.jetbrains.annotations.Nullable;

import static com.elfmcys.ysm.util.CleanupFailures.attemptCleanup;
import static com.elfmcys.ysm.util.CleanupFailures.throwCleanupFailure;

/**
 * Private execution state of one owner. Compatible textures borrow this session without acquiring its close right. A
 * full replacement retires it before the expression runtime returns its store borrow.
 */
final class AnimationSession implements AutoCloseable {
    final Map<String, AnimationState> codedStates = new HashMap<>();
    AnimationStore store;
    @Nullable
    EffectSessionState effects;
    @Nullable
    WorldEntityUpdates.EffectObservation observation;
    AnimatedGeoModel geoModel;
    AnimationData animations;
    @Nullable
    PlayerPoses poses;
    private AnimationProcessor<?> processor;
    ComponentScope components;
    boolean componentsSampled;
    boolean resetRequested;
    float startTime = -1;
    private EntityExpressionRuntime.PreparedInstallation expressions;

    AnimationSession(AnimationStore store) {
        this.store = store;
    }

    float ageAt(float time) {
        return startTime < 0 ? 0 : time - startTime;
    }

    // A session never crosses entity owners, including during compatible replacement.
    @SuppressWarnings("unchecked")
    <E extends Entity> AnimationProcessor<E> processor() {
        return (AnimationProcessor<E>)processor;
    }

    EntityModelBinding.Candidate rebind(AnimatableEntity<?> owner, ModelRenderTarget target, GeoModel geometry) {
        var bindGeometry = geoModel.prepareModelBinding(geometry);
        var bindResources = processor.prepareResourceBinding(store.eventHandlers(), animations,
            name -> owner.resolveControllerData(target, name));
        return new EntityModelBinding.Candidate(this, publication -> owner.lifecycle.inCall(() -> {
            if (!owner.canInstall() || !owner.canEvaluate())
                throw new CancellationException("Candidate owner no longer runs");
            owner.outputs.clear();
            if (poses != null)
                poses.clearOutputs();
            observation = null;
            publication.beginSharedActivation(owner.lifecycle::endInstallationUse);
            components.setRenderTarget(target, () -> owner.canEvaluate() && publication.current());
            bindGeometry.run();
            bindResources.run();
            publication.publish();
            return null;
        }));
    }

    static EntityModelBinding.Candidate prepare(AnimatableEntity<?> owner, ModelRenderTarget target,
        AnimationStore store, GeoModel geometry, AnimatableEntity.RoleInstallation role,
        @Nullable AnimationSession previous) {
        var session = new AnimationSession(store);
        try {
            if (owner.isWorldPlayer())
                session.poses = new PlayerPoses(target.physics());
            session.geoModel = new AnimatedGeoModel(geometry);
            session.animations = new AnimationData();
            session.processor = new AnimationProcessor<>(owner);
            session.processor.setDebugInfo(owner.debugInfo);
            session.components = store.prepareComponents(owner, null);
            int subject = owner.world == null ? 0 : owner.world.effectSubject();
            if (subject != 0) {
                session.effects =
                    new EffectSessionState(target.effects(), subject, session.geoModel.getSortedBones().size());
                session.components.exact(EffectBuiltins.class).orElseThrow().bindEffects(session.effects);
                session.effects.configure(EffectSettings.current(), owner.isPresentationAllowed());
            }
            session.components.setRenderTarget(target, () -> owner.canInstall() && !owner.lifecycle.isEndingUse());
            if (previous != null) {
                var history = previous.components.exact(PositionComponent.class);
                session.components.exact(PositionComponent.class)
                    .ifPresent(position -> history.ifPresent(position::copyHistoryFrom));
            }
            session.expressions = owner.expressionRuntime.prepare(store, session.components, owner.roamingRole());
            var commitRole = role.prepare(target, session.expressions);
            owner.prepareAnimationControllers(target, session.animations);
            session.processor.loadModel(session.geoModel, store.eventHandlers(), session.animations,
                name -> owner.resolveControllerData(target, name));
            return new EntityModelBinding.Candidate(session, publication -> {
                if (!owner.canInstall() || owner.lifecycle.isEndingUse())
                    throw new CancellationException("Candidate owner no longer runs");
                owner.outputs.clear();
                owner.expressionRuntime.install(session.expressions, () -> {
                    try {
                        owner.animation.resetSessionState();
                        if (commitRole != null)
                            commitRole.run();
                        session.expressions = null;
                        publication.publish();
                    } catch (RuntimeException | Error failure) {
                        // The expression runtime releases its store borrow as the callback unwinds.
                        throwCleanupFailure(attemptCleanup(failure, session::close));
                    }
                }, () -> {
                    if (previous != null)
                        previous.close();
                });
            });
        } catch (RuntimeException | Error failure) {
            throwCleanupFailure(attemptCleanup(failure, session::close));
            throw failure;
        }
    }

    @Override
    public void close() {
        if (store == null)
            return;
        var failure = attemptCleanup(null, () -> {
            if (poses != null)
                poses.close();
        });
        failure = attemptCleanup(failure, () -> {
            if (processor != null)
                processor.clearModel();
        });
        failure = attemptCleanup(failure, () -> {
            if (animations != null)
                animations.reset();
        });
        failure = attemptCleanup(failure, () -> {
            if (components != null)
                components.invalidate();
        });
        failure = attemptCleanup(failure, () -> {
            if (expressions != null)
                expressions.close();
        });
        expressions = null;
        effects = null;
        observation = null;
        poses = null;
        processor = null;
        animations = null;
        components = null;
        geoModel = null;
        store = null;
        throwCleanupFailure(failure);
    }
}
