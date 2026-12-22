package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.animation.FrameEffects;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator;
import com.elfmcys.ysm.client.demand.ModelResourceDemand;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.diagnostics.TraceCounter;
import com.elfmcys.ysm.expression.host.ExecutionFailure;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.resource.client.*;
import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.model.service.ClientModelService;
import com.elfmcys.ysm.model.session.client.ClientModelSession.RuntimePermission;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.session.client.state.ActivationSnapshot;
import com.elfmcys.ysm.util.CleanupFailures;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.jetbrains.annotations.Nullable;

/**
 * Owns complete installations and exact installation failures; candidates belong to the entity's demand owner.
 *
 * <p>
 * Execution: the caller holds the owner's installation window for acceptance, replacement, and release. This binding
 * does not join tasks or reserve that window for a later call.
 *
 * <p>
 * Ownership: the binding owns the lease through preparation. Detachment transfers shutdown to the entity root, which
 * retires the session and expression runtime before returning the holder's lease.
 *
 * <p>
 * Seam: implements [complete installation and replacement](docs/architecture/animation/entity-lifecycle.md#模型使用与完整安装)
 * and [installation publication](docs/architecture/animation/entity-lifecycle.md#安装发布结果).
 */
final class EntityModelBinding {
    private static final TraceCounter INSTALL_ALLOCATION_FAILURE =
        TraceCounter.error(TraceCategory.ENTITY, 64, "install_alloc");

    @FunctionalInterface
    interface ResourceFactory {
        /**
         * Prepares private state or borrows the current session for compatible activation. The binding retains
         * ownership of the target lease even if preparation fails.
         */
        @Nullable
        Candidate prepare(ModelRenderTarget target, boolean fallback);
    }

    record Candidate(AnimationSession session, Consumer<Publication> activate) {
    }

    record InstalledModel(ResourceHolder resourceHolder, ResourceRequest request, @Nullable ModelContent content,
        Object operation, boolean full, AnimationSession session) {
    }

    /** Activation can still reject the attempt until it publishes the complete installation. */
    final class Publication {
        private final InstalledModel next;
        private final BooleanSupplier currentLease;
        private Runnable abortSharedActivation;

        private Publication(InstalledModel next, BooleanSupplier currentLease) {
            this.next = next;
            this.currentLease = currentLease;
        }

        boolean current() {
            return next.operation() == selectionOperation() && currentLease.getAsBoolean();
        }

        /** From the first component callback onward, the old session cannot safely resume on failure. */
        void beginSharedActivation(Runnable abort) {
            abortSharedActivation = abort;
        }

        void publish() {
            revokePresentation();
            installed = next;
            requestRelation = null;
            installationFailure = null;
        }
    }

    interface ModelAccess {
        default boolean requiresIntrinsicDefault() {
            return false;
        }

        default RuntimePermission worldRuntimePermission(ModelId modelId, boolean serverAssigned) {
            return RuntimePermission.ALLOWED;
        }

        default @Nullable ClientModelSession worldModelSession() {
            return null;
        }

        default boolean remoteActivationFailed(ModelId modelId) {
            return false;
        }

        /** Owns the fixed bake profile and subject bindings used by this access. */
        default Object requestOwner() {
            return this;
        }

        /** Returns current immutable content; a declaration change publishes a different content identity. */
        @Nullable
        ModelContent content(ModelId modelId);

        default @Nullable ModelContent content(PublishedModelId modelId) {
            return modelId instanceof PublishedModelId.Model model ? content(model.hash()) : null;
        }

        default @Nullable ModelId builtinDefaultModelId() {
            return null;
        }

        ResourceRequest resourceRequest(ModelId modelId, String targetId, String textureName);

        ResourceRequest defaultResourceRequest(String targetId);

        default ResourceRequest resourceRequest(ModelId modelId, String targetId, String textureName,
            ModelResourcePurpose purpose, Class<?> subjectType) {
            var request = resourceRequest(modelId, targetId, textureName);
            return new ResourceRequest(request.modelId(), request.targetId(), request.requestedTexture(),
                request.bakeProfile(), request.expressionBinding(), purpose);
        }

        default ResourceRequest defaultResourceRequest(String targetId, ModelResourcePurpose purpose,
            Class<?> subjectType) {
            return defaultResourceRequest(targetId);
        }

        void reportActiveModelFailure(ModelContent content, boolean fallbackAvailable);

        default @Nullable ClientDemandCoordinator coordinator(LongSupplier clock) {
            return ClientModelService.current().map(ClientModelService::demands).orElse(null);
        }
    }

    private final ModelAccess models;
    private final LongSupplier clock;
    private ModelIntent intent;
    private @Nullable InstalledModel installed;
    private boolean restrictToIntrinsic;
    private @Nullable WorldUse worldUse;
    private @Nullable EffectPresentation presentation;
    private final Map<ResourceRequest, ContentFailure> rejectedInstallations = new HashMap<>();
    private Throwable installationFailure;
    private ModelResourcePurpose purpose = ModelResourcePurpose.FULL;
    private Class<?> subjectType;
    // Content fixes the manifest; local mutations clear this projection, and Catalog lookup detects
    // replacement/removal.
    private RequestRelation requestRelation;

    EntityModelBinding() {
        this(new ClientModelAccess());
    }

    EntityModelBinding(ModelAccess models) {
        this(models, () -> System.nanoTime() / 1_000_000L);
    }

    EntityModelBinding(ModelAccess models, LongSupplier clock) {
        this.models = Objects.requireNonNull(models);
        this.clock = Objects.requireNonNull(clock);
    }

    @Nullable
    ClientDemandCoordinator coordinator() {
        return models.coordinator(clock);
    }

    void updateModelHash(@Nullable ModelId hash) {
        updateModelHash(hash, "player", "");
    }

    void updateModelHash(@Nullable ModelId hash, String targetId, String texture) {
        var operation = intent == null || !Objects.equals(intent.modelId(), hash) ? new Object() : intent.operation();
        select(hash, targetId, texture, operation);
    }

    void select(@Nullable ModelId hash, String targetId, String texture, Object operation) {
        var next = new ModelIntent(hash, targetId, texture, Objects.requireNonNull(operation));
        if (!next.equals(intent)) {
            requestRelation = null;
            intent = next;
            installationFailure = null;
        }
    }

    Object selectionOperation() {
        return intent == null ? null : intent.operation();
    }

    String selectedTexture() {
        return intent == null ? "" : intent.textureName();
    }

    void requestBuiltinDefault() {
        select(null, "player", "", new Object());
    }

    boolean isAssigned() {
        return intent != null;
    }

    void revokeAssignment() {
        revokePresentation();
        requestRelation = null;
        intent = null;
    }

    @Nullable
    ModelId modelHash() {
        return intent == null ? null : intent.modelId();
    }

    @Nullable
    InstalledModel installed() {
        return installed;
    }

    @Nullable
    ResourceHolder resourceHolder() {
        return installed == null ? null : installed.resourceHolder();
    }

    @Nullable
    AnimationSession session() {
        return installed == null ? null : installed.session();
    }

    @Nullable
    Object installedSelectionOperation() {
        return installed == null ? null : installed.operation();
    }

    @Nullable
    PublishedModelId installedModelId() {
        return installed == null ? null : installed.request().modelId();
    }

    @Nullable
    ResourceRequest installedRequest() {
        return installed == null ? null : installed.request();
    }

    @Nullable
    ModelContent installedContent() {
        return installed == null ? null : installed.content();
    }

    @Nullable
    ModelContent content(PublishedModelId model) {
        return models.content(model);
    }

    @Nullable
    ModelContent desiredContent() {
        var hash = modelHash();
        return hash == null ? models.content(PublishedModelId.INTRINSIC_DEFAULT) : models.content(hash);
    }

    ClientDemandCoordinator.Assignment assignment(String target, String texture, String fallback,
        ModelResourceDemand.Mode mode, ModelResourcePurpose purpose, Class<?> subject) {
        this.purpose = purpose;
        this.subjectType = subject;
        captureSessionRestriction();
        var defaultRequest =
            fallback == null || fallback.isBlank() ? null : models.defaultResourceRequest(fallback, purpose, subject);
        var hash = modelHash();
        var request = restrictToIntrinsic ? defaultRequest
            : hash == null
                ? target == null || target.isBlank() ? null : intrinsicRequest(target, texture, purpose, subject)
                : target == null || target.isBlank() || models.content(hash) == null ? null
                    : models.resourceRequest(hash, target, texture, purpose, subject);
        return new ClientDemandCoordinator.Assignment(request, defaultRequest, mode, isAssigned(),
            selectionOperation());
    }

    boolean matches(ResourceRequest request, boolean full) {
        return installed != null && installed.operation() == selectionOperation() && (!full || installed.full())
            && installed.resourceHolder().lease().isCurrent(request);
    }

    boolean installedForSelection(Object operation) {
        return installed != null && installed.operation() == operation && intent != null
            && installed.request().modelId().equals(intent.modelId() == null ? PublishedModelId.INTRINSIC_DEFAULT
                : PublishedModelId.model(intent.modelId()));
    }

    boolean matchesSelection(SelectionTarget target) {
        var request =
            target.modelId() == null ? models.defaultResourceRequest("player", ModelResourcePurpose.FULL, null)
                : models.resourceRequest(target.modelId(), "player", target.texture(), ModelResourcePurpose.FULL,
                    net.minecraft.client.player.AbstractClientPlayer.class);
        return matches(request, true);
    }

    private ResourceRequest intrinsicRequest(String target, String texture, ModelResourcePurpose purpose,
        Class<?> subject) {
        var required = models.defaultResourceRequest(target, purpose, subject);
        return new ResourceRequest(required.modelId(), required.targetId(), texture, required.bakeProfile(),
            required.expressionBinding(), purpose);
    }

    @Nullable
    Throwable failure(ResourceRequest request) {
        var rejected = rejectedInstallations.get(request);
        if (rejected == null)
            return null;
        if (rejected.content().get() == models.content(request.modelId()))
            return rejected.cause();
        rejectedInstallations.remove(request);
        return null;
    }

    /**
     * Consumes one installation attempt inside an already established installation window.
     *
     * <p>
     * Ensures: INSTALLED follows holder publication, including a later observer failure. Private candidate failure
     * preserves the old holder. Failed activation of shared mutable state ends the old use without rollback.
     *
     * <p>
     * Failure: stale request or preparation identity returns STALE. Exact remembered failure or candidate rejection
     * returns REJECTED. Runtime installation failure records the exact request/content pair. Required-default failure
     * before publication propagates from this boundary.
     *
     * <p>
     * Ownership: all entered outcomes consume the supplied lease. The caller must not close or reuse that lease
     * afterward.
     *
     * @return the publication result; this method does not return BUSY
     */
    ClientDemandCoordinator.InstallationResult accept(ResourceRequest request, ResourceLease lease, boolean fallback,
        boolean full, ResourceFactory factory, TraceContext trace, int entityId, boolean acquisitionFailed) {
        if (!isAssigned() || !lease.isCurrent(request)) {
            lease.close();
            return ClientDemandCoordinator.InstallationResult.STALE;
        }
        var preparedFull = lease.purpose() == ModelResourcePurpose.FULL;
        if (full && !preparedFull) {
            lease.close();
            return ClientDemandCoordinator.InstallationResult.STALE;
        }
        var content = models.content(request.modelId());
        if (failure(request) != null) {
            lease.close();
            return ClientDemandCoordinator.InstallationResult.REJECTED;
        }
        return acceptQualified(request, lease, fallback, factory, trace, entityId, acquisitionFailed, preparedFull,
            content, () -> lease.isCurrent(request), ResourceLease::close, () -> {
            });
    }

    /** The frame has already admitted the exact Ready FULL lease and fixed its catalog inputs. */
    ClientDemandCoordinator.InstallationResult acceptWorld(ResourceRequest request, ResourceLease lease,
        @Nullable ModelContent content, Object operation, boolean fallback, ResourceFactory factory, TraceContext trace,
        int entityId, boolean acquisitionFailed, Runnable delivered) {
        if (operation != selectionOperation() || !isAssigned()) {
            releaseWorldLease(lease);
            return ClientDemandCoordinator.InstallationResult.STALE;
        }
        return acceptQualified(request, lease, fallback, factory, trace, entityId, acquisitionFailed, true, content,
            () -> true, EntityModelBinding::releaseWorldLease, delivered);
    }

    static void releaseWorldLease(ResourceLease lease) {
        FrameEffects.publish(lease::close);
    }

    private ClientDemandCoordinator.InstallationResult acceptQualified(ResourceRequest request, ResourceLease lease,
        boolean fallback, ResourceFactory factory, TraceContext trace, int entityId, boolean acquisitionFailed,
        boolean preparedFull, @Nullable ModelContent content, BooleanSupplier currentLease,
        Consumer<ResourceLease> release, Runnable delivered) {
        var previous = installed;
        String fallbackReason = restrictToIntrinsic && modelHash() != null ? "session_requires_default"
            : !fallback ? null : installationFailure != null ? "desired_installation_failed"
                : acquisitionFailed ? "desired_resource_failed" : "desired_use_unavailable";
        try {
            installReady(lease, request, content, fallback, preparedFull, factory, currentLease, release, delivered,
                trace, entityId);
        } catch (RuntimeException | OutOfMemoryError failure) {
            // A delivery or retirement observer may fail after publication. It cannot reject the new installation.
            if (installed == previous || installed == null) {
                if (failure instanceof CancellationException)
                    return ClientDemandCoordinator.InstallationResult.STALE;
                installationFailure = failure;
                if (!(failure instanceof OutOfMemoryError))
                    rejectedInstallations.put(request, new ContentFailure(new WeakReference<>(content), failure));
                if (request.modelId().isIntrinsicDefault())
                    throw failure;
                return ClientDemandCoordinator.InstallationResult.REJECTED;
            }
        }
        if (trace.enabled(TraceCategory.ENTITY))
            trace.info(TraceCategory.ENTITY,
                installationSubject(entityId, request, installed.resourceHolder().model.modelPath())
                    + " result=installed" + (fallbackReason == null ? "" : " fallback=" + fallbackReason));
        return ClientDemandCoordinator.InstallationResult.INSTALLED;
    }

    private static void reportInstallationFailure(TraceContext trace, int entityId, ResourceRequest request,
        String modelPath, Throwable failure) {
        if (failure instanceof OutOfMemoryError)
            trace.countError(INSTALL_ALLOCATION_FAILURE, 1, failure,
                () -> installationSubject(entityId, request, modelPath));
        else
            trace.error(TraceCategory.ENTITY, installationSubject(entityId, request, modelPath) + " result=failed",
                failure);
    }

    private static String installationSubject(int entityId, ResourceRequest request, String modelPath) {
        return "Installation entity=" + entityId + " model=" + modelPath + " target=" + request.targetId()
            + (request.requestedTexture().isEmpty() ? "" : " texture=" + request.requestedTexture());
    }

    void failExpression(ExecutionFailure failure, @Nullable String fallback, Runnable endUse) {
        Throwable primary = null;
        try {
            if (failure.reason() != ExecutionFailure.Reason.INSTANCE_EXECUTION || installed == null
                || isIntrinsicDefault())
                throw failure;
            var notice = rejectActiveInstallation(installed.resourceHolder(), failure);
            com.elfmcys.ysm.YesSteveModel.LOGGER.error("Molang execution stopped for {}", notice.modelPath(), failure);
            reportFailure(notice, fallback != null);
        } catch (RuntimeException | Error rejection) {
            primary = EntityExecutionLifecycle.appendFailure(failure, rejection, false);
        }
        try {
            // The entity owns private execution and must release it before the target lease.
            endUse.run();
        } catch (RuntimeException | Error cleanup) {
            primary = CleanupFailures.merge(primary == null ? failure : primary, cleanup);
        }
        if (primary instanceof RuntimeException runtime)
            throw runtime;
        if (primary instanceof Error error)
            throw error;
    }

    @Nullable
    FailureNotice rejectActiveInstallation(@Nullable ResourceHolder exact, RuntimeException failure) {
        if (installed == null || installed.resourceHolder() != exact)
            return null;
        var notice = new FailureNotice(failure, installed.request(), installed.content(), isIntrinsicDefault(),
            exact.model.modelPath());
        installationFailure = failure;
        rejectedInstallations.put(installed.request(),
            new ContentFailure(new WeakReference<>(installed.content()), failure));
        return notice;
    }

    void reportFailure(@Nullable FailureNotice notice, boolean fallbackAvailable) {
        if (notice != null && notice.content() != null && !notice.intrinsicDefault())
            models.reportActiveModelFailure(notice.content(), fallbackAvailable);
    }

    record FailureNotice(RuntimeException cause, @Nullable ResourceRequest request, @Nullable ModelContent content,
        boolean intrinsicDefault, String modelPath) {
    }

    void installReadyForPreview(ResourceRequest request, ResourceLease lease, ResourceFactory factory,
        TraceContext trace, int entityId) {
        updateModelHash(request.modelId() instanceof PublishedModelId.Model model ? model.hash() : null,
            request.targetId(), request.requestedTexture());
        if (accept(request, lease, false, request.purpose() == ModelResourcePurpose.FULL, factory, trace, entityId,
            false) != ClientDemandCoordinator.InstallationResult.INSTALLED)
            throw new IllegalArgumentException("Preview resource lease was rejected");
    }

    ResourceFactory factory(AnimatableEntity<?> owner) {
        return (target, fallback) -> prepareInstallation(owner, target, fallback ? "" : owner.requestedTextureName(),
            owner::prepareRoleInstallation);
    }

    Candidate prepareInstallation(AnimatableEntity<?> owner, ModelRenderTarget target, String texture,
        AnimatableEntity.RoleInstallation role) {
        return owner.lifecycle.inCandidate(() -> {
            var previous = session();
            var store = owner.animationStore(target);
            var geometry = Objects.requireNonNull(owner.resolveGeoModel(target, texture), "candidate geometry");
            if (installed != null && installed.operation() == selectionOperation()
                && installed.resourceHolder().model.isStateCompatible(target) && previous.components.owner() == owner
                && previous.store == store && !owner.lifecycle.isEndingUse())
                return previous.rebind(owner, target, geometry);
            return AnimationSession.prepare(owner, target, store, geometry, role, previous);
        });
    }

    private void installReady(ResourceLease lease, ResourceRequest request, @Nullable ModelContent content,
        boolean fallback, boolean full, ResourceFactory factory, BooleanSupplier currentLease,
        Consumer<ResourceLease> release, Runnable delivered, TraceContext trace, int entityId) {
        var operation = selectionOperation();
        var previous = installed;
        Candidate candidate = null;
        Publication publication = null;
        ModelRenderTarget target = null;
        try {
            var resources = new ResourceHolder(lease, release);
            target = resources.model;
            candidate = factory.prepare(resources.model, fallback);
            if (candidate == null)
                throw new IllegalStateException("Resource installation was rejected");
            publication = new Publication(
                new InstalledModel(resources, request, content, operation, full, candidate.session()), currentLease);
            if (!publication.current())
                throw new CancellationException("Installation candidate is no longer current");
            candidate.activate().accept(publication);
        } catch (RuntimeException | Error failure) {
            if (publication != null && installed == publication.next)
                throw failure;
            var abort = publication == null ? null : publication.abortSharedActivation;
            Throwable abortFailure = null;
            Throwable closeFailure = null;
            try {
                if (abort != null)
                    abort.run();
                else if (candidate != null && (previous == null || candidate.session() != previous.session()))
                    candidate.session().close();
            } catch (RuntimeException | Error cleanupFailure) {
                abortFailure = cleanupFailure;
            }
            try {
                release.accept(lease);
            } catch (RuntimeException | Error cleanupFailure) {
                closeFailure = cleanupFailure;
            }
            // Diagnostics can allocate; neither failed bookkeeping nor suppression may skip either cleanup.
            Throwable primary = CleanupFailures.merge(failure, abortFailure);
            primary = CleanupFailures.merge(primary, closeFailure);
            if (abort != null && !(failure instanceof CancellationException)
                && !(failure instanceof OutOfMemoryError)) {
                try {
                    failure.addSuppressed(new ActivationProvenance(previous.request(),
                        contentIdentity(previous.content()), request, contentIdentity(content)));
                    installationFailure = failure;
                    rejectedInstallations.put(request, new ContentFailure(new WeakReference<>(content), failure));
                } catch (RuntimeException | Error diagnosticFailure) {
                    primary = CleanupFailures.merge(primary, diagnosticFailure);
                }
            }
            if (target != null && !(primary instanceof CancellationException))
                reportInstallationFailure(trace, entityId, request, target.modelPath(), primary);
            if (primary instanceof Error error)
                throw error;
            throw (RuntimeException)primary;
        } finally {
            if (publication != null && installed == publication.next) {
                try {
                    delivered.run();
                } finally {
                    if (previous != null) {
                        try {
                            previous.resourceHolder().close();
                        } catch (RuntimeException | LinkageError failure) {
                            com.elfmcys.ysm.YesSteveModel.LOGGER.warn("Previous entity installation cleanup failed",
                                failure);
                        }
                    }
                }
            }
        }
    }

    private static @Nullable ModelFileIdentity contentIdentity(@Nullable ModelContent content) {
        var representation = content == null ? null : content.representation();
        return representation == null ? null : representation.identity();
    }

    static final class ActivationProvenance extends RuntimeException {
        private final ResourceRequest previousRequest;
        private final ModelFileIdentity previousContent;
        private final ResourceRequest candidateRequest;
        private final ModelFileIdentity candidateContent;

        private ActivationProvenance(@Nullable ResourceRequest previousRequest,
            @Nullable ModelFileIdentity previousContent, ResourceRequest candidateRequest,
            @Nullable ModelFileIdentity candidateContent) {
            super("Shared installation activation failed: previousRequest=" + previousRequest + " previousContent="
                + previousContent + " candidateRequest=" + candidateRequest + " candidateContent=" + candidateContent,
                null, false, false);
            this.previousRequest = previousRequest;
            this.previousContent = previousContent;
            this.candidateRequest = candidateRequest;
            this.candidateContent = candidateContent;
        }

        @Nullable
        ResourceRequest previousRequest() {
            return previousRequest;
        }

        @Nullable
        ModelFileIdentity previousContent() {
            return previousContent;
        }

        ResourceRequest candidateRequest() {
            return candidateRequest;
        }

        @Nullable
        ModelFileIdentity candidateContent() {
            return candidateContent;
        }
    }

    /** Transfers the whole retired installation to the owner for ordered shutdown. */
    @Nullable
    InstalledModel detachInstallation() {
        revokePresentation();
        var previous = installed;
        installed = null;
        requestRelation = null;
        return previous;
    }

    void retryRejectedInstallations() {
        rejectedInstallations.clear();
        installationFailure = null;
    }

    @Nullable
    Throwable failure() {
        if (intent != null && intent.modelId() != null && !intent.targetId().isBlank()) {
            var request =
                models.resourceRequest(intent.modelId(), intent.targetId(), intent.textureName(), purpose, subjectType);
            var rejected = failure(request);
            if (rejected != null)
                return rejected;
        }
        return installationFailure;
    }

    boolean permitsCurrentUse() {
        return installed != null && !worldUseRevoked() && (!restrictToIntrinsic || isIntrinsicDefault())
            && fitsDevice(installed.content());
    }

    boolean textureUnavailable() {
        return installed != null && !fitsDevice(installed.content())
            || modelHash() != null && !fitsDevice(desiredContent());
    }

    private static boolean fitsDevice(@Nullable ModelContent content) {
        return content == null || ModelTextureLimit.maximum() == 0 || ModelTextureLimit.allows(content.modelFile());
    }

    /** The host captures this before yielding the entity to frame readers. */
    void captureSessionRestriction() {
        restrictToIntrinsic = models.requiresIntrinsicDefault();
    }

    boolean restrictedToIntrinsic() {
        return restrictToIntrinsic;
    }

    boolean permitsWorldAcquisition(boolean serverAssigned) {
        var model = modelHash();
        return model == null || models.worldRuntimePermission(model, serverAssigned) == RuntimePermission.ALLOWED;
    }

    boolean worldUseDenied(boolean serverAssigned) {
        var requested = modelHash();
        // A retained holder can have a different permission from the current request.
        return worldUseRevoked() || requested != null && worldUseDenied(requested, serverAssigned)
            || installedModelId() instanceof PublishedModelId.Model installed && !installed.hash().equals(requested)
                && worldUseDenied(installed.hash(), serverAssigned);
    }

    private boolean worldUseRevoked() {
        return worldUse != null && worldUse.installation() == resourceHolder() && worldUse.authorization().revoked();
    }

    /** Only after joining a qualified world installation. Its registration can still await the shared write window. */
    EffectPresentation presentation(int subject) {
        if (presentation == null) {
            presentation = new EffectPresentation(subject);
            if (worldUse != null && worldUse.installation() == resourceHolder())
                presentation.attach(worldUse.authorization().status());
        }
        return presentation;
    }

    void revokePresentation() {
        if (presentation != null) {
            presentation.revoke();
            presentation = null;
        }
    }

    /** Reconciles the frame's final holder and request in the connection write window. */
    void syncWorldUse(boolean serverAssigned) {
        if (worldUse != null && isAssigned() && worldUse.installation() == resourceHolder()) {
            worldUse.authorization().updateRequested(modelHash());
            return;
        }
        closeWorldUse();
        if (isAssigned() && installedModelId() instanceof PublishedModelId.Model installed) {
            var session = models.worldModelSession();
            var authorization =
                session == null ? null : session.trackWorldModelUse(installed.hash(), modelHash(), serverAssigned);
            if (authorization != null) {
                worldUse = new WorldUse(resourceHolder(), authorization);
                if (presentation != null)
                    presentation.attach(authorization.status());
            }
        }
    }

    private void closeWorldUse() {
        if (worldUse != null) {
            worldUse.authorization().close();
            worldUse = null;
        }
    }

    private record WorldUse(ResourceHolder installation, ClientModelSession.WorldModelUse authorization) {
    }

    private boolean worldUseDenied(ModelId model, boolean serverAssigned) {
        return models.worldRuntimePermission(model, serverAssigned) == RuntimePermission.DENIED
            || models.remoteActivationFailed(model);
    }

    boolean isIntrinsicDefault() {
        return installed != null && installed.request().modelId().isIntrinsicDefault();
    }

    AnimatableEntity.InstallationRelation relation(String target, String texture) {
        return relation(target, texture, purpose, subjectType);
    }

    AnimatableEntity.InstallationRelation relation(String target, String texture, ModelResourcePurpose purpose,
        Class<?> subject) {
        if (installed == null)
            return AnimatableEntity.InstallationRelation.UNBOUND;
        var hash = modelHash();
        var owner = models.requestOwner();
        var previous = requestRelation;
        var modelId = previous != null && Objects.equals(previous.hash(), hash) ? previous.modelId()
            : hash == null ? PublishedModelId.INTRINSIC_DEFAULT : PublishedModelId.model(hash);
        var content = models.content(modelId);
        if (previous != null && Objects.equals(previous.hash(), hash) && Objects.equals(previous.target(), target)
            && Objects.equals(previous.texture(), texture) && previous.purpose() == purpose
            && previous.subject() == subject && previous.owner() == owner && previous.content() == content)
            return previous.relation();
        var request = hash == null ? intrinsicRequest(target, texture, purpose, subject)
            : target == null ? null : models.resourceRequest(hash, target, texture, purpose, subject);
        var relation = request != null && matches(request, false) ? AnimatableEntity.InstallationRelation.MATCHING
            : isIntrinsicDefault() ? AnimatableEntity.InstallationRelation.DEFAULT_SUBSTITUTE
                : AnimatableEntity.InstallationRelation.RETAINED;
        requestRelation =
            new RequestRelation(hash, modelId, target, texture, purpose, subject, owner, content, relation);
        return relation;
    }

    private record RequestRelation(@Nullable ModelId hash, PublishedModelId modelId, String target, String texture,
        ModelResourcePurpose purpose, Class<?> subject, Object owner, @Nullable ModelContent content,
        AnimatableEntity.InstallationRelation relation) {
    }

    private record ContentFailure(WeakReference<ModelContent> content, Throwable cause) {
    }

    private record ModelIntent(@Nullable ModelId modelId, String targetId, String textureName, Object operation) {
        private ModelIntent {
            targetId = Objects.requireNonNullElse(targetId, "");
            textureName = Objects.requireNonNullElse(textureName, "");
        }
    }

    private static final class ClientModelAccess implements ModelAccess {
        @Override
        public boolean requiresIntrinsicDefault() {
            return ClientModelService.current().flatMap(ClientModelService::modelSession).map(ClientModelSession::state)
                .orElse(null) == ClientModelSession.State.INTRINSIC_DEFAULT_ONLY;
        }

        @Override
        public RuntimePermission worldRuntimePermission(ModelId modelId, boolean serverAssigned) {
            return ClientModelService.current().map(service -> service.worldRuntimePermission(modelId, serverAssigned))
                .orElse(serverAssigned ? RuntimePermission.PENDING : RuntimePermission.ALLOWED);
        }

        @Override
        public @Nullable ClientModelSession worldModelSession() {
            return ClientModelService.current().flatMap(ClientModelService::modelSession).orElse(null);
        }

        @Override
        public boolean remoteActivationFailed(ModelId modelId) {
            return ClientModelService.current().flatMap(ClientModelService::modelSession)
                .flatMap(ClientModelSession::activationSnapshot).map(snapshot -> snapshot.entries().get(modelId))
                .orElse(null) instanceof ActivationSnapshot.Failed;
        }

        private ClientModelService service() {
            return ClientModelService.instance();
        }

        @Override
        public Object requestOwner() {
            return service();
        }

        @Override
        public @Nullable ModelContent content(ModelId modelId) {
            var record = service().catalog().catalog().byModelId().get(modelId);
            return record == null ? null : record.binding().content();
        }

        @Override
        public @Nullable ModelContent content(PublishedModelId modelId) {
            if (modelId instanceof PublishedModelId.Model model)
                return content(model.hash());
            var record = service().catalog().catalog().intrinsicDefault();
            return record == null ? null : record.binding().content();
        }

        @Override
        public @Nullable ModelId builtinDefaultModelId() {
            return ClientModelService.current()
                .map(value -> value.catalog().find(PublishedModelId.INTRINSIC_DEFAULT).orElseThrow().modelHash())
                .orElse(null);
        }

        @Override
        public ResourceRequest resourceRequest(ModelId modelId, String targetId, String textureName) {
            return service().resourceRequest(modelId, targetId, textureName);
        }

        @Override
        public ResourceRequest defaultResourceRequest(String targetId) {
            return service().defaultResourceRequest(targetId);
        }

        @Override
        public ResourceRequest resourceRequest(ModelId modelId, String targetId, String textureName,
            ModelResourcePurpose purpose, Class<?> subjectType) {
            return service().resourceRequest(modelId, targetId, textureName, purpose, subjectType);
        }

        @Override
        public ResourceRequest defaultResourceRequest(String targetId, ModelResourcePurpose purpose,
            Class<?> subjectType) {
            return service().defaultResourceRequest(targetId, purpose, subjectType);
        }

        @Override
        public void reportActiveModelFailure(ModelContent content, boolean fallbackAvailable) {
            service().reportActiveModelFailure(content, fallbackAvailable);
        }

    }
}
