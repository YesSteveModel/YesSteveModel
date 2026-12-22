package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.animation.AnimationParallelTicker;
import com.elfmcys.ysm.client.animation.physics.PhysicsManager;
import com.elfmcys.ysm.client.event.ClientTickEvent;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.host.ComponentLifecycleException;
import com.elfmcys.ysm.expression.host.SubjectSample;
import com.elfmcys.ysm.expression.host.SubjectSampleAccess;
import com.elfmcys.ysm.geckolib3.core.AnimationState;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.geckolib3.core.manager.AnimationData;
import com.elfmcys.ysm.geckolib3.core.processor.AnimationProcessor;
import com.elfmcys.ysm.geckolib3.core.util.RateLimiter;
import com.elfmcys.ysm.geckolib3.geo.GeoRenderData;
import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import com.elfmcys.ysm.geckolib3.model.EntityStateTracker;
import com.elfmcys.ysm.geckolib3.model.provider.data.EntityModelData;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.natives.NativeProfiler;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.concurrent.CancellationException;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import org.jetbrains.annotations.Nullable;

/**
 * One owner's animation history and evaluation. Frame time advances even on skipped passes. Only admitted main samples
 * advance the tracker and components. A new installation starts its own model age on the same owner clock.
 *
 * <p>
 * Execution: runs inside the owner's exclusive window. The read batch ends before sample publication or Extract.
 *
 * <p>
 * Seam: implements [animation time and observation](docs/architecture/animation/overview.md#时间推进与观察) and [subject
 * sample publication](docs/architecture/animation/entity-lifecycle.md#完成样本的发布与结束).
 */
public final class EntityAnimation<E extends Entity> {
    private static final float SWING_MOTION_THRESHOLD = 0.15f;

    private record Round(@Nullable SubjectSample subject, @Nullable PlayerPoses.Step step) {
    }

    private final AnimatableEntity<E> owner;
    final EntityStateTracker<E> stateTracker;
    final SubjectSample.Draft subjectSampleDraft = new SubjectSample.Draft();
    private final boolean worldSubjectSamplePublisher;
    private final RateLimiter rateLimiter = new RateLimiter();
    private final PhysicsManager physicsManager = new PhysicsManager();
    private @Nullable PhysicsManager alternatePhysicsManager;
    EntityExpressionRuntime.ProjectionSink localProjection;
    private @Nullable AnimationStore.View readSource;
    private @Nullable AnimationStore.ReadBatch reads;

    private float lastFrameTime = -1;
    private boolean lastMutableRender;
    private boolean currentFrameTicked;
    private boolean currentFrameShouldTick;
    boolean lastFrameRendered = true;
    private boolean currentFrameRendered;
    boolean lastFrameUpdated;
    private float seekTime;
    private boolean sampledMainTimeline;
    private int sampledEntityTick;
    private float sampledAnimationTime;

    EntityAnimation(AnimatableEntity<E> owner) {
        this.owner = owner;
        worldSubjectSamplePublisher = owner.worldSubjectSamplePublisher(owner.entity);
        stateTracker = owner.createStateTracker(owner.entity);
    }

    public float seekTime() {
        owner.lifecycle.assertStateAccess();
        return seekTime;
    }

    public float modelAgeTicks() {
        owner.lifecycle.assertStateAccess();
        var session = owner.modelBinding.session();
        return session == null ? 0 : session.ageAt(seekTime);
    }

    public AnimationProcessor<E> processor() {
        return owner.requireSession().processor();
    }

    public AnimationData data() {
        return owner.requireSession().animations;
    }

    public void countRender() {
        currentFrameRendered = true;
    }

    public void setCodedState(String controller, AnimationState state) {
        owner.requireSession().codedStates.put(controller, state);
    }

    public AnimationState codedState(String controller) {
        owner.lifecycle.assertStateAccess();
        var session = owner.modelBinding.session();
        return session == null ? AnimationState.IDLE
            : session.codedStates.getOrDefault(controller, AnimationState.IDLE);
    }

    void clearSubjectSample() {
        subjectSampleDraft.clear();
        if (worldSubjectSamplePublisher)
            ((SubjectSampleAccess)owner.entity).ysm$subjectSample(SubjectSample.MISSING);
    }

    void endUse() {
        resetSessionState();
        stateTracker.resetAnimationHistory();
        lastFrameTime = -1;
        seekTime = 0;
        sampledMainTimeline = false;
        sampledEntityTick = 0;
        sampledAnimationTime = 0;
    }

    void resetSessionState() {
        physicsManager.reset();
        alternatePhysicsManager = null;
        lastMutableRender = currentFrameTicked = currentFrameShouldTick = false;
        lastFrameRendered = true;
        currentFrameRendered = lastFrameUpdated = false;
        localProjection = null;
    }

    void refreshRateLimit() {
        rateLimiter.setLimit(owner.getFrameRateLimit());
    }

    int frameRateLimit() {
        var entity = owner.entity;
        var localPlayer = Minecraft.getInstance().player;
        if (localPlayer != null && localPlayer != entity) {
            var localPos = localPlayer.position();
            if (localPos.x != 0 || localPos.y != 0 || localPos.z != 0) {
                if (!lastFrameRendered) {
                    return 10;
                }

                var distance = localPlayer.distanceTo(entity);
                if (distance > 64) {
                    return 30;
                }
                if (distance > 40) {
                    return 60;
                }
            }
        }
        return ClientTickEvent.getRefreshRate();
    }

    PhysicsManager physicsManager(RenderContext context) {
        if (context.immutable() || context.firstPersonMod() || context.paperDoll() || context.irisShadow()
            || owner instanceof IPreviewEntity)
            return physicsManager;
        if (alternatePhysicsManager == null)
            alternatePhysicsManager = new PhysicsManager();
        return alternatePhysicsManager;
    }

    @Nullable
    GeoRenderData computePose(float partialTicks, RenderContext pass, @Nullable PlayerPoses.Request request,
        boolean capture) {
        if (!owner.canEvaluate())
            return null;
        var installed = owner.modelBinding.installed();
        var session = installed.session();
        var effects = session.effects;
        boolean world = effects != null && owner.world.carriesWorldUpdate(pass, request, capture);
        if (effects != null) {
            if (world)
                session.observation = null;
            effects.configure(EffectSettings.current(), owner.isPresentationAllowed());
            effects.actions(false);
        }
        try {
            var result = computePose(installed, partialTicks, pass, request, world);
            if (world && result != null && owner.canEvaluate() && owner.modelBinding.installed() == installed) {
                effects.commit();
            }
            return result;
        } finally {
            if (effects != null) {
                effects.actions(true);
                effects.discard();
            }
        }
    }

    private @Nullable GeoRenderData computePose(EntityModelBinding.InstalledModel installed, float partialTicks,
        RenderContext pass, @Nullable PlayerPoses.Request request, boolean world) {
        var poses = installed.session().poses;
        try (var ignored = NativeProfiler.beginAnimatableUpdate()) {
            if (request == null) {
                if (poses != null)
                    poses.discardWorkingPose();
                var event = createEvent(partialTicks, pass, null);
                if (world) {
                    if (runRound(installed, event, null, true) == null)
                        return null;
                } else
                    owner.tickAnimation(event);
                return owner.outputs.extract(installed, event);
            }

            var slot = poses.slot(request.source());
            if (request.physics() != null && request.physics().epoch() == null)
                poses.suspend();
            if (slot.reusable(request)
                && (slot != poses.world || owner.entity.tickCount + request.partialTick() <= lastFrameTime
                    && !(currentFrameShouldTick && !currentFrameTicked)))
                return slot.draw(pass);

            var event = createEvent(partialTicks, request.source().context(), request);
            var round = runRound(installed, event, request, world);
            if (round == null)
                return null;
            round.step().complete(request, installed.session().geoModel.getBoneAttributes(), owner.entity.getId());
            return owner.outputs.extractPlayer(installed, event, request, slot, pass);
        }
    }

    static float actualPartialTick(float requested) {
        return requested == 1f ? Minecraft.getInstance().getFrameTime() : requested;
    }

    AnimationEvent<AnimatableEntity<E>> createEvent(float partialTicks, RenderContext context,
        @Nullable PlayerPoses.Request request) {
        var physicsFrame = request == null ? null : request.physics();
        final Entity entity = owner.entity;
        final LivingEntity livingEntity = entity instanceof LivingEntity ? (LivingEntity)entity : null;
        int entityTickCount = owner instanceof IPreviewEntity ? ClientTickEvent.getTickCount() : entity.tickCount;
        float realPartialTicks = request == null ? actualPartialTick(partialTicks) : request.partialTick();

        var vehicle = physicsFrame == null ? entity.getVehicle() : null;
        boolean shouldSit = physicsFrame == null ? vehicle != null && vehicle.shouldRiderSit() : physicsFrame.seated();
        float limbSwingAmount = 0;
        float limbSwing = 0;

        if (!shouldSit && entity.isAlive() && livingEntity != null) {
            limbSwingAmount = livingEntity.walkAnimation.speed(partialTicks);
            limbSwing = livingEntity.walkAnimation.position(partialTicks);
            if (livingEntity.isBaby()) {
                limbSwing *= 3.0F;
            }
        }

        EntityModelData entityModelData = new EntityModelData();
        entityModelData.isSitting = shouldSit;

        float lerpBodyRot = 0;
        float netHeadYaw = 0;

        if (livingEntity != null) {
            entityModelData.isChild = livingEntity.isBaby();
            float headYaw = physicsFrame == null
                ? Mth.rotLerp(partialTicks, livingEntity.yHeadRotO, livingEntity.yHeadRot) : physicsFrame.headYaw();
            lerpBodyRot = physicsFrame == null ? bodyYaw(livingEntity,
                shouldSit && (request == null || !context.inventory()) ? vehicle : null, partialTicks, headYaw)
                : physicsFrame.bodyYaw();
            netHeadYaw = headYaw - lerpBodyRot;
        }

        entityModelData.rawHeadPitch = owner.sampleHeadPitch(partialTicks);
        entityModelData.headPitch = -entityModelData.rawHeadPitch;
        entityModelData.rawNetHeadYaw = netHeadYaw;
        entityModelData.netHeadYaw = -Mth.clamp(Mth.wrapDegrees(netHeadYaw), -85, 85);
        entityModelData.lerpBodyRot = lerpBodyRot;
        entityModelData.lerpedAge = entityTickCount + partialTicks;
        entityModelData.limbSwing = limbSwing;
        entityModelData.limbSwingAmount = limbSwingAmount;
        entityModelData.isMoving = Math.abs(limbSwingAmount) >= SWING_MOTION_THRESHOLD;

        return new AnimationEvent<>(owner, entityTickCount, partialTicks, realPartialTicks, context, entityModelData,
            owner.getDebugSource());
    }

    static float bodyYaw(LivingEntity rider, @Nullable Entity mount, float partialTick, float headYaw) {
        if (mount instanceof LivingEntity vehicle) {
            float vehicleYaw = Mth.rotLerp(partialTick, vehicle.yBodyRotO, vehicle.yBodyRot);
            float difference = Mth.clamp(Mth.wrapDegrees(headYaw - vehicleYaw), -85, 85);
            return headYaw - difference + (difference * difference > 2500 ? difference * 0.2f : 0);
        }
        return Mth.rotLerp(partialTick, rider.yBodyRotO, rider.yBodyRot);
    }

    AnimationStore.View readView(AnimationStore.View source) {
        if (readSource != source)
            return source;
        if (reads == null) {
            try {
                reads = owner.expressionRuntime.openAnimationReadPhase(source);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
        return reads.animations();
    }

    boolean tickAnimation(AnimationEvent<AnimatableEntity<E>> event) {
        var completed = runRound(owner.modelBinding.installed(), event, null, false);
        var context = event.getRenderContext();
        return completed != null && completed.subject() != null && context.immutable() && context.isWorldBody();
    }

    private @Nullable Round runRound(EntityModelBinding.InstalledModel installed,
        AnimationEvent<AnimatableEntity<E>> event, @Nullable PlayerPoses.Request request, boolean world) {
        // EntityExecutionLifecycle excludes nested evaluations, including callbacks on the same thread.
        readSource = owner.animationSource();
        Throwable primaryFailure = null;
        Round completed;
        try {
            completed = evaluate(installed, event, request, world);
        } catch (RuntimeException | Error failure) {
            primaryFailure = failure;
            throw failure;
        } finally {
            var batch = reads;
            reads = null;
            readSource = null;
            if (batch != null) {
                try {
                    batch.close();
                } catch (IOException failure) {
                    if (primaryFailure != null)
                        primaryFailure.addSuppressed(failure);
                    else
                        throw new UncheckedIOException(failure);
                }
            }
        }
        if (completed == null || !owner.canEvaluate() || owner.modelBinding.installed() != installed)
            return null;
        if (worldSubjectSamplePublisher && completed.subject() != null
            && (installed.session().poses == null || request != null && request.source() == PlayerPoseSource.WORLD))
            ((SubjectSampleAccess)owner.entity).ysm$subjectSample(completed.subject());
        return completed;
    }

    private @Nullable Round evaluate(EntityModelBinding.InstalledModel installed,
        AnimationEvent<AnimatableEntity<E>> event, @Nullable PlayerPoses.Request request, boolean world) {
        var session = installed.session();
        var frameTime = event.renderTicks;
        var mutableRender = !event.getRenderContext().immutable();
        if (frameTime > lastFrameTime) {
            if (lastFrameTime >= 0) {
                seekTime += frameTime - lastFrameTime;
                lastFrameRendered = currentFrameRendered;
            }
            currentFrameTicked = false;
            currentFrameShouldTick = false;
            lastFrameTime = frameTime;
            refreshRateLimit();
            owner.outputs.invalidate();
            currentFrameRendered = false;
        }

        if (session.startTime < 0) {
            session.startTime = seekTime;
            rateLimiter.reset();
        }
        var modelAge = session.ageAt(seekTime);
        event.renderTicks = seekTime;
        var processor = session.<E>processor();
        if (processor.isModelEmpty())
            return null;
        currentFrameShouldTick |= rateLimiter.request(modelAge / 20);
        var pending = currentFrameShouldTick && !currentFrameTicked;
        var step = request == null ? null : session.poses.begin(request, pending, modelAge == 0);
        boolean shouldTick =
            step == null ? pending && (modelAge == 0 || !mutableRender && session.poses == null) : step.tick;
        boolean shouldUpdate =
            step == null ? pending || lastMutableRender || mutableRender || session.poses != null : step.evaluate;
        owner.recoverLastCodedAnimation();
        if (!shouldUpdate) {
            owner.codeAnimation(event, false);
            lastFrameUpdated = false;
            return new Round(null, step);
        }
        if (step == null)
            owner.outputs.invalidate();
        Round completed;
        try {
            var inputs = processor.invocationInputs(event);
            // Auxiliary draws can advance the shared interpolation clock even when the level is paused.
            boolean advanceEffects = world && shouldTick && !AnimationParallelTicker.isWorldPaused();
            if (advanceEffects)
                session.effects.actions(true);
            completed = owner.expressionRuntime.animationPassProjected(inputs, shouldTick, evaluation -> {
                session.components.evaluate(event, () -> true, () -> {
                    if (shouldTick) {
                        currentFrameTicked = true;
                        advanceComponentTime(session, event);
                    }
                    evaluation.captureSubjectSample(session.components.captureSubjectSample());
                    owner.getPhysicsManager(event).update(seekTime);
                    processor.processTransientTasks(evaluation, true);
                    owner.dispatchAnimationEvents(evaluation, shouldTick);
                    if (shouldTick && step != null)
                        step.capturePlayback(evaluation);
                    processor.tickAnimation(event, shouldTick, shouldTick && owner.allowEmitting(), evaluation);
                    owner.postAnimationSetup(seekTime, shouldTick);
                    processor.processTransientTasks(evaluation, false);
                    owner.codeAnimation(event, true);
                    if (step != null && evaluation.failure().isEmpty())
                        step.sample(evaluation);
                    if (advanceEffects && session.effects.enabled() && evaluation.failure().isEmpty()) {
                        var entity = owner.entity;
                        double t = event.getPartialTick();
                        session.effects.sample(evaluation, modelAge / 20.0, Mth.lerp(t, entity.xOld, entity.getX()),
                            Mth.lerp(t, entity.yOld, entity.getY()), Mth.lerp(t, entity.zOld, entity.getZ()));
                    }
                });
                if (evaluation.failure().isPresent())
                    return null;
                return new Round(shouldTick ? evaluation.subjectSample() : null, step);
            }, localProjection);
        } catch (RuntimeException failure) {
            if (containsComponentFailure(failure))
                throw new FailedUse(owner, installed.resourceHolder(), event, failure);
            if (failure instanceof CancellationException)
                return null;
            throw failure;
        }
        lastMutableRender = mutableRender;
        lastFrameUpdated = true;
        return completed;
    }

    private void advanceComponentTime(AnimationSession session, AnimationEvent<?> event) {
        var firstOwnerSample = !sampledMainTimeline;
        var firstComponentSample = !session.componentsSampled;
        int currentTick =
            firstOwnerSample ? event.getEntityTickCount() : Math.max(sampledEntityTick, event.getEntityTickCount());
        int previousTick = firstOwnerSample ? currentTick : sampledEntityTick;
        float currentTime = seekTime;
        float previousTime = firstOwnerSample ? currentTime : sampledAnimationTime;
        sampledMainTimeline = true;
        sampledEntityTick = currentTick;
        sampledAnimationTime = currentTime;
        session.componentsSampled = true;
        if (firstOwnerSample || currentTick > previousTick)
            stateTracker.tick(previousTick, currentTick);
        if (firstComponentSample || currentTick > previousTick)
            session.components.tick(firstComponentSample ? currentTick : previousTick, currentTick, () -> true);
        if (firstOwnerSample || currentTime > previousTime)
            stateTracker.update(previousTime, currentTime, event.getPartialTick());
        if (firstComponentSample || currentTime > previousTime)
            session.components.update(firstComponentSample ? currentTime : previousTime, currentTime,
                event.getPartialTick(), () -> true);
    }

    private static boolean containsComponentFailure(Throwable failure) {
        if (failure instanceof ComponentLifecycleException)
            return true;
        for (var suppressed : failure.getSuppressed())
            if (containsComponentFailure(suppressed))
                return true;
        return false;
    }

    static final class FailedUse extends RuntimeException {
        final ResourceHolder installation;

        private FailedUse(AnimatableEntity<?> owner, ResourceHolder installation, AnimationEvent<?> event,
            RuntimeException cause) {
            super("Component lifecycle failed: owner=" + owner.getClass().getName() + "@"
                + Integer.toHexString(System.identityHashCode(owner)) + " request=" + installation.model.modelHash()
                + " target=" + installation.model.modelHash() + "/" + installation.model.renderTargetId() + " context="
                + event.getRenderContext() + " tick=" + event.getEntityTickCount() + " time=" + event.renderTicks,
                cause);
            this.installation = installation;
        }
    }
}
