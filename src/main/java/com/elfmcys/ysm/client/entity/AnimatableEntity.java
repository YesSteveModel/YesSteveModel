package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.client.animation.AnimationParallelTicker;
import com.elfmcys.ysm.client.animation.FrameEffects;
import com.elfmcys.ysm.client.animation.debug.DebugSource;
import com.elfmcys.ysm.client.animation.physics.PhysicsManager;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator.Assignment;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator.InstallationResult;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator;
import com.elfmcys.ysm.client.demand.ModelResourceDemand;
import com.elfmcys.ysm.client.entity.EntityAnimation.FailedUse;
import com.elfmcys.ysm.client.entity.EntityRenderOutputs.FailedExtract;
import com.elfmcys.ysm.client.gui.overlay.DebugAnimationScreen;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController;
import com.elfmcys.ysm.client.sound.instance.AudioPlaybackFactory;
import com.elfmcys.ysm.client.sound.instance.ICanStopSound;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.diagnostics.TraceSubject;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.TransientExpressionSession;
import com.elfmcys.ysm.expression.host.EventArguments;
import com.elfmcys.ysm.expression.host.ExecutionFailure;
import com.elfmcys.ysm.expression.host.SubjectSample;
import com.elfmcys.ysm.geckolib3.core.builder.Animation;
import com.elfmcys.ysm.geckolib3.core.builder.controller.AnimationControllerData;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.geckolib3.core.manager.AnimationData;
import com.elfmcys.ysm.geckolib3.core.processor.AnimationProcessor;
import com.elfmcys.ysm.geckolib3.core.processor.BoneView;
import com.elfmcys.ysm.geckolib3.core.processor.DebugInfo;
import com.elfmcys.ysm.geckolib3.geo.GeoRenderData;
import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoModel;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.elfmcys.ysm.geckolib3.model.EntityStateTracker;
import com.elfmcys.ysm.info.roulette.forms.ConfigActionRoute;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.domain.RenderTargetIds;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.CommonAsset;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.model.service.ClientModelActions;
import com.elfmcys.ysm.model.service.ClientModelService;
import com.elfmcys.ysm.util.CleanupFailures;
import com.elfmcys.ysm.util.RenderUtil;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.semaweave.RoamingRole;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import static com.elfmcys.ysm.util.CleanupFailures.attemptCleanup;
import static com.elfmcys.ysm.util.CleanupFailures.throwCleanupFailure;

/**
 * Owns one subject's mutable animation state and its current resource installation.
 *
 * <p>
 * Invariant: each owner has one execution authority. An outstanding task keeps that authority until the corresponding
 * world wait or GUI batch handoff completes, including task cleanup.
 *
 * <p>
 * Execution: public lifecycle operations run on the render thread. Worker execution uses the owner's reserved window. A
 * GUI permit grants only its exact task's internal installation and evaluation operations. Callbacks must not reenter
 * public lifecycle operations. Owner confinement does not make the live entity, level, or optional host APIs immutable
 * or safe for concurrent access.
 *
 * <p>
 * Ownership: resource getters and render data borrow the current installation; they do not transfer its lease.
 *
 * <p>
 * Seam: establishes [execution authority and task handoff](docs/architecture/animation/entity-lifecycle.md#执行权与任务交接)
 * and depends on [complete installation and replacement](docs/architecture/animation/entity-lifecycle.md#模型使用与完整安装).
 */
public abstract class AnimatableEntity<TEntity extends Entity> implements ClientDemandCoordinator.Installation {
    public final EntityAnimation<TEntity> animation;
    public final EntityRenderOutputs outputs = new EntityRenderOutputs(this);

    protected final TEntity entity;
    final EntityExpressionRuntime expressionRuntime = new EntityExpressionRuntime();
    final EntityModelBinding modelBinding;
    final EntityExecutionLifecycle<Runnable> lifecycle;
    private final TraceSubject traceSubject = new TraceSubject();
    private final TraceContext traceContext;
    private TraceContext guiEvaluationTrace;
    @Nullable
    DebugInfo debugInfo;
    // Main-thread registration survives reset and retirement until the invocation's complete drain.
    private boolean invocationRetained;
    @Nullable
    EntityModelDemand demandScope;
    public final @Nullable WorldEntityUpdates world;
    private boolean retiredRenderReported;

    public enum InstallationRelation {
        UNBOUND, MATCHING, RETAINED, DEFAULT_SUBSTITUTE
    }

    public enum BlockReason {
        NONE, UNASSIGNED, RESTRICTED, WAITING, FAILED, MISSING_PART, STALE_RESULT
    }

    /** Exact producer write target; borrowed only in this owner's installation and component windows. */
    public final SubjectSample.Draft subjectSampleDraft() {
        return animation.subjectSampleDraft;
    }

    /** Called once during construction; role selection must depend only on the supplied subject. */
    protected boolean worldSubjectSamplePublisher(TEntity subject) {
        return false;
    }

    protected AnimatableEntity(TEntity entity) {
        this(entity, false);
    }

    protected AnimatableEntity(TEntity entity, boolean asyncUpdate) {
        this(Objects.requireNonNull(entity, "entity"), asyncUpdate, new EntityModelBinding());
    }

    AnimatableEntity(TEntity entity, boolean asyncUpdate, EntityModelBinding modelBinding) {
        this.entity = entity;
        this.modelBinding = Objects.requireNonNull(modelBinding, "modelBinding");
        this.lifecycle =
            new EntityExecutionLifecycle<>(expressionRuntime, this::clearEndedUse, this::handleAsyncFailure);
        expressionRuntime.projectionAvailability(lifecycle::canAdoptProjection);
        this.animation = new EntityAnimation<>(this);
        animation.refreshRateLimit();
        world = asyncUpdate ? new WorldEntityUpdates(this) : null;
        traceContext = ClientTrace.context().withSubject(traceSubject,
            this instanceof IPreviewEntity || resourcePurpose() == ModelResourcePurpose.GUI);
    }

    public final void reset() {
        lifecycle.rejectCandidateMutation();
        PhysicsDebugController.retire(this);
        var failure = attemptCleanup(null, lifecycle::endUse);
        if (world != null)
            failure = attemptCleanup(failure, this::closeDemandScope);
        if (isAssigned())
            failure = attemptCleanup(failure, this::registerDemandIfAvailable);
        throwCleanupFailure(failure);
    }

    /**
     * Permanently revokes this owner's assignment and ends its current use.
     *
     * <p>
     * Execution: joins an outstanding ordinary task before cleanup. An active draw borrow delays resource cleanup until
     * the borrow ends, but does not delay revocation.
     */
    public final void retire() {
        lifecycle.rejectCandidateMutation();
        if (lifecycle.isRetired())
            return;
        DebugAnimationScreen.retire(this);
        PhysicsDebugController.retire(this);
        var failure = attemptCleanup(null, lifecycle::retire);
        modelBinding.revokeAssignment();
        if (world != null)
            world.clearTarget();
        try {
            onEntityRetired();
        } catch (RuntimeException | Error cleanup) {
            // Retirement callbacks historically supplied the outward failure when both failures were ordinary.
            failure = CleanupFailures.merge(cleanup, failure);
        }
        throwCleanupFailure(failure);
    }

    protected void onEntityRetired() {}

    private void clearEndedUse() {
        animation.clearSubjectSample();
        var failure = world == null || !world.demandAllowed() ? attemptCleanup(null, this::closeDemandScope) : null;
        failure = attemptCleanup(failure, outputs::clear);
        failure = attemptCleanup(failure, this::clearInstalledRuntime);
        failure = attemptCleanup(failure, this::syncWorldModelUse);
        throwCleanupFailure(failure);
    }

    private void clearInstalledRuntime() {
        var failure = attemptCleanup(null, () -> PhysicsDebugController.retire(this));
        var retired = modelBinding.detachInstallation();
        if (retired != null)
            failure = attemptCleanup(failure, retired.session()::close);
        failure = attemptCleanup(failure, expressionRuntime::clear);
        failure = attemptCleanup(failure, animation::endUse);
        failure = attemptCleanup(failure, () -> {
            try {
                onModelEnded();
            } catch (RuntimeException | LinkageError roleFailure) {
                reportCleanupFailure(roleFailure);
            }
        });
        if (retired != null)
            failure = attemptCleanup(failure, retired.resourceHolder()::close);
        throwCleanupFailure(failure);
    }

    /** Releases state owned outside the generated component holder. */
    protected void onModelEnded() {}

    protected EntityStateTracker<TEntity> createStateTracker(TEntity entity) {
        return new EntityStateTracker<>(entity);
    }

    public EntityStateTracker<TEntity> getStateTracker() {
        lifecycle.assertStateAccess();
        return animation.stateTracker;
    }

    public abstract ResourceLocation getTextureLocation();

    public abstract float getWidthScale();

    public abstract float getHeightScale();

    @Nullable
    public abstract Animation getAnimation(String name);

    protected AnimationStore.View animationSource() {
        return null;
    }

    protected final Animation readAnimation(AnimationStore.View source, String name) {
        return animation.readView(source).get(name);
    }

    public final AnimationStore.View animationResolutionSource() {
        return animationSource();
    }

    public final AnimationStore.Resolution resolveAnimation(String name) {
        var source = animationSource();
        return source == null ? new AnimationStore.Resolution(getAnimation(name), false, false)
            : animation.readView(source).resolve(name);
    }

    public Optional<AudioPlaybackFactory> getSoundPlayback(String name) {
        var target = getModelRenderTarget();
        if (target == null)
            return Optional.empty();
        var source = assets(target).sounds().get(name);
        return source == null ? Optional.empty()
            : Optional.of(ClientModelService.instance().createSoundPlayback(source));
    }

    public PhysicsManager getPhysicsManager(AnimationEvent<?> event) {
        lifecycle.assertStateAccess();
        return animation.physicsManager(event.getRenderContext());
    }

    @Nullable
    public AnimationControllerData getAnimationControllerData(String animationControllerName) {
        return null;
    }

    /** Runs after pose sampling, including observation passes that did not advance the timeline. */
    protected void postAnimationSetup(float seekTime, boolean shouldTick) {}

    /** Dispatches role events before pose sampling, with ACTION available only during main advancement. */
    protected void dispatchAnimationEvents(EntityExpressionRuntime.Evaluation evaluation, boolean shouldTick) {}

    /**
     * Returns the borrowed live subject, without granting access to owner-private animation state.
     *
     * <p>
     * Execution: a stable world subject remains readable on the main thread during ordinary work. A reserved GUI task
     * excludes public subject access until join.
     *
     * @return the subject; the caller does not own its lifetime or obtain a host-input snapshot
     */
    public final TEntity getEntity() {
        lifecycle.assertSubjectAccess();
        return entity;
    }

    public boolean isFakePlayer() {
        return false;
    }

    @Nullable
    public BoneView getBone(int boneName) {
        return hasInstalledModel() ? modelBinding.session().processor().getBone(boneName) : null;
    }

    protected boolean allowEmitting() {
        return true;
    }

    /** Whether this owner can start model audio during the current evaluation. */
    public boolean canPlayModelSound() {
        return !expressionRuntime.guiEvaluation();
    }

    public void trackModelSound(ICanStopSound playback) {}

    public int getFrameRateLimit() {
        return animation.frameRateLimit();
    }

    /**
     * Prepares the ordinary level pose after joining prior owner work.
     *
     * <p>
     * Ownership: the result borrows the current installation and mutable pose output. A later owner update or ended use
     * can invalidate that output. The caller must use consumePrepared() to qualify consumption; a non-null return does
     * not reserve later draw access.
     *
     * @return the prepared pose, or null when no consumable pose is available for this update
     */
    public @Nullable GeoRenderData update(float partialTicks) {
        if (!isAssigned()) {
            return null;
        }
        return update(partialTicks, RenderUtil.extractRenderContext());
    }

    public final @Nullable GeoRenderData updateForCapture(float partialTicks) {
        return !isAssigned() ? null : update(partialTicks, RenderUtil.extractRenderContext(), true);
    }

    @Nullable
    protected GeoRenderData update(float partialTicks, RenderContext context) {
        return update(partialTicks, context, false);
    }

    protected @Nullable GeoRenderData update(float partialTicks, RenderContext context, boolean capture) {
        RenderSystem.assertOnRenderThread();
        lifecycle.rejectRecursiveCall();
        waitForRenderUpdate();
        if (world != null)
            world.preparePass(partialTicks, context);
        else
            checkModelUpdate();
        return updatePose(partialTicks, context, this::prepareLocalProjection, capture);
    }

    final @Nullable GeoRenderData updatePose(float partialTicks, RenderContext context,
        Supplier<EntityExpressionRuntime.ProjectionSink> projection, boolean capture) {
        Object binding = null;
        try {
            prepareStateInputs();
            prepareTransientWork();
            prepareEvaluation(projection);
            var resolved = resolveRenderContext(context);
            var frame = world == null || capture ? null : world.capturePass(partialTicks, resolved);
            var output = inCall(() -> animation.computePose(partialTicks, resolved, frame, capture));
            if (world != null && output != null && world.carriesWorldUpdate(resolved, frame, capture))
                binding = output.installation;
            return output;
        } catch (OutOfMemoryError failure) {
            outputs.invalidate();
            return null;
        } catch (FailedExtract failure) {
            handleFailedExtract(failure);
            return null;
        } catch (FailedUse failure) {
            handleFailedUse(failure);
            return null;
        } catch (ExecutionFailure failure) {
            handleExpressionFailure(failure);
            return null;
        } finally {
            if (world != null)
                world.finishUpdate(binding);
            else
                finishProjections(!AnimationParallelTicker.isInvocationActive());
        }
    }

    /** Allows a synchronous host to consume a local result without extracting the whole model. */
    protected boolean updateAnimationOnly(float partialTicks, RenderContext context) {
        RenderSystem.assertOnRenderThread();
        lifecycle.rejectRecursiveCall();
        waitForRenderUpdate();
        checkModelUpdate();
        prepareStateInputs();
        prepareTransientWork();
        prepareEvaluation(this::prepareLocalProjection);
        try {
            return inCall(() -> {
                if (!canEvaluate())
                    return false;
                tickAnimation(animation.createEvent(partialTicks, resolveRenderContext(context), null));
                return true;
            });
        } catch (OutOfMemoryError failure) {
            outputs.invalidate();
            return false;
        } catch (FailedUse failure) {
            handleFailedUse(failure);
            return false;
        } catch (ExecutionFailure failure) {
            handleExpressionFailure(failure);
            return false;
        } finally {
            finishProjections(!AnimationParallelTicker.isInvocationActive());
        }
    }

    protected void updateRenderData(AnimationEvent<?> event, GeoRenderData data) {
        data.ctx = event.getRenderContext();
        data.texture = getTextureLocation();
        data.widthScale = getWidthScale();
        data.heightScale = getHeightScale();
        data.partialTicks = event.getRequestedPartialTick();
        data.animationData = event.getExtraData();
    }

    public float sampleHeadPitch(float partialTicks) {
        return Mth.lerp(partialTicks, entity.xRotO, entity.getXRot());
    }

    /** Non-render ingress must not inherit an earlier render frame's context. */
    public final AnimationEvent<AnimatableEntity<TEntity>> createIngressAnimationEvent() {
        return animation.createEvent(Minecraft.getInstance().getFrameTime(), RenderContext.levelImmutable(), null);
    }

    protected boolean tickAnimation(@NotNull AnimationEvent<AnimatableEntity<TEntity>> animationEvent) {
        return animation.tickAnimation(animationEvent);
    }

    protected void codeAnimation(AnimationEvent<? extends AnimatableEntity<TEntity>> animationEvent,
        boolean shouldUpdate) {}

    protected void recoverLastCodedAnimation() {}

    public final EntityExpressionRuntime getExpressionRuntime() {
        lifecycle.assertStateAccess();
        return expressionRuntime;
    }

    protected void onNormalRoamingChanges(dev.semaweave.RoamingPayload changes) {}

    public final <T> Optional<T> exactComponent(Class<T> type) {
        var installed = modelBinding.resourceHolder();
        return lifecycle.isEndingUse() || installed == null ? Optional.empty()
            : requireSession().components.exact(type);
    }

    private <R> R invokeInstalled(Function<AnimationProcessor<TEntity>, R> action, R unavailable) {
        lifecycle.rejectRecursiveCall();
        waitForAsyncUpdate();
        if (!canEvaluate())
            return unavailable;
        try {
            var session = modelBinding.session();
            if (session.effects != null)
                session.effects.configure(EffectSettings.current(), isPresentationAllowed());
            return inCall(() -> action.apply(session.processor()));
        } catch (OutOfMemoryError failure) {
            outputs.invalidate();
            return unavailable;
        } catch (ExecutionFailure failure) {
            handleExpressionFailure(failure);
            return unavailable;
        }
    }

    public final boolean readConfigBoolean(long generation, ConfigActionRoute route) {
        return invokeInstalled(processor -> processor.readConfigBoolean(generation, route), false);
    }

    public final float readConfigFloat(long generation, ConfigActionRoute route) {
        return invokeInstalled(processor -> processor.readConfigFloat(generation, route), 0f);
    }

    public final void writeConfigBoolean(long generation, ConfigActionRoute route, boolean value) {
        invokeInstalled(processor -> {
            processor.writeConfigBoolean(generation, route, value);
            return null;
        }, null);
    }

    public final void writeConfigFloat(long generation, ConfigActionRoute route, float value) {
        invokeInstalled(processor -> {
            processor.writeConfigFloat(generation, route, value);
            return null;
        }, null);
    }

    public final void executeConfigLabel(long generation, ConfigActionRoute route, String label, int index) {
        invokeInstalled(processor -> {
            processor.executeConfigLabel(generation, route, label, index);
            return null;
        }, null);
    }

    public final void dispatchSync(EventArguments arguments, @Nullable TraceContext trace) {
        invokeInstalled(processor -> {
            processor.dispatchSync(arguments, trace);
            return null;
        }, null);
    }

    protected final void handleExpressionFailure(ExecutionFailure failure) {
        if ((failure.reason() == ExecutionFailure.Reason.STALE_GENERATION)
            && (!isAssigned() || lifecycle.isEndingUse()))
            return;
        if (failure.reason() != ExecutionFailure.Reason.INSTANCE_EXECUTION
            || expressionRuntime.generation() != failure.provenance().entityGeneration())
            throw failure;
        if (world != null) {
            world.handleAnimationFailure(modelBinding.resourceHolder(), failure);
            return;
        }
        outputs.clear();
        modelBinding.failExpression(failure, fallbackRenderTargetId(), lifecycle::endInstallationUse);
    }

    protected abstract void prepareAnimationControllers(ModelRenderTarget target, AnimationData animations);

    protected abstract GeoModel resolveGeoModel(ModelRenderTarget target, String texture);

    protected AnimationControllerData resolveControllerData(ModelRenderTarget target, String name) {
        return null;
    }

    final boolean canInstall() {
        return world == null ? isRunRequired() : world.canInstall();
    }

    @FunctionalInterface
    protected interface RoleInstallation {
        @Nullable
        Runnable prepare(ModelRenderTarget target, EntityExpressionRuntime.PreparedInstallation prepared);
    }

    /** Captures role inputs on the main thread before a world task may enter installation. */
    protected RoleInstallation captureWorldRole(ResourceRequest request) {
        return this::prepareRoleInstallation;
    }

    protected AnimationStore animationStore(ModelRenderTarget target) {
        return target.animationStore();
    }

    protected CommonAsset assets(ModelRenderTarget target) {
        return target.assets();
    }

    protected @Nullable Runnable prepareRoleInstallation(ModelRenderTarget target,
        EntityExpressionRuntime.PreparedInstallation prepared) {
        return null;
    }

    protected RoamingRole roamingRole() {
        return RoamingRole.CONSUMER;
    }

    public final void reloadGeoModel() {
        rejectCandidateMutation();
        waitForAsyncUpdate();
        modelBinding.retryRejectedInstallations();
        reset();
    }

    @Nullable
    public final AnimatedGeoModel getLoadedGeoModel() {
        lifecycle.assertStateAccess();
        var current = modelBinding.resourceHolder();
        return current == null || lifecycle.isEndingUse() ? null : modelBinding.session().geoModel;
    }

    public final boolean hasInstalledModel() {
        lifecycle.assertStateAccess();
        return !lifecycle.isEndingUse() && modelBinding.resourceHolder() != null;
    }

    protected final RenderContext resolveRenderContext(RenderContext context) {
        return context.withImmutable(determineImmutableContext(context));
    }

    protected boolean determineImmutableContext(RenderContext context) {
        if (context.inventory() || context.firstPersonMod() || context.paperDoll()) {
            return false;
        }
        return context.level() || context.irisShadow() || context.offScreen();
    }

    public boolean executeTransient(String source, TransientExpressionSession.Privilege privilege, boolean pre,
        @Nullable Consumer<AnimationProcessor.TransientResult> resultConsumer) {
        rejectCandidateMutation();
        waitForAsyncUpdate();
        if (!canEvaluate())
            return false;
        modelBinding.session().processor().enqueueTransient(source, privilege, pre, resultConsumer);
        return true;
    }

    @Nullable
    public DebugSource getDebugSource() {
        return DebugAnimationScreen.isEnabled() ? ClientTrace.debugSource(entity.level()) : null;
    }

    public final TraceSubject traceSubject() {
        return traceSubject;
    }

    public final TraceContext traceContext() {
        return traceContext;
    }

    /** Preserves actual GUI invocation provenance for effects from a world subject. */
    public final TraceContext animationTraceContext() {
        var trace = traceContext();
        if (trace.isGui() || !expressionRuntime.guiEvaluation())
            return trace;
        if (guiEvaluationTrace == null)
            guiEvaluationTrace = trace.withGui();
        return guiEvaluationTrace;
    }

    @SuppressWarnings("resource")
    public boolean isActive() {
        return !lifecycle.isRetired() && Minecraft.getInstance().level == entity.level() && !entity.isRemoved();
    }

    /** Composite state is queried in the client/render owner window; queries never join or advance. */
    public final boolean isAssigned() {
        return !lifecycle.isRetired() && modelBinding.isAssigned();
    }

    public final boolean hasUnfinishedWork() {
        return lifecycle.hasTask() || demandScope != null && demandScope.hasUnfinishedWork();
    }

    public boolean isPresentationAllowed() {
        return isAssigned() && presentationPermission();
    }

    protected boolean presentationPermission() {
        return true;
    }

    protected boolean isProducer() {
        return false;
    }

    public final boolean isRunRequired() {
        return isAssigned() && (isProducer() || presentationPermission());
    }

    public final boolean canAcceptPlayback() {
        return canEvaluate();
    }

    public final boolean canEvaluate() {
        lifecycle.assertStateAccess();
        return isRunRequired() && !lifecycle.isEndingUse() && modelBinding.permitsCurrentUse();
    }

    public final InstallationRelation getInstallationRelation() {
        if (!hasInstalledModel())
            return InstallationRelation.UNBOUND;
        return modelBinding.relation(requestedRenderTargetId(), requestedTextureName(), resourcePurpose(),
            resourceSubjectType());
    }

    public final boolean hasMatchingInstallation() {
        return getInstallationRelation() == InstallationRelation.MATCHING;
    }

    public final BlockReason getSelectionBlockReason() {
        if (!isAssigned())
            return BlockReason.UNASSIGNED;
        if (!isRunRequired())
            return BlockReason.RESTRICTED;
        if (modelBinding.restrictedToIntrinsic() && (!modelBinding.permitsCurrentUse() || !hasMatchingInstallation()))
            return BlockReason.FAILED;
        if (hasMatchingInstallation())
            return BlockReason.NONE;
        return modelLoadFailure() == null ? BlockReason.WAITING : BlockReason.FAILED;
    }

    public final BlockReason getPreparationBlockReason(RenderContext context) {
        if (!isAssigned())
            return BlockReason.UNASSIGNED;
        if (!isPresentationAllowed())
            return BlockReason.RESTRICTED;
        return canPrepare(context) ? BlockReason.NONE : getSelectionBlockReason();
    }

    public final ModelRenderTarget getModelRenderTarget() {
        lifecycle.assertStateAccess();
        var installed = modelBinding.resourceHolder();
        return installed == null || lifecycle.isEndingUse() ? null : installed.model;
    }

    public final ModelId getModelHash() {
        return modelBinding.modelHash();
    }

    public final String getModelId() {
        var hash = getModelHash();
        return hash == null ? "default"
            : ClientModelService.current().map(service -> service.displayPath(hash)).orElseGet(hash::toString);
    }

    public final @Nullable String getInstalledModelId() {
        var modelId = modelBinding.installedModelId();
        return modelId == null ? null
            : ClientModelService.current().map(service -> service.displayPath(modelId)).orElseGet(modelId::toString);
    }

    public final String getRequestedTextureName() {
        return requestedTextureName();
    }

    public final Throwable modelLoadFailure() {
        lifecycle.assertStateAccess();
        var installedFailure = modelBinding.failure();
        return installedFailure != null ? installedFailure : demandScope == null ? null : demandScope.failure();
    }

    protected final void updateModelHash(ModelId hash) {
        rejectCandidateMutation();
        waitForAsyncUpdate();
        if (lifecycle.isRetired())
            throw new IllegalStateException("Retired entity cannot be assigned");
        modelBinding.updateModelHash(hash, requestedRenderTargetId(), requestedTextureName());
        syncWorldModelUse();
        registerDemandIfAvailable();
    }

    protected final void requestBuiltinDefault() {
        modelBinding.requestBuiltinDefault();
        syncWorldModelUse();
        registerDemandIfAvailable();
    }

    public final void revokeAssignment() {
        rejectCandidateMutation();
        if (world != null) {
            waitForAsyncUpdate();
            modelBinding.revokeAssignment();
            world.clearTarget();
            lifecycle.endUse();
            return;
        }
        try {
            lifecycle.endUse();
        } finally {
            modelBinding.revokeAssignment();
        }
    }

    protected final void restrictionsChanged() {
        rejectCandidateMutation();
        if (world == null && !isRunRequired()) {
            lifecycle.endUse();
        }
    }

    protected String requestedTextureName() {
        return "";
    }

    protected String requestedRenderTargetId() {
        return RenderTargetIds.PLAYER;
    }

    protected String fallbackRenderTargetId() {
        return requestedRenderTargetId();
    }

    protected ModelResourceDemand.Mode resourceDemandMode() {
        return ModelResourceDemand.Mode.ONLINE;
    }

    protected ModelResourcePurpose resourcePurpose() {
        return ModelResourcePurpose.FULL;
    }

    protected @Nullable Class<?> resourceSubjectType() {
        return null;
    }

    public void checkModelUpdate() {
        lifecycle.rejectRecursiveCall();
        waitForAsyncUpdate();
        if (world != null) {
            world.applyWorldPresentation();
            return;
        }
        modelBinding.captureSessionRestriction();
        if (!isRunRequired()) {
            if (demandScope != null || modelBinding.resourceHolder() != null || expressionRuntime.store().isPresent())
                lifecycle.endUse();
            return;
        }
        checkModelRenderTargetUpdate();
    }

    protected final void checkModelRenderTargetUpdate() {
        if (!isRunRequired())
            return;
        registerDemandIfAvailable();
    }

    public final EntityModelDemand demandScope() {
        registerDemandIfAvailable();
        return Objects.requireNonNull(demandScope, "Client demand owner is unavailable");
    }

    private void registerDemandIfAvailable() {
        if (world == null)
            registerDemand();
        else
            world.registerDemandIfAvailable();
    }

    final void registerDemand() {
        if (demandScope == null || demandScope.isClosed()) {
            var coordinator = modelBinding.coordinator();
            if (coordinator != null) {
                var client = Minecraft.getInstance();
                demandScope = coordinator.register(this,
                    client != null && entity == client.player ? WorkPriority.LOCAL_PLAYER : WorkPriority.BACKGROUND);
            }
        }
    }

    private void closeDemandScope() {
        var previous = demandScope;
        demandScope = null;
        if (previous != null) {
            if (world == null)
                previous.close();
            else
                FrameEffects.publish(previous::close);
        }
    }

    protected void refreshAssignment() {}

    @Override
    public final Assignment assignment() {
        lifecycle.assertPublicAccess();
        if (world != null)
            return world.assignment();
        lifecycle.tryInstallation(() -> {
            refreshAssignment();
            return true;
        });
        var input = modelBinding.assignment(requestedRenderTargetId(), requestedTextureName(), fallbackRenderTargetId(),
            resourceDemandMode(), resourcePurpose(), resourceSubjectType());
        if (modelBinding.resourceHolder() != null && !modelBinding.permitsCurrentUse())
            lifecycle.tryInstallation(() -> {
                lifecycle.endUse();
                return true;
            });
        return new Assignment(input.request(), input.fallback(), input.mode(), isRunRequired(), input.operation());
    }

    @Override
    public final boolean matches(ResourceRequest request, boolean full) {
        lifecycle.assertStateAccess();
        return !lifecycle.isEndingUse() && modelBinding.matches(request, full);
    }

    @Override
    public final boolean hasInstallation() {
        return hasInstalledModel();
    }

    public final boolean matchesSelection(SelectionTarget target) {
        lifecycle.assertStateAccess();
        return !lifecycle.isEndingUse() && modelBinding.matchesSelection(target);
    }

    public final void selectModel(ModelId hash, String texture, Object operation) {
        updateModelSelection(hash, texture, operation);
        finishModelSelection();
    }

    /** Updates the target while the caller installs any role inputs needed by synchronous presentation. */
    protected final void updateModelSelection(@Nullable ModelId hash, String texture, Object operation) {
        rejectNewUse();
        waitForAsyncUpdate();
        modelBinding.select(hash, requestedRenderTargetId(), texture, operation);
        syncWorldModelUse();
    }

    /** Enables demand and presentation once the target and its role inputs refer to the same operation. */
    protected final void finishModelSelection() {
        registerDemandIfAvailable();
        if (world != null)
            world.finishSelection();
    }

    boolean isWorldPlayer() {
        return world != null && world.isWorldPlayer();
    }

    private void syncWorldModelUse() {
        if (world != null)
            FrameEffects.publish(world::reconcileWorldModelUse);
    }

    public final boolean skipRetiredRender() {
        if (!lifecycle.isRetired())
            return false;
        if (!retiredRenderReported) {
            retiredRenderReported = true;
            com.elfmcys.ysm.YesSteveModel.LOGGER.warn("Skipped retired animation subject {}", entity.getId());
        }
        return true;
    }

    public final @Nullable ResourceRequest installedResourceRequest() {
        lifecycle.assertStateAccess();
        return modelBinding.installedRequest();
    }

    public final @Nullable ModelContent installedResourceContent() {
        lifecycle.assertStateAccess();
        return modelBinding.installedContent();
    }

    protected final boolean installIndependentReady(ResourceRequest request, ResourceLease lease) {
        final FrameInstallation candidate;
        try {
            lifecycle.rejectRecursiveCall();
            var key = request.modelId() instanceof PublishedModelId.Model model ? model.hash() : null;
            var operation = new Object();
            modelBinding.select(key, request.targetId(), request.requestedTexture(), operation);
            candidate = new FrameInstallation(request, operation, modelBinding.content(request.modelId()),
                this::prepareRoleInstallation, lease, false);
        } catch (RuntimeException | Error failure) {
            throwCleanupFailure(attemptCleanup(failure, () -> EntityModelBinding.releaseWorldLease(lease)));
            throw failure;
        }
        try (candidate) {
            return candidate.install(this) == InstallationResult.INSTALLED;
        }
    }

    public final @Nullable FrameEffects.Producer selectionProducer() {
        var operation = modelBinding.installedSelectionOperation();
        var installation = projectionIdentity();
        if (installation == null || operation == null)
            return null;
        return new FrameEffects.Producer(
            () -> canAdoptProjection(installation) && modelBinding.installedSelectionOperation() == operation,
            arguments -> ClientModelActions.emitMolangSync(this, operation, arguments),
            () -> ClientModelActions.reportAnimationStopped(this, operation));
    }

    public final Object selectionOperation() {
        return modelBinding.selectionOperation();
    }

    public final @Nullable Object installedSelectionOperation() {
        lifecycle.assertStateAccess();
        return modelBinding.installedSelectionOperation();
    }

    public final boolean installedForSelection(Object operation) {
        lifecycle.assertStateAccess();
        return !lifecycle.isEndingUse() && modelBinding.installedForSelection(operation);
    }

    protected final String selectedTexture() {
        return modelBinding.selectedTexture();
    }

    @Override
    public final Throwable failure(ResourceRequest request) {
        lifecycle.assertStateAccess();
        return modelBinding.failure(request);
    }

    /**
     * Attempts installation in the current idle window without waiting for a task.
     *
     * <p>
     * Ensures: INSTALLED means that publication committed. A later observer failure does not undo publication.
     *
     * <p>
     * Failure: BUSY leaves the lease with the caller, including when a task finished but remains unjoined. An entered
     * attempt can return STALE or REJECTED. Required-default installation failures retain their exceptional boundary.
     *
     * <p>
     * Ownership: every entered attempt consumes the lease, including rejection and failure. The installed holder owns
     * the lease after publication; otherwise the attempt closes the lease.
     *
     * <p>
     * Seam: implements [installation publication](docs/architecture/animation/entity-lifecycle.md#安装发布结果).
     *
     * @param request the exact selected request to accept
     * @param lease the caller-owned lease for this attempt
     * @param fallback whether the request is the selected fallback
     * @param full whether the selection requires FULL preparation
     * @return the publication or refusal result
     */
    @Override
    public final InstallationResult install(ResourceRequest request, ResourceLease lease, boolean fallback,
        boolean full, Object operation) {
        if (selectionOperation() != operation) {
            lease.close();
            return InstallationResult.STALE;
        }
        return install(request, lease, fallback, full);
    }

    public final InstallationResult install(ResourceRequest request, ResourceLease lease, boolean fallback,
        boolean full) {
        return lifecycle.tryInstallation(() -> {
            var current = assignment();
            if (!current.permitted() || !request.equals(fallback ? current.fallback() : current.request())) {
                lease.close();
                return InstallationResult.STALE;
            }
            var result = acceptInstallation(request, lease, fallback, full, traceContext(),
                fallback && demandScope != null && demandScope.failure() != null);
            if (result == InstallationResult.INSTALLED && demandScope != null)
                demandScope.reportInstalledUse(modelBinding.installedRequest());
            return result;
        }).orElse(InstallationResult.BUSY);
    }

    protected final void installReadyForPreview(ResourceRequest request, ResourceLease lease) {
        lifecycle.rejectRecursiveCall();
        waitForAsyncUpdate();
        updateModelHash(request.modelId() instanceof PublishedModelId.Model model ? model.hash() : null);
        modelBinding.installReadyForPreview(request, lease, modelBinding.factory(this), traceContext(), entity.getId());
    }

    private InstallationResult acceptInstallation(ResourceRequest request, ResourceLease lease, boolean fallback,
        boolean full, TraceContext trace, boolean acquisitionFailed) {
        return modelBinding.accept(request, lease, fallback, full, modelBinding.factory(this), trace, entity.getId(),
            acquisitionFailed);
    }

    private static void reportCleanupFailure(Throwable failure) {
        com.elfmcys.ysm.YesSteveModel.LOGGER.warn("Entity role cleanup failed", failure);
    }

    protected final void rejectCandidateMutation() {
        lifecycle.rejectCandidateMutation();
    }

    protected final void rejectNewUse() {
        lifecycle.rejectCandidateMutation();
        if (lifecycle.isRetired())
            throw new IllegalStateException("Retired entity cannot be assigned");
    }

    protected final <R> R inCall(Supplier<R> operation) {
        return lifecycle.inCall(operation);
    }

    protected final Object installationIdentity() {
        return modelBinding.resourceHolder();
    }

    protected final boolean canConsumeInstallation(Object identity) {
        return identity != null && identity == modelBinding.resourceHolder() && canEvaluate()
            && isPresentationAllowed();
    }

    public final boolean canPrepare(RenderContext context) {
        return isPresentationAllowed() && canEvaluate() && (!isFakePlayer() || hasMatchingInstallation());
    }

    public final boolean canConsume(GeoRenderData data, RenderContext context) {
        return outputs.canConsume(data, context);
    }

    public final BlockReason getConsumptionBlockReason(GeoRenderData data, RenderContext context) {
        var reason = getPreparationBlockReason(context);
        return reason != BlockReason.NONE ? reason
            : canConsume(data, context) ? BlockReason.NONE : BlockReason.STALE_RESULT;
    }

    /** The callback borrows this exact result until return; recursive draws are rejected. */
    public final boolean consumePrepared(GeoRenderData data, java.util.function.Predicate<GeoRenderData> consumer) {
        if (data == null)
            return false;
        waitForAsyncUpdate();
        return inDrawBorrow(() -> outputs.consume(data, consumer));
    }

    protected EntityExpressionRuntime.ProjectionSink prepareLocalProjection() {
        return (delta, finalWindow) -> {
            onNormalRoamingChanges(delta);
            return true;
        };
    }

    /** Completes ordered owner inputs before ordinary animation can borrow this installation. */
    protected void prepareStateInputs() {}

    protected boolean hasDeferredStateInputs() {
        return false;
    }

    protected Supplier<EntityExpressionRuntime.ProjectionSink> captureWorldProjection() {
        return this::prepareLocalProjection;
    }

    final void prepareTransientWork() {
        if (canEvaluate())
            modelBinding.session().processor().prepareTransientWork();
    }

    final void prepareEvaluation(Supplier<EntityExpressionRuntime.ProjectionSink> projection) {
        if (!canEvaluate())
            return;
        expressionRuntime.prepareExecution();
        animation.localProjection = projection.get();
    }

    protected final <R> R inDrawBorrow(Supplier<R> operation) {
        return lifecycle.inDraw(operation);
    }

    /**
     * Reports outstanding execution authority, including completed work that has not been joined.
     *
     * @return a current observation, not a reservation for a later operation
     */
    public final boolean hasPendingUpdate() {
        return lifecycle.hasTask();
    }

    protected final void assertExecutionStateAccess() {
        lifecycle.assertStateAccess();
    }

    protected final void assertPublicMutationAccess() {
        lifecycle.rejectCandidateMutation();
    }

    /** Reserves the owner's private state before submitting this card to the frame. */
    public final GuiTask reserveGuiTask() {
        lifecycle.rejectRecursiveCall();
        if (resourcePurpose() != ModelResourcePurpose.GUI)
            throw new IllegalStateException("Only a GUI entity can reserve GUI execution");
        var task = new GuiTask();
        lifecycle.reserveGuiTask(task);
        return task;
    }

    /**
     * One frame's assignment and execution permit. The frame rejects unsubmitted work or runs it once, then completes
     * it on the main thread after all jobs exit. Even inline work has no public lifecycle or draw access.
     */
    public final class GuiTask {
        private final Object previousInstallation = modelBinding.resourceHolder();
        private final TraceContext trace = traceContext().withGui();
        private final Assignment assignment = assignment();
        private final boolean acquisitionFailed = demandScope != null && demandScope.failure() != null;

        private GuiTask() {}

        public void run(Runnable operation) {
            lifecycle.runGuiTask(this, () -> {
                try (var ignored = StorageTrace.use(trace)) {
                    operation.run();
                }
            });
        }

        /** Transfers the lease only inside this task's installation window. The card closes any unused candidate. */
        public void install(EntityModelDemand.ReadyCandidate ready) {
            lifecycle.inTaskExecution(this, () -> {
                var operation = ready.operation();
                if (isRunRequired() && !lifecycle.isEndingUse() && assignment.operation() == operation
                    && modelBinding.selectionOperation() == operation && assignment.permitted()
                    && ready.request().equals(ready.fallback() ? assignment.fallback() : assignment.request()))
                    acceptInstallation(ready.request(), ready.takeLease(), ready.fallback(), false, trace,
                        acquisitionFailed);
                return null;
            });
        }

        /** The returned pose borrows this installation and is consumable only after the frame hands it back. */
        public @Nullable GeoRenderData update(float partialTicks, RenderContext context) {
            return lifecycle.inTaskExecution(this, () -> {
                prepareStateInputs();
                prepareTransientWork();
                prepareEvaluation(AnimatableEntity.this::prepareLocalProjection);
                var resolved = resolveRenderContext(context);
                try {
                    return lifecycle.inCall(() -> animation.computePose(partialTicks, resolved, null, true));
                } catch (OutOfMemoryError failure) {
                    outputs.invalidate();
                    return null;
                }
            });
        }

        public void reject() {
            lifecycle.releaseGuiTask(this);
        }

        public void complete(Throwable failure) {
            Throwable cleanup = null;
            try {
                lifecycle.completeGuiTask(this, failure);
            } catch (RuntimeException | Error error) {
                cleanup = error;
            }
            try {
                finishProjections(true);
            } catch (RuntimeException | Error error) {
                cleanup = EntityExecutionLifecycle.appendGuiFailure(cleanup, error);
            }
            var installed = modelBinding.resourceHolder();
            if (installed != previousInstallation) {
                if (installed != null)
                    cleanup = attemptCleanup(cleanup, installed.lease()::recordDelivery);
                if (demandScope != null) {
                    cleanup =
                        attemptCleanup(cleanup, () -> demandScope.reportInstalledUse(modelBinding.installedRequest()));
                    cleanup =
                        attemptCleanup(cleanup, () -> demandScope.observeInstallation(modelBinding.installedRequest()));
                }
            }
            throwCleanupFailure(cleanup);
        }
    }

    /** Stable installation routing; this identity does not grant access to its mutable state. */
    public final Object projectionIdentity() {
        return modelBinding.resourceHolder();
    }

    public final boolean canAdoptProjection(Object identity) {
        return lifecycle.canAdoptProjection() && identity != null && identity == modelBinding.resourceHolder()
            && canEvaluate();
    }

    /**
     * Retains this owner once for the open world invocation, before submission or synchronous projection adoption.
     *
     * <p>
     * Requires: the caller uses the main thread inside an open invocation. Registration lasts through all task and
     * final projection handoffs, including reset and retirement.
     */
    public final void retainForAnimationInvocation() {
        if (!invocationRetained) {
            AnimationParallelTicker.retainForFinalProjection(this);
            invocationRetained = true;
        }
    }

    /** Requires the coordinator's main-thread drain of all tasks and final projections to have completed. */
    public final void releaseAnimationInvocation() {
        invocationRetained = false;
    }

    public final void finishProjections(boolean finalWindow) {
        lifecycle.assertMainThread();
        if (!finalWindow && AnimationParallelTicker.isInvocationActive())
            retainForAnimationInvocation();
        if (!lifecycle.hasTask())
            expressionRuntime.adoptProjections(finalWindow);
    }

    /**
     * Joins ordinary work before returning private-state access and adopting eligible projections.
     *
     * <p>
     * Execution: the main-thread call can block. Task completion includes the task's finally blocks. Interruptions do
     * not release the owner early; the method restores the interrupt flag after the wait. The GUI frame returns its own
     * reservations after its batch barrier.
     */
    public final void waitForAsyncUpdate() {
        waitForUpdate(false);
    }

    /**
     * Joins ordinary animation for an entity render, executing the original task if it is still queued. All task and
     * projection handoff obligations remain the same as {@link #waitForAsyncUpdate()}.
     */
    public final void waitForRenderUpdate() {
        waitForUpdate(true);
    }

    private void waitForUpdate(boolean forRender) {
        lifecycle.assertPublicAccess();
        if (lifecycle.hasTask())
            world.await(forRender);
    }

    private void handleAsyncFailure(Throwable failure) {
        if (failure instanceof FailedExtract failedExtract)
            handleFailedExtract(failedExtract);
        else if (failure instanceof FailedUse failedUse)
            handleFailedUse(failedUse);
        else if (failure instanceof ExecutionFailure expressionFailure)
            handleExpressionFailure(expressionFailure);
        else if (failure instanceof Error error)
            throw error;
        else if (failure instanceof RuntimeException runtime)
            throw runtime;
        else if (failure != null)
            throw new IllegalStateException("Entity animation task failed", failure);
    }

    private void handleFailedExtract(FailedExtract failure) {
        if (modelBinding.resourceHolder() != failure.installation)
            return;
        if (modelBinding.isIntrinsicDefault())
            throw (RuntimeException)failure.getCause();
        // The logical round has already committed; ending its runtime would discard pending projections.
        com.elfmcys.ysm.YesSteveModel.LOGGER.warn("Entity output extraction failed for {}",
            failure.installation.model.modelPath(), failure);
    }

    private void handleFailedUse(FailedUse failure) {
        if (world != null) {
            world.handleAnimationFailure(failure.installation, (RuntimeException)failure.getCause());
            return;
        }
        var notice = modelBinding.rejectActiveInstallation(failure.installation, (RuntimeException)failure.getCause());
        lifecycle.endUse();
        if (notice == null)
            return;
        com.elfmcys.ysm.YesSteveModel.LOGGER.error("Entity component lifecycle failed for {}", notice.modelPath(),
            failure);
        if (notice.intrinsicDefault())
            throw notice.cause();
        modelBinding.reportFailure(notice, fallbackRenderTargetId() != null);
        if (isAssigned())
            registerDemandIfAvailable();
    }

    public final void setDebugInfo(@Nullable DebugInfo debugInfo) {
        waitForAsyncUpdate();
        this.debugInfo = debugInfo;
        if (hasInstalledModel())
            modelBinding.session().processor().setDebugInfo(debugInfo);
    }

    final AnimationSession requireSession() {
        lifecycle.assertStateAccess();
        var session = modelBinding.session();
        if (session == null || lifecycle.isEndingUse())
            throw new IllegalStateException("Entity has no usable installation");
        return session;
    }
}
