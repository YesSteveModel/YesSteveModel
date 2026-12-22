package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.capability.PlayerAnimatableCapability;
import com.elfmcys.ysm.client.animation.AnimationParallelTicker;
import com.elfmcys.ysm.client.animation.FrameEffects;
import com.elfmcys.ysm.client.animation.VehicleFrame;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator.Assignment;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator.InstallationResult;
import com.elfmcys.ysm.client.event.RegisterEntityRenderersEvent;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController;
import com.elfmcys.ysm.client.physics.debug.PhysicsObservation;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameCoordinator;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.geckolib3.geo.GeoRenderData;
import com.elfmcys.ysm.geckolib3.geo.PhysicsRenderRoot;
import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import com.elfmcys.ysm.geckolib3.geo.RiderPose;
import com.elfmcys.ysm.mixin.client.LivingEntityAccessor;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.domain.RenderTargetIds;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.model.service.ClientModelService;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.util.CleanupFailures;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import static com.elfmcys.ysm.util.CleanupFailures.attemptCleanup;
import static com.elfmcys.ysm.util.CleanupFailures.throwCleanupFailure;

/**
 * Coordinates a registered world subject's presentation, frame admission and return to the main thread.
 *
 * <p>
 * Execution: only the admitted task borrows the owner's private state until its get. Cross-owner effects wait for the
 * entire invocation to drain. The main thread can also prepare an unscheduled pass synchronously.
 *
 * <p>
 * Seam: implements [world task handoff](docs/architecture/animation/entity-lifecycle.md#执行权与任务交接).
 */
public final class WorldEntityUpdates {
    /** Values only. The binding token is opaque and confers no resource ownership. */
    public record EffectObservation(long invocation, Object binding, EffectSettings settings, EffectSnapshot sample,
        boolean hasEmissive, boolean local) {
    }

    int effectSubject() {
        if (!joined)
            return 0;
        if (owner instanceof PlayerAnimatableCapability player)
            return player.isLocalPlayer() ? EffectSettings.SELF : EffectSettings.OTHER;
        return owner instanceof CustomVehicleEntity ? EffectSettings.VEHICLE
            : owner instanceof CustomProjectileEntity ? EffectSettings.PROJECTILE : 0;
    }

    boolean carriesWorldUpdate(RenderContext pass, @Nullable PlayerPoses.Request request, boolean capture) {
        return !capture && AnimationParallelTicker.isInvocationActive()
            && (request == null ? !isWorldPlayer() && (pass.isWorldBody() || PlayerPoses.Request.sharedShadow(pass))
                : request.carriesWorldUpdate(pass));
    }

    /** Render thread after joining this owner. Never recovers a prior invocation from an unchanged animation time. */
    public @Nullable EffectObservation observedEffects() {
        if (owner.lifecycle.hasTask() || !owner.canEvaluate() || !owner.isPresentationAllowed())
            return null;
        var result = owner.modelBinding.session().observation;
        return result != null && result.invocation == AnimationParallelTicker.worldInvocation()
            && result.binding == owner.installationIdentity()
            && EffectSettings.current().retainsSubject(result.settings, effectSubject())
            && (!result.local || owner.entity == Minecraft.getInstance().player) ? result : null;
    }

    void revokeEffects() {
        owner.modelBinding.revokePresentation();
        var session = owner.modelBinding.session();
        if (session != null && session.effects != null) {
            session.effects.configure(EffectSettings.current(), false);
            session.observation = null;
        }
    }

    /** Unlike a new observation in a nested world call, even a temporary player block revokes old deliveries. */
    public EffectPresentation presentation() {
        return owner.modelBinding.presentation(effectSubject());
    }

    public boolean canConsumeEffects(Object binding, boolean local) {
        return !owner.lifecycle.hasTask() && owner.isActive() && owner.canConsumeInstallation(binding)
            && (!local || owner.entity == Minecraft.getInstance().player);
    }

    private final AnimatableEntity<?> owner;
    private final WorldInstallationSchedule schedule;
    private boolean joined;
    private boolean registered;
    private @Nullable WorldTarget worldTarget;
    // Workers receive the captured event. Only the main thread observes newer teleports during a task.
    @Nullable
    PlayerPhysicsSession.Discontinuity physicsEvent;

    WorldEntityUpdates(AnimatableEntity<?> owner) {
        this.owner = owner;
        int period = owner instanceof PlayerAnimatableCapability
            ? owner.entity instanceof net.minecraft.client.player.LocalPlayer ? 0 : 4 : 1;
        schedule = new WorldInstallationSchedule(period, period == 0 ? 0 : ThreadLocalRandom.current().nextInt(101));
    }

    public void join() {
        owner.rejectNewUse();
        if (joined)
            return;
        joined = true;
        if (isWorldPlayer() && owner.entity instanceof net.minecraft.client.player.LocalPlayer) {
            if (!owner.isAssigned())
                owner.modelBinding.requestBuiltinDefault();
            installWorldIntrinsic();
            alignWorldBody();
        }
        registerDemandIfAvailable();
    }

    void clearTarget() {
        worldTarget = null;
    }

    boolean canInstall() {
        return joined && demandAllowed();
    }

    void registerDemandIfAvailable() {
        if (!joined || !owner.isAssigned())
            return;
        if (!registered) {
            registered = true;
            FrameEffects.publish(() -> {
                if (owner.isAssigned())
                    AnimationParallelTicker.add(owner);
                else
                    registered = false;
            });
        }
        if (!demandAllowed() || owner.demandScope != null && !owner.demandScope.isClosed())
            return;
        FrameEffects.publish(this::registerWorldDemand);
    }

    private void registerWorldDemand() {
        if (!joined || !demandAllowed())
            return;
        owner.registerDemand();
        if (owner.demandScope != null)
            owner.demandScope.useWorldInstallation();
    }

    void finishSelection() {
        if (isWorldPlayer() && owner.modelBinding.resourceHolder() == null) {
            var request = assignment().request();
            if (request == null || request.modelId().isIntrinsicDefault()
                || !ClientModelService.instance().hasReadyForEntity(request)) {
                owner.lifecycle.tryInstallation(() -> {
                    installWorldIntrinsic();
                    return true;
                });
            }
        }
    }

    boolean demandAllowed() {
        return owner.isAssigned() && (isWorldPlayer() || owner.presentationPermission());
    }

    boolean isWorldPlayer() {
        return joined && owner instanceof PlayerAnimatableCapability;
    }

    private boolean serverAssignedWorldModel() {
        return !(owner instanceof PlayerAnimatableCapability player && player.isLocalPlayer());
    }

    void reconcileWorldModelUse() {
        owner.modelBinding.syncWorldUse(serverAssignedWorldModel());
    }

    Assignment assignment() {
        var target = !owner.modelBinding.permitsWorldAcquisition(serverAssignedWorldModel()) ? null
            : isWorldPlayer() ? owner.requestedRenderTargetId() : worldTarget().target();
        var input = owner.modelBinding.assignment(target, owner.requestedTextureName(), owner.fallbackRenderTargetId(),
            owner.resourceDemandMode(), owner.resourcePurpose(), owner.resourceSubjectType());
        return new Assignment(input.request(), input.fallback(), input.mode(), demandAllowed(), input.operation());
    }

    private WorldTarget worldTarget() {
        var operation = owner.selectionOperation();
        var content = owner.modelBinding.desiredContent();
        var target = worldTarget;
        if (target == null || target.operation() != operation || target.content() != content) {
            target = new WorldTarget(operation, content, content == null ? null : owner.requestedRenderTargetId());
            worldTarget = target;
        }
        return target;
    }

    private record WorldTarget(Object operation, @Nullable ModelContent content, @Nullable String target) {
    }

    /** Applies current authority and display gates before a read-only world draw or passenger sample. */
    public void refreshPresentation() {
        if (joined && owner.isAssigned()) {
            owner.lifecycle.rejectRecursiveCall();
            owner.waitForRenderUpdate();
            applyWorldPresentation();
        }
    }

    boolean applyWorldPresentation() {
        if (!joined || !owner.isAssigned())
            return false;
        if (!demandAllowed()) {
            if (owner.modelBinding.resourceHolder() != null || owner.demandScope != null) {
                retainWorldCleanup();
                owner.lifecycle.endUse();
            }
            return false;
        }
        owner.modelBinding.captureSessionRestriction();
        var hash = owner.getModelHash();
        boolean serverAssigned = serverAssignedWorldModel();
        boolean denied = owner.modelBinding.restrictedToIntrinsic() || owner.modelBinding.worldUseDenied(serverAssigned)
            || owner.modelBinding.textureUnavailable();
        if (!denied && !isWorldPlayer() && owner.modelBinding.permitsWorldAcquisition(serverAssigned)) {
            var target = worldTarget();
            denied = target.content() != null && target.target() == null;
        }
        if (!denied && owner.demandScope != null && owner.demandScope.failure() != null) {
            var input = assignment();
            var request = input.request();
            denied = request != null && owner.demandScope.failed(request, input.operation());
        }
        if (denied || isWorldPlayer() && hash == null) {
            replaceWithWorldBaseline();
        }
        registerDemandIfAvailable();
        return !denied;
    }

    private void retainWorldCleanup() {
        if (AnimationParallelTicker.isInvocationActive())
            owner.retainForAnimationInvocation();
    }

    private void replaceWithWorldBaseline() {
        Throwable failure = null;
        if (owner.modelBinding.resourceHolder() != null
            && (!isWorldPlayer() || !owner.modelBinding.isIntrinsicDefault()) || owner.lifecycle.isEndingUse()) {
            retainWorldCleanup();
            failure = attemptCleanup(null, owner.lifecycle::endUse);
        }
        if (isWorldPlayer() && owner.isAssigned() && owner.modelBinding.resourceHolder() == null) {
            retainWorldCleanup();
            failure = attemptCleanup(failure, () -> owner.lifecycle.tryInstallation(() -> {
                installWorldIntrinsic();
                alignWorldBody();
                return true;
            }));
        }
        throwCleanupFailure(failure);
    }

    public void forceWorldIntrinsic() {
        owner.rejectCandidateMutation();
        owner.waitForAsyncUpdate();
        if (isWorldPlayer())
            replaceWithWorldBaseline();
    }

    private void installWorldIntrinsic() {
        var service = ClientModelService.instance();
        var request = service.defaultResourceRequest(RenderTargetIds.PLAYER, owner.resourcePurpose(),
            owner.resourceSubjectType());
        var role = owner.captureWorldRole(request);
        var content = owner.modelBinding.content(request.modelId());
        try (var candidate = new FrameInstallation(request, owner.selectionOperation(), content, role,
            service.getOrStart(request, WorkPriority.LOCAL_PLAYER), true)) {
            if (candidate.install(owner) != InstallationResult.INSTALLED)
                throw new IllegalStateException("Required player installation was rejected");
        }
    }

    private @Nullable FrameInstallation admitWorldUpdate(float partialTicks, RenderContext context) {
        boolean allowed = applyWorldPresentation();
        if (!joined || !owner.isRunRequired())
            return null;
        FrameInstallation candidate = null;
        if (!context.offScreen()
            && (context.level() || context.irisShadow() || context.firstPersonMod() || context.inventory()
                || context.paperDoll())
            && schedule.check(AnimationParallelTicker.worldFrame(), owner.entity.tickCount, partialTicks,
                owner.determineImmutableContext(context), context.isWorldBody() && hasPausedTextureChange())
            && allowed) {
            var input = assignment();
            var request = input.request();
            if (request != null && !owner.modelBinding.matches(request, true)
                && owner.modelBinding.failure(request) == null) {
                var service = ClientModelService.instance();
                var content = owner.modelBinding.content(request.modelId());
                var lease = service.findReadyForEntity(request).orElse(null);
                if (lease != null) {
                    try {
                        candidate = new FrameInstallation(request, input.operation(), content,
                            owner.captureWorldRole(request), lease, false);
                    } catch (RuntimeException | Error failure) {
                        throwCleanupFailure(attemptCleanup(failure, () -> EntityModelBinding.releaseWorldLease(lease)));
                    }
                }
            }
        }
        if (candidate == null && isWorldPlayer() && owner.modelBinding.resourceHolder() == null)
            installWorldIntrinsic();
        return candidate;
    }

    private boolean hasPausedTextureChange() {
        if (!isWorldPlayer() || !Minecraft.getInstance().isPaused())
            return false;
        var installed = owner.modelBinding.installedRequest();
        return installed != null && installed.modelId() instanceof PublishedModelId.Model model
            && model.hash().equals(owner.modelBinding.modelHash())
            && installed.targetId().equals(owner.requestedRenderTargetId())
            && !installed.requestedTexture().equals(owner.requestedTextureName());
    }

    void handleAnimationFailure(@Nullable ResourceHolder exact, RuntimeException failure) {
        var notice = owner.modelBinding.rejectActiveInstallation(exact, failure);
        if (notice == null)
            return;
        retainWorldCleanup();
        if (notice.intrinsicDefault()) {
            throwCleanupFailure(attemptCleanup(failure, owner.lifecycle::endUse));
            return;
        }
        com.elfmcys.ysm.YesSteveModel.LOGGER.error("World animation failed for {}", notice.modelPath(), failure);
        var cleanup = attemptCleanup(null, this::replaceWithWorldBaseline);
        cleanup = attemptCleanup(cleanup,
            () -> FrameEffects.publish(() -> owner.modelBinding.reportFailure(notice, isWorldPlayer())));
        throwCleanupFailure(cleanup);
    }

    void preparePass(float partialTicks, RenderContext context) {
        try (var candidate = admitWorldUpdate(partialTicks, context)) {
            if (candidate != null
                && (candidate.install(owner) == InstallationResult.REJECTED || owner.lifecycle.isEndingUse()))
                replaceWithWorldBaseline();
        }
    }

    @Nullable
    PlayerPoses.Request capturePass(float partialTicks, RenderContext pass) {
        if (!isWorldPlayer() || !owner.canEvaluate())
            return null;
        PhysicsLodScheduler.observeEnabled();
        var installed = owner.modelBinding.installed();
        var poses = installed.session().poses;
        var info = installed.resourceHolder().model.info();
        boolean localFirstPerson = pass.irisShadow() && owner.entity == Minecraft.getInstance().player
            && Minecraft.getInstance().options.getCameraType().isFirstPerson();
        var source = PlayerPoseSource.select(pass, localFirstPerson, info.individualExtraPlayerUpdate(),
            info.individualShadowPlayerUpdate());
        if (source == null) {
            if (PhysicsLodScheduler.epoch() == null)
                poses.suspend();
            return null;
        }
        return capturePlayerFrame(partialTicks, source, poses.slot(source).physics, false, null);
    }

    /**
     * Requires: the main thread schedules this owner once in the open world invocation. The original task keeps
     * exclusive access until the corresponding get, including when a renderer takes it out of the queue.
     */
    public void submit(float partialTicks) {
        submit(partialTicks, null, null, null);
    }

    public void submit(float partialTicks, @Nullable VehicleTaskGroup group, @Nullable VehicleFrame vehicle,
        @Nullable VehicleFrame.Seat seat) {
        if (!AnimationParallelTicker.isInvocationActive())
            throw new IllegalStateException("Asynchronous animation requires a world invocation");
        owner.lifecycle.rejectRecursiveCall();
        owner.waitForAsyncUpdate();
        var context = RenderContext.levelImmutable();
        var candidate = admitWorldUpdate(partialTicks, context);
        if (candidate == null && !owner.canEvaluate())
            return;
        Supplier<EntityExpressionRuntime.ProjectionSink> projection;
        PlayerPoses.Request frame;
        try {
            if (candidate == null)
                owner.prepareStateInputs();
            if (candidate == null && !owner.canEvaluate())
                return;
            owner.prepareTransientWork();
            projection = owner.captureWorldProjection();
            frame = isWorldPlayer() ? capturePlayerFrame(partialTicks, PlayerPoseSource.WORLD, physics(),
                candidate != null && candidate.hasPhysics(), seat) : null;
        } catch (RuntimeException | Error failure) {
            throwCleanupFailure(candidate == null ? failure : attemptCleanup(failure, candidate::close));
            throw failure;
        }
        try {
            owner.retainForAnimationInvocation();
            boolean riding = seat != null && seat.needsPose();
            boolean matched = vehicle != null && candidate == null && owner.hasMatchingInstallation();
            var submitted =
                owner.lifecycle.submit(FrameEffects.borrowValue(() -> owner.lifecycle.inWorldExecution(() -> {
                    boolean matching = matched;
                    if (candidate != null) {
                        try (candidate) {
                            var result = candidate.install(owner);
                            if (result == InstallationResult.REJECTED)
                                return this::finishRejected;
                            // A stale candidate can leave the previous vehicle running without a matching seat.
                            matching = result == InstallationResult.INSTALLED;
                        }
                    }
                    if (!owner.canEvaluate())
                        return null;
                    if (owner.hasDeferredStateInputs())
                        return () -> resume(partialTicks, context, projection);
                    owner.prepareEvaluation(projection);
                    var request = riding ? frame.withRoot(seat.finishRoot()) : frame;
                    var output = owner.lifecycle
                        .inCall(() -> owner.animation.computePose(partialTicks, context, request, false));
                    if (vehicle != null && output != null)
                        vehicle.publish(output.modelState, matching);
                    if (output != null) {
                        Object binding = output.installation;
                        return () -> finishJoinedPose(binding);
                    }
                    return null;
                })), vehicle != null || riding ? group : null, vehicle != null);
            if (!submitted && candidate != null)
                candidate.close();
        } catch (RuntimeException | Error failure) {
            throwCleanupFailure(candidate == null ? failure : attemptCleanup(failure, candidate::close));
        }
    }

    private void finishRejected() {
        replaceWithWorldBaseline();
        finishUpdate(null);
    }

    private void resume(float partialTicks, RenderContext context,
        Supplier<EntityExpressionRuntime.ProjectionSink> projection) {
        if (!owner.canEvaluate()) {
            finishUpdate(null);
            return;
        }
        // Deferred sync can retire an installation. Sample the current owner only after the drain.
        owner.updatePose(partialTicks, context, projection, false);
    }

    void await(boolean forRender) {
        Runnable continuation;
        try {
            continuation = forRender ? owner.lifecycle.awaitTaskForRender() : owner.lifecycle.awaitTask();
        } catch (RuntimeException | Error workerFailure) {
            try {
                if (!owner.lifecycle.hasTask())
                    finishJoined(null);
            } catch (RuntimeException | Error projectionFailure) {
                // An ordinary projection failure was historically the outward failure of a failed wait.
                throwCleanupFailure(workerFailure instanceof VirtualMachineError || workerFailure instanceof ThreadDeath
                    ? CleanupFailures.merge(workerFailure, projectionFailure)
                    : CleanupFailures.merge(projectionFailure, workerFailure));
            }
            throw workerFailure;
        }
        finishJoined(continuation);
    }

    // Reset and retirement deliberately use the raw lifecycle wait, discarding any unstarted continuation.
    private void finishJoined(@Nullable Runnable continuation) {
        if (continuation != null) {
            continuation.run();
            return;
        }
        finishJoinedPose(null);
    }

    private void finishJoinedPose(@Nullable Object binding) {
        if (owner.lifecycle.isEndingUse())
            replaceWithWorldBaseline();
        finishUpdate(binding);
    }

    private void alignWorldBody() {
        if (joined && owner instanceof PlayerAnimatableCapability player && player.isLocalPlayer())
            RegisterEntityRenderersEvent.alignFirstPersonArm(player);
    }

    void finishUpdate(@Nullable Object successfulBinding) {
        var selection = PhysicsDebugController.tokenFor(owner);
        if (selection != null) {
            if (hasPhysicsDebugSelection(selection))
                finishObservation(selection);
            else
                PhysicsDebugController.replaced(owner);
        }
        var failure = attemptCleanup(null, this::alignWorldBody);
        boolean finalWindow = !AnimationParallelTicker.isInvocationActive();
        throwCleanupFailure(attemptCleanup(failure, () -> owner.finishProjections(finalWindow)));
        if (!finalWindow && owner.canConsumeInstallation(successfulBinding)) {
            var session = owner.modelBinding.session();
            if (session.effects == null)
                return;
            var settings = EffectSettings.current();
            session.effects.configure(settings, true);
            var sampled = session.effects.sampledSettings();
            if (sampled == null)
                return;
            boolean emissive =
                settings.retains(sampled, EffectSettings.Feature.LIGHT) && owner.getModelRenderTarget().hasEmissive();
            var snapshot = session.effects.observe(emissive);
            if (snapshot != null) {
                session.observation = new EffectObservation(AnimationParallelTicker.worldInvocation(),
                    successfulBinding, sampled, snapshot, emissive, effectSubject() == EffectSettings.SELF);
                if (session.observation.local()) {
                    var frame = EffectsFrameCoordinator.current();
                    if (frame != null) {
                        var holder = owner.modelBinding.resourceHolder();
                        frame.local(owner, session.observation, holder.model, holder.lease(), settings);
                    }
                }
            }
        }
    }

    public @Nullable Vec3 physicsDiscontinuityTarget(double x, double y, double z, LivingEntityAccessor interpolation) {
        owner.lifecycle.assertMainThread();
        if (PlayerPhysicsSession.longJump(owner.entity.distanceToSqr(x, y, z)))
            return new Vec3(x, y, z);
        var event = physicsEvent;
        var previous = event == null ? null : event.remoteTarget();
        if (previous != null && interpolation.ysm$remainingLerpSteps() > 0 && hasLerpTarget(interpolation, previous)
            && owner.entity.distanceToSqr(previous) > 1E-12 && previous.distanceToSqr(x, y, z) > 1E-12)
            return new Vec3(x, y, z);
        return null;
    }

    public void acceptPhysicsDiscontinuity(@Nullable Vec3 target) {
        owner.lifecycle.assertMainThread();
        physicsEvent = new PlayerPhysicsSession.Discontinuity(target);
    }

    private static boolean hasLerpTarget(LivingEntityAccessor interpolation, Vec3 target) {
        return target.x == interpolation.ysm$lerpX() && target.y == interpolation.ysm$lerpY()
            && target.z == interpolation.ysm$lerpZ();
    }

    private PlayerPoses.Request capturePlayerFrame(float partialTicks, PlayerPoseSource source,
        @Nullable PlayerPhysicsSession current, boolean candidateHasPhysics, @Nullable VehicleFrame.Seat seat) {
        long id = AnimationParallelTicker.worldFrame();
        float actual = EntityAnimation.actualPartialTick(partialTicks);
        if (current == null && !candidateHasPhysics)
            return new PlayerPoses.Request(source, id, actual, null);

        var player = (Player)owner.entity;
        var level = player.level();
        var dimension = level.dimension().location();
        var event = physicsEvent;
        var epoch = PhysicsLodScheduler.epoch();
        boolean world = source == PlayerPoseSource.WORLD;
        boolean inventory = source == PlayerPoseSource.INVENTORY;
        var lod = world ? PhysicsLodScheduler.modeFor(owner) : PhysicsLodScheduler.LodMode.FULL;
        if (!inventory && !candidateHasPhysics && current != null) {
            var prior = current.processedFrame(id, dimension, event);
            if (prior != null && !prior.interpolating() && prior.epoch() == epoch && prior.lod() == lod)
                return new PlayerPoses.Request(source, id, actual, prior);
        }

        var position = new Vec3(Mth.lerp((double)partialTicks, player.xOld, player.getX()),
            Mth.lerp((double)partialTicks, player.yOld, player.getY()),
            Mth.lerp((double)partialTicks, player.zOld, player.getZ()));
        var target = event == null ? null : event.remoteTarget();
        boolean interpolating = false;
        if (target != null && position.distanceToSqr(target) > 1E-12) {
            var lerp = (LivingEntityAccessor)player;
            interpolating = hasLerpTarget(lerp, target)
                && (lerp.ysm$remainingLerpSteps() > 0 || player.distanceToSqr(target) <= 1E-12);
        }
        var vehicle = player.getVehicle();
        boolean seated = vehicle != null && vehicle.shouldRiderSit();
        float headYaw = Mth.rotLerp(partialTicks, player.yHeadRotO, player.yHeadRot);
        float yaw = EntityAnimation.bodyYaw(player, seated && !inventory ? vehicle : null, partialTicks, headYaw);
        PhysicsRenderRoot root = null;
        if (epoch != null && lod != PhysicsLodScheduler.LodMode.SUSPENDED
            && (candidateHasPhysics || current.canSample())) {
            if (inventory) {
                root = PhysicsRenderRoot.inventory(yaw);
            } else {
                var renderer = RegisterEntityRenderersEvent.getPlayerRenderer();
                if (seat != null) {
                    seat.prepare(renderer.captureRidingBody(player, position, yaw, partialTicks));
                } else {
                    var rider = vehicle == null ? RiderPose.NONE
                        : AnimationParallelTicker.captureRiderPose(player, partialTicks);
                    root = rider == RiderPose.NONE ? renderer.capturePhysicsRoot(player, position, yaw, partialTicks)
                        : renderer.captureRidingBody(player, position, yaw, partialTicks).finish(rider);
                }
            }
        }
        var input =
            new PlayerPhysicsSession.Frame(id, dimension, (double)level.getGameTime() + actual, event, interpolating,
                root, yaw, headYaw, seated, world ? PhysicsDebugController.tokenFor(owner) : null, lod, epoch);
        return new PlayerPoses.Request(source, id, actual, input);
    }

    private @Nullable PlayerPhysicsSession physics() {
        var session = owner.modelBinding.session();
        return session == null || session.poses == null ? null : session.poses.world.physics;
    }

    boolean canSamplePhysics() {
        if (!isWorldPlayer() || owner.lifecycle.hasTask() || !owner.canEvaluate())
            return false;
        var physics = physics();
        return physics != null && physics.canSample();
    }

    public @Nullable PhysicsModelProto startPhysicsDebug(Object selection) {
        owner.waitForAsyncUpdate();
        if (owner.lifecycle.isSealingUse() || !canSamplePhysics())
            return null;
        var definition = owner.modelBinding.resourceHolder().model.physics().binding().debugDefinition();
        if (definition != null)
            physics().startDebug(selection);
        return definition;
    }

    public void stopPhysicsDebug(Object selection) {
        // Revocation happened before this wait. The in-flight task owns the listener until its handoff.
        var failure = attemptCleanup(null, owner::waitForAsyncUpdate);
        throwCleanupFailure(attemptCleanup(failure, () -> releasePhysicsDebug(selection)));
    }

    /** Already joined. Never recursively wait while handing a registration back to the main thread. */
    public void releasePhysicsDebug(Object selection) {
        owner.lifecycle.assertStateAccess();
        if (hasPhysicsDebugSelection(selection)) {
            owner.modelBinding.session().poses.capture = null;
            physics().stopDebug(selection);
        }
    }

    public @Nullable PhysicsObservation.Header startPhysicsObservation(Object selection, UUID id) {
        if (!canObservePhysicsDebug(selection) || !canSamplePhysics())
            return null;
        var poses = owner.modelBinding.session().poses;
        if (poses.capture != null)
            return null;
        PhysicsObservation.Header header;
        try {
            header = PhysicsObservation.Header.read(owner.modelBinding.resourceHolder().model);
        } catch (RuntimeException failure) {
            YesSteveModel.LOGGER.warn("Cannot read the installed physics layout", failure);
            return null;
        }
        poses.capture = new PhysicsCapture(id, AnimationParallelTicker.worldFrame(), header);
        return header;
    }

    public void stopPhysicsObservation(UUID id) {
        var failure = attemptCleanup(null, owner::waitForAsyncUpdate);
        throwCleanupFailure(attemptCleanup(failure, () -> {
            owner.lifecycle.assertStateAccess();
            var session = owner.modelBinding.session();
            var poses = session == null ? null : session.poses;
            if (poses != null && poses.capture != null && poses.capture.id.equals(id))
                poses.capture = null;
        }));
    }

    private void finishObservation(Object selection) {
        var poses = owner.modelBinding.session().poses;
        var capture = poses.capture;
        if (capture == null)
            return;
        var receiver = PhysicsDebugController.receiverFor(owner, capture.id);
        var world = poses.world.physics;
        if (receiver != null) {
            var current = world.sampleIdentity(owner.entity.level().dimension().location(), physicsEvent,
                PhysicsLodScheduler.epoch());
            try {
                if (capture.handoff(current, receiver))
                    return;
            } catch (RuntimeException failure) {
                YesSteveModel.LOGGER.warn("Could not deliver physics observation", failure);
            }
        }
        poses.capture = null;
        PhysicsDebugController.finished(capture.id);
        if (world.hasDebugSelection(selection) && PhysicsDebugController.tokenFor(owner) != selection)
            world.stopDebug(selection);
    }

    private boolean hasPhysicsDebugSelection(Object selection) {
        var physics = physics();
        return physics != null && physics.hasDebugSelection(selection);
    }

    public boolean canObservePhysicsDebug(Object selection) {
        owner.lifecycle.assertMainThread();
        return !owner.lifecycle.hasTask() && !owner.lifecycle.isSealingUse() && hasPhysicsDebugSelection(selection)
            && owner.canEvaluate();
    }

    /** The HUD uses the last joined sample. A body draw also proves it borrows that exact sample. */
    public @Nullable PhysicsDebugSnapshot readPhysicsDebugSnapshot(Object selection, @Nullable GeoRenderData draw) {
        if (!canObservePhysicsDebug(selection))
            return null;
        var physics = physics();
        var sample = physics.sampleIdentity(owner.entity.level().dimension().location(), physicsEvent,
            PhysicsLodScheduler.epoch());
        if (sample == null || draw != null
            && (!owner.outputs.isBorrowed(draw) || draw.physicsSample != sample || !owner.canConsume(draw, draw.ctx)))
            return null;
        return physics.debugSnapshot();
    }

    public @Nullable NativePhysicsWorld.InvalidInputDiagnostic lastPhysicsInvalidInput(Object selection) {
        if (!canObservePhysicsDebug(selection))
            return null;
        return physics().lastInvalidInput();
    }

}
