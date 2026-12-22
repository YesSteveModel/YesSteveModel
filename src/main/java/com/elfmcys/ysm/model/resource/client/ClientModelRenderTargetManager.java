package com.elfmcys.ysm.model.resource.client;

import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.client.gui.CustomGuiPlayerEntity;
import com.elfmcys.ysm.expression.host.ExpressionBinding;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.schema.model.ModelManifestLookup;
import com.elfmcys.ysm.model.session.client.ClientCatalogProjection;
import com.elfmcys.ysm.model.session.client.ClientCatalogSnapshot;
import com.elfmcys.ysm.model.catalog.client.entry.ClientCatalogEntry;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.RenderTargetIds;
import com.elfmcys.ysm.model.resource.RuntimeContentStore;
import com.elfmcys.ysm.model.resource.client.audio.VerifiedChunkAccess;
import com.elfmcys.ysm.model.resource.client.failure.ModelFailureNotificationAggregator;
import com.elfmcys.ysm.model.resource.client.failure.ModelFailureRegistry;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkFetcher;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelContent;
import com.elfmcys.ysm.model.resource.client.render.DefaultAnimationRuntime;
import com.elfmcys.ysm.model.resource.client.render.ModelRenderTargetCache;
import com.elfmcys.ysm.model.resource.client.render.ModelRenderTargetCache.CurrentLookup;
import com.elfmcys.ysm.model.resource.client.render.ModelRenderTargetLoader;
import com.elfmcys.ysm.model.resource.client.render.RenderTargetKey;
import com.elfmcys.ysm.model.resource.client.render.RenderTargetLeaseOwnership;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler.Dispatch;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.storage.CacheRegion;
import com.elfmcys.ysm.proto.mixel.manifest.ManifestProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetProto;
import org.jetbrains.annotations.Nullable;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import com.elfmcys.ysm.model.resource.client.render.ModelRenderTargetCache.FlightWork;
import com.elfmcys.ysm.model.resource.client.render.ModelRenderTargetLoader.LoadResult;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.world.entity.LivingEntity;
import java.util.ArrayList;
import java.io.IOException;

/**
 * Resolves current model uses and owns client render-target preparation across process and session work.
 *
 * <p>
 * <b>Invariant:</b> New acquisition and audio playback use current catalog policy. Exact content identity, expression
 * binding, purpose and storage provenance determine reuse; a matching model ID alone does not establish a reusable
 * target. Content activation does not imply host Ready publication.
 *
 * <p>
 * <b>Ownership:</b> Each successful lease reception transfers an independent interest to its caller. Session retirement
 * cancels that session's pending work; existing Ready leases and independent playback follow their own owners. The
 * required default initialization must finish before ordinary acquisition.
 *
 * <p>
 * <b>Seam:</b> [client target
 * acquisition](docs/architecture/model-management/client-resources/overview.md#seam-contract).
 */
public final class ClientModelRenderTargetManager implements AutoCloseable {
    private final Supplier<ClientCatalogSnapshot> catalogs;
    private final ModelRenderTargetLoader loader;
    private final DefaultAnimationRuntime defaultAnimations;
    private final Executor workers;
    private final Executor requiredExecutor;
    private final Object processOwner = new Object();
    private final Executor hostExecutor;
    private final ModelFailureRegistry failures = new ModelFailureRegistry();
    private final ModelRenderTargetCache renderTargets;
    private final BakeProfile bakeProfile;
    private final ModelFailureNotificationAggregator notifications;
    private final RenderTargetLeaseOwnership leaseOwnership = new RenderTargetLeaseOwnership();
    private final RuntimeContentStore contentStore;
    private final Map<Class<?>, ExpressionBinding> subjectBindings;
    private final ExpressionBinding defaultPlayerBinding;
    private final ExpressionBinding defaultEntityBinding;

    private volatile CompletableFuture<Void> defaultInitialization;
    private volatile ModelRenderTarget defaultRenderTarget;
    private SessionOwner sessionOwner;
    private boolean closed;

    public DefaultAnimationRuntime defaultAnimations() {
        return defaultAnimations;
    }

    public ClientModelRenderTargetManager(Supplier<ClientCatalogSnapshot> catalogs, ModelRenderTargetLoader loader,
        DefaultAnimationRuntime defaultAnimations, ClientResourceScheduler resourceScheduler,
        ScheduledExecutorService notificationTimer, Executor hostExecutor) {
        this(catalogs, loader, defaultAnimations, resourceScheduler, notificationTimer, hostExecutor,
            new RuntimeContentStore(
                error -> clientTrace().error(TraceCategory.RESOURCE, "Model source failure", error)));
    }

    public ClientModelRenderTargetManager(Supplier<ClientCatalogSnapshot> catalogs, ModelRenderTargetLoader loader,
        DefaultAnimationRuntime defaultAnimations, ClientResourceScheduler resourceScheduler,
        ScheduledExecutorService notificationTimer, Executor hostExecutor, RuntimeContentStore contentStore) {
        this.catalogs = catalogs;
        this.loader = loader;
        this.bakeProfile = loader.bakeProfile();
        this.defaultAnimations = defaultAnimations;
        this.workers = resourceScheduler.backgroundExecutor();
        this.requiredExecutor = resourceScheduler.dispatch(WorkPriority.LOCAL_PLAYER);
        this.hostExecutor = Objects.requireNonNull(hostExecutor, "hostExecutor");
        this.contentStore = Objects.requireNonNull(contentStore, "contentStore");
        // Link before startup publishes the manager, even when no GUI model has been requested.
        subjectBindings =
            Map.of(LivingEntity.class, loader.expressionBinding(false, LivingEntity.class), AbstractClientPlayer.class,
                loader.expressionBinding(false, AbstractClientPlayer.class), CustomGuiPlayerEntity.FakePlayer.class,
                loader.linkInterpreterBinding(false, CustomGuiPlayerEntity.FakePlayer.class));
        defaultPlayerBinding = loader.expressionBinding(true, LivingEntity.class);
        defaultEntityBinding = loader.expressionBinding(true);
        renderTargets = new ModelRenderTargetCache(resourceScheduler);
        notifications = new ModelFailureNotificationAggregator(notificationTimer);
    }

    public synchronized CompletableFuture<Void>
        startRequired(CompletableFuture<ClientCatalogProjection.LocalCatalogState> localInitialization) {
        if (closed) {
            throw new CancellationException("Render-target manager was closed");
        }
        if (defaultInitialization != null) {
            throw new IllegalStateException("Builtin initialization has already started");
        }
        defaultInitialization = new CompletableFuture<>();
        localInitialization.whenComplete((state, failure) -> {
            if (failure != null)
                defaultInitialization.completeExceptionally(failure);
            else
                try {
                    requiredExecutor.execute(() -> {
                        try (var ignored = StorageTrace.use(RuntimeTrace.startup().context())) {
                            initializeDefault(state);
                        } catch (Throwable error) {
                            defaultInitialization.completeExceptionally(error);
                        }
                    });
                } catch (Throwable rejected) {
                    defaultInitialization.completeExceptionally(rejected);
                }
        });
        return defaultInitialization;
    }

    public ModelRenderTarget defaultRenderTarget() {
        if (defaultRenderTarget == null) {
            throw new IllegalStateException("The builtin default model is not ready");
        }
        return defaultRenderTarget;
    }

    public BakeProfile bakeProfile() {
        return bakeProfile;
    }

    public synchronized Object beginSession(Object warmupOwner, boolean remote) {
        if (closed || sessionOwner != null)
            throw new IllegalStateException("Cannot begin resource session");
        sessionOwner = new SessionOwner(warmupOwner == null ? new Object() : warmupOwner, remote);
        return sessionOwner;
    }

    public synchronized boolean hasActiveSession() {
        return sessionOwner != null;
    }

    public synchronized boolean isRemoteSession() {
        return sessionOwner != null && sessionOwner.remote;
    }

    public synchronized void bindRemoteFetcher(Object owner, RemoteChunkFetcher fetcher) {
        if (sessionOwner != owner) {
            throw new IllegalStateException("Client model session is not current");
        }
        sessionOwner.remoteFetcher = Objects.requireNonNull(fetcher, "fetcher");
    }

    public ResourceRequest request(ModelId modelId, String targetId, String textureName) {
        return request(modelId, targetId, textureName, ModelResourcePurpose.FULL, null);
    }

    public ResourceRequest request(ModelId modelId, String targetId, String textureName, ModelResourcePurpose purpose,
        Class<?> subjectType) {
        return request(PublishedModelId.model(modelId), targetId, textureName, purpose, subjectType);
    }

    /** Intrinsic requests always select the resident FULL baseline, including preview callers. */
    public ResourceRequest request(PublishedModelId modelId, String targetId, String textureName,
        ModelResourcePurpose purpose, Class<?> subjectType) {
        boolean defaultModel = modelId.isIntrinsicDefault();
        if (defaultModel)
            return new ResourceRequest(modelId, targetId, textureName, bakeProfile, intrinsicBinding(targetId),
                ModelResourcePurpose.FULL);
        if (purpose.isGui())
            subjectType = CustomGuiPlayerEntity.FakePlayer.class;
        else if (subjectType == null && targetId.equals(RenderTargetIds.PLAYER))
            subjectType = AbstractClientPlayer.class;
        return new ResourceRequest(modelId, targetId, textureName, bakeProfile, subjectBinding(subjectType), purpose);
    }

    private ExpressionBinding intrinsicBinding(String targetId) {
        // The player resource is shared with GUI previews. Scoped targets also serve non-living subjects.
        return targetId.equals(RenderTargetIds.PLAYER) ? defaultPlayerBinding : defaultEntityBinding;
    }

    private ExpressionBinding subjectBinding(Class<?> subjectType) {
        if (subjectType == null)
            return loader.expressionBinding(false);
        if (subjectType != LivingEntity.class && subjectType != AbstractClientPlayer.class
            && subjectType != CustomGuiPlayerEntity.FakePlayer.class)
            throw new IllegalArgumentException("Unsupported model subject specialization: " + subjectType);
        return subjectBindings.get(subjectType);
    }

    public ResourceRequest defaultRequest(String targetId) {
        return defaultRequest(targetId, ModelResourcePurpose.FULL, null);
    }

    public ResourceRequest defaultRequest(String targetId, ModelResourcePurpose purpose, Class<?> subjectType) {
        defaultRenderTarget();
        var entry = catalogs.get().find(PublishedModelId.INTRINSIC_DEFAULT).orElseThrow();
        var resolvedTarget =
            entry.displayRepresentation().view().getRenderTarget(targetId) == null ? RenderTargetIds.PLAYER : targetId;
        return request(PublishedModelId.INTRINSIC_DEFAULT, resolvedTarget, "", purpose, subjectType);
    }

    public ResourceLease getOrStart(ResourceRequest request) {
        return getOrStart(request, WorkPriority.BACKGROUND);
    }

    public ResourceLease getOrStart(ResourceRequest request, WorkPriority priority) {
        return getOrStart(request, currentWorkContext(), priority);
    }

    private synchronized ResourceLease getOrStart(ResourceRequest request, WorkContext context, WorkPriority priority) {
        requireCurrentWorkContext(context);
        requireAvailable();
        if (!permitsAcquisition(request)) {
            throw new IllegalStateException("Current content policy denies new model use");
        }
        var allowFallback = !request.purpose().isGui();
        var resolved = resolve(request, allowFallback);
        if (resolved == null)
            return ResourceLease.missing(request);
        if (request.modelId().isIntrinsicDefault())
            return requiredReady(request, resolved, allowFallback);
        return acquire(request, resolved, context, priority, false, allowFallback);
    }

    /** Receives only an exact Ready texture, including the Manifest default for an empty request. */
    public Optional<ResourceLease> findReady(ResourceRequest request) {
        return findReady(request, false);
    }

    /** Ordinary entity FULL demand can reuse a Ready fallback without starting work. */
    public Optional<ResourceLease> findReadyForEntity(ResourceRequest request) {
        return findReady(request, !request.purpose().isGui());
    }

    private Optional<ResourceLease> findReady(ResourceRequest request, boolean allowFallback) {
        requireAvailable();
        if (!permitsAcquisition(request))
            return Optional.empty();
        var resolved = resolve(request, allowFallback);
        if (resolved == null)
            return Optional.empty();
        var content = resolved.entry().content();
        return renderTargets.findReady(request, content, resolved.key(), currentLookup(content, allowFallback),
            clientTrace());
    }

    /** Indicates current Ready availability. A receiving use still needs to acquire its own lease. */
    public boolean hasExactReady(ResourceRequest request) {
        return hasReady(request, false);
    }

    public boolean hasReadyForEntity(ResourceRequest request) {
        return hasReady(request, !request.purpose().isGui());
    }

    private boolean hasReady(ResourceRequest request, boolean allowFallback) {
        requireAvailable();
        if (!permitsAcquisition(request))
            return false;
        var resolved = resolve(request, allowFallback);
        if (resolved == null)
            return false;
        var content = resolved.entry().content();
        return renderTargets.hasReady(request, content, resolved.key(), currentLookup(content, allowFallback));
    }

    public ResourceLease getOrStartOffline(ResourceRequest request) {
        return getOrStartOffline(request, WorkPriority.BACKGROUND);
    }

    public ResourceLease getOrStartOffline(ResourceRequest request, WorkPriority priority) {
        var context = currentWorkContext();
        return getOrStartOffline(request, context, priority);
    }

    private synchronized ResourceLease getOrStartOffline(ResourceRequest request, WorkContext context,
        WorkPriority priority) {
        requireCurrentWorkContext(context);
        requireAvailable();
        if (!permitsAcquisition(request))
            return ResourceLease.missing(request);
        var allowFallback = !request.purpose().isGui();
        var resolved = resolve(request, allowFallback);
        if (resolved == null)
            return ResourceLease.missing(request);
        if (request.modelId().isIntrinsicDefault())
            return requiredReady(request, resolved, allowFallback);
        return acquire(request, resolved, context, priority, true, allowFallback);
    }

    public synchronized ResourceLease getOrStartWarmup(ResourceRequest request, Object warmupOwner,
        TraceContext trace) {
        requireAvailable();
        if (sessionOwner != null || !permitsAcquisition(request))
            return ResourceLease.missing(request);
        var allowFallback = !request.purpose().isGui();
        var resolved = resolve(request, allowFallback);
        if (resolved == null || !resolved.entry().hasLocalSource())
            return ResourceLease.missing(request);
        return acquire(request, resolved, new WorkContext(Objects.requireNonNull(warmupOwner), null, trace),
            WorkPriority.BACKGROUND, true, allowFallback);
    }

    public void catalogChanged(ClientCatalogProjection.CatalogChange change) {
        // Changes in region, membership and device limits also end pending shader source authority.
        renderTargets.cancelIneligible();
        var current = change.current().catalog().byModelId();
        change.previous().catalog().byModelId().forEach((id, previous) -> {
            var next = current.get(id);
            var content = previous.binding().content();
            if (next == null
                || !content.representation().identity().equals(next.binding().content().representation().identity())) {
                failures.clear(content);
                notifications.recovered(content);
            }
        });
    }

    /**
     * Acquires a GUI use for the exact published content, or a fixed input use when it is unpublished. The caller owns
     * the returned lease from acceptance; preparation and late candidates remain here.
     */
    public synchronized ResourceLease acquirePreview(ModelContent content) {
        var request = request(content.modelId(), RenderTargetIds.PLAYER, "", ModelResourcePurpose.GUI, null);
        var published = catalogs.get().find(content.modelId()).map(ClientCatalogEntry::content)
            .filter(current -> sameSource(current, content));
        return published.isPresent() ? getOrStart(request) : acquireDetachedPreview(content, null);
    }

    /**
     * Acquires fixed, verified input for export or management preview generation. Only exact existing Ready may be
     * reused; new work has no Catalog publication or ordinary session-fetcher authority.
     */
    public synchronized ResourceLease acquireDetachedPreview(ModelContent content, RemoteChunkFetcher fetcher) {
        requireAvailable();
        var request = request(content.modelId(), RenderTargetIds.PLAYER, "", ModelResourcePurpose.GUI, null);
        if (!ModelTextureLimit.allows(content.modelFile()))
            return ResourceLease.missing(request);
        var published = catalogs.get().find(content.modelId()).filter(entry -> sameSource(entry.content(), content));
        if (published.isPresent() && permitsAcquisition(request)) {
            var ready = findReady(request);
            if (ready.isPresent())
                return ready.orElseThrow();
        }
        var path = published.map(ClientCatalogEntry::displayPath).orElseGet(content::sourcePath);
        var key = resolveEffectiveKey(content.representation().view().getManifest(), request);
        try (var ignored = StorageTrace.use(clientTrace())) {
            return renderTargets
                .getOrStartDetached(
                    request, content, key, (work, done) -> loadContent(work, content, key, path, () -> fetcher,
                        processOwner, content, ModelResourceFailures.none(), done),
                    processOwner, WorkPriority.BACKGROUND);
        }
    }

    private static boolean sameSource(ModelContent published, ModelContent fixed) {
        var left = published.storageBinding();
        var right = fixed.storageBinding();
        return published.representation().identity().equals(fixed.representation().identity())
            && (left == null ? right == null : right != null && left.region() == right.region());
    }

    public void disconnect(Object owner) {
        Object workOwner;
        synchronized (this) {
            if (sessionOwner != owner) {
                throw new IllegalStateException("Client model epoch is not current");
            }
            workOwner = sessionOwner.workOwner;
            sessionOwner = null;
        }
        renderTargets.clearSession(workOwner);
    }

    public boolean permitsAcquisition(ResourceRequest request) {
        return catalogs.get().permitsRendering(request.modelId());
    }

    public void tick() {
        try (var ignored = StorageTrace.use(clientTrace())) {
            contentStore.tick();
            renderTargets.tick();
        }
    }

    public int loadingCount() {
        return renderTargets.loadingCount();
    }

    public void reportActiveFailure(ModelContent version, boolean fallbackAvailable) {
        var path = catalogs.get().find(version.modelId()).filter(entry -> sameSource(entry.content(), version))
            .map(ClientCatalogEntry::displayPath).orElseGet(version::sourcePath);
        notifications.report(version, path, fallbackAvailable ? ModelFailureNotificationAggregator.Outcome.FALLBACK
            : ModelFailureNotificationAggregator.Outcome.STOPPED);
    }

    public void reportActiveUse(ResourceRequest request) {
        if (request.modelId().isIntrinsicDefault())
            return;
        var resolved = resolve(request, !request.purpose().isGui());
        if (resolved == null)
            return;
        var texturePrefix = resolved.key().targetId() + "/" + resolved.key().selectedTexture() + "/";
        var animationPrefix = resolved.key().targetId() + "/";
        if (failures.hasMatching(resolved.entry().content(), ModelFailureRegistry.Stage.TEXTURE,
            resource -> resource.startsWith(texturePrefix))
            || failures.hasMatching(resolved.entry().content(), ModelFailureRegistry.Stage.ANIMATION,
                resource -> resource.startsWith(animationPrefix))) {
            notifications.report(resolved.entry().content(), resolved.entry().displayPath(),
                ModelFailureNotificationAggregator.Outcome.PARTIAL);
        }
    }

    /**
     * Admits a new playback and captures an independent exact-media reading capability. The admitted capability does
     * not depend on the originating target lease staying open.
     *
     * <p>
     * <b>Seam:</b> [playback admission](docs/architecture/model-management/audio/overview.md#接纳与读取).
     *
     * @param source the non-null verified media source with its retained first chunk
     * @return an owned sequential capability bound to this representation and the captured fetcher
     * @throws AssetLoadException if current policy, membership or representation rejects new playback
     * @throws IllegalStateException if required default resources are unavailable
     */
    public VerifiedChunkAccess resolveSound(SoundSource source) throws AssetLoadException {
        Objects.requireNonNull(source, "source");
        requireAvailable();
        if (!catalogs.get().permitsRuntimeContent(source.modelId())) {
            throw AssetLoadException.access("Current content policy denies new audio playback");
        }
        var entry = catalogs.get().find(source.modelId())
            .orElseThrow(() -> AssetLoadException.access("Model audio is no longer accessible"));
        if (!entry.content().representation().identity().equals(source.representation())) {
            throw AssetLoadException.access("Model audio representation is no longer current");
        }
        var context = currentWorkContext();
        return VerifiedChunkAccess.create(source,
            source.modelId().isIntrinsicDefault() ? entry.content() : contentStore.exact(entry.content()),
            source.modelId().isIntrinsicDefault() ? null : context.fetcher(), workers, hostExecutor);
    }

    private void loadContent(FlightWork work, ModelContent content, RenderTargetKey key, String modelPath,
        Supplier<RemoteChunkFetcher> fetcher, Object owner, Object detached, ModelResourceFailures failures,
        BiConsumer<LoadResult, Throwable> done) {
        if (!(content instanceof RemoteModelContent remote)) {
            work.onCancel(loader.load(work.cancelled(), work.dispatch(), content, key, null, false, owner, detached,
                failures, modelPath, (result, error) -> {
                    done.accept(result, error);
                    if (result instanceof LoadResult.Failed failed
                        && failed.failure().cause() instanceof AssetLoadException asset
                        && asset.reason() == AssetLoadException.Reason.CONTENT && content.storageBinding() != null)
                        content.storageBinding().reportCorruption(problem -> clientTrace().error(TraceCategory.RESOURCE,
                            "Failed to revoke converted model " + modelPath, problem));
                }));
            return;
        }
        var texture = loader.selectTexture(remote.modelFile(), key);
        work.onCancel(remote.prepareTarget(work.cancelled(), key.targetId(), texture.components(), fetcher, work,
            work.dispatch(), (prepared, error) -> {
                if (error != null) {
                    if (error instanceof Error)
                        done.accept(null, error);
                    else {
                        Throwable cause = error;
                        if (error instanceof RejectedExecutionException
                            || error instanceof IOException && !(error instanceof AssetLoadException))
                            cause = AssetLoadException.access("Remote target preparation unavailable", error);
                        else if (!(error instanceof AssetLoadException) && !(error instanceof CancellationException))
                            cause = AssetLoadException.content("Failed to prepare remote target", error);
                        done.accept(ModelRenderTargetLoader.failure(cause), null);
                    }
                } else if (prepared == null)
                    done.accept(LoadResult.Missing.INSTANCE, null);
                else
                    work.onCancel(loader.load(work.cancelled(), work.dispatch(), prepared, key, texture, false, owner,
                        detached, failures, modelPath, done));
            }));
    }

    private void initializeDefault(ClientCatalogProjection.LocalCatalogState state) {
        var startedAt = System.nanoTime();
        var handle = (ManagedContainer)Objects
            .requireNonNull(state.snapshot().intrinsicDefault(), "Required intrinsic default was not found").binding()
            .content();
        var targets = handle.view().getRenderTargets();
        int count = targets.stream().mapToInt(target -> target.getTextureNames().size()).sum();
        if (count == 0)
            throw new IllegalStateException("Builtin default model contains no render targets");
        var loaded = new ArrayList<DefaultTargetLoad>(count);
        for (var target : targets)
            for (var texture : target.getTextureNames()) {
                var targetId = target.id();
                var request =
                    request(PublishedModelId.INTRINSIC_DEFAULT, targetId, texture, ModelResourcePurpose.FULL, null);
                var key = resolveEffectiveKey(handle.representation().view().getManifest(), request);
                var lease = renderTargets.getOrStartRequiredAsync(request, handle, key,
                    (work,
                        done) -> work.onCancel(loader.load(work.cancelled(), work.dispatch(), handle, key, true,
                            processOwner, null, ModelResourceFailures.none(), done)),
                    currentLookup(handle, false), processOwner, hostExecutor);
                leaseOwnership.addRequired(lease);
                renderTargets.whenRequiredTerminal(lease, result -> {
                    try {
                        if (!(result instanceof AcquireResult.Ready ready)) {
                            leaseOwnership.removeRequired(lease);
                            defaultInitialization.completeExceptionally(
                                result instanceof AcquireResult.Failed failed ? failed.failure().cause()
                                    : new IllegalStateException("Required model target is missing"));
                            return;
                        }
                        synchronized (loaded) {
                            loaded.add(new DefaultTargetLoad(targetId, texture, ready.target()));
                            if (loaded.size() != count)
                                return;
                            publishRequiredDefault(requiredDefaultPublication(handle, loaded));
                        }
                        YesSteveModel.LOGGER.info(
                            "Finished builtin default model initialization targets={} elapsedMs={}", count,
                            Duration.ofNanos(System.nanoTime() - startedAt).toMillis());
                        defaultInitialization.complete(null);
                    } catch (Throwable error) {
                        defaultInitialization.completeExceptionally(error);
                    }
                });
            }
    }

    private RequiredDefaultPublication requiredDefaultPublication(ManagedContainer handle,
        List<DefaultTargetLoad> loaded) {
        var selected = loaded.stream().filter(load -> load.targetId().equals(RenderTargetIds.PLAYER))
            .filter(load -> load.texture()
                .equals(resolveEffectiveKey(handle.representation().view().getManifest(),
                    request(PublishedModelId.INTRINSIC_DEFAULT, load.targetId(), "", ModelResourcePurpose.FULL, null))
                    .selectedTexture()))
            .findFirst()
            .orElseThrow(() -> new IllegalStateException("Builtin default model contains no player render target"));
        var sources = new LinkedHashMap<String, DefaultAnimationRuntime.Source>();
        loaded.forEach(load -> load.renderTarget().defaultSources().forEach((domain, source) -> {
            var previous = sources.putIfAbsent(domain, source);
            if (previous != null && !previous.equals(source))
                throw new IllegalStateException("Conflicting default source domain: " + domain);
        }));
        return new RequiredDefaultPublication(selected.renderTarget(), Map.copyOf(sources),
            handle.view().getPlayer().roamingFields());
    }

    private synchronized void publishRequiredDefault(RequiredDefaultPublication publication) {
        if (closed) {
            throw new CancellationException("Render-target manager was closed");
        }
        defaultAnimations.publishSources(publication.sources(), publication.selfPlayerMain());
        defaultRenderTarget = publication.selectedTarget();
    }

    private static void traceLoad(ModelRenderTargetLoader.LoadResult result, long startedAt, ModelId hash, String path,
        String targetId, String texture, String source) {
        var elapsed = Duration.ofNanos(System.nanoTime() - startedAt).toMillis();
        if (result instanceof ModelRenderTargetLoader.LoadResult.Ready) {
            YesSteveModel.LOGGER.debug(
                "Loaded model render target hash={} path={} target={} texture={} source={} elapsedMs={}", hash, path,
                targetId, texture, source, elapsed);
        }
    }

    private record DefaultTargetLoad(String targetId, String texture, ModelRenderTarget renderTarget) {
    }

    private record RequiredDefaultPublication(ModelRenderTarget selectedTarget,
        Map<String, DefaultAnimationRuntime.Source> sources, List<String> selfPlayerMain) {
    }

    private static ModelResourceFailures resourceFailures(ModelFailureRegistry failures, ModelFileIdentity identity) {
        return new ModelResourceFailures() {
            @Override
            public ModelResourceFailureGate texture(String resource) {
                return gate(ModelFailureRegistry.Stage.TEXTURE, resource);
            }

            @Override
            public ModelResourceFailureGate animation(String resource) {
                return gate(ModelFailureRegistry.Stage.ANIMATION, resource);
            }

            private ModelResourceFailureGate gate(ModelFailureRegistry.Stage stage, String resource) {
                return failures.gate(identity, stage, resource, ignored -> {
                });
            }
        };
    }

    private ResourceLease acquire(ResourceRequest request, ResolvedResource resolved, WorkContext context,
        WorkPriority priority, boolean offline, boolean allowFallback) {
        var entry = resolved.entry();
        var content = runtimeContent(resolved);
        var key = resolved.key();
        ModelRenderTargetCache.Loader preparation = (work, done) -> {
            var startedAt = System.nanoTime();
            loadContent(work, content, key, entry.displayPath(), context::fetcher, context.owner(), null,
                resourceFailures(failures, entry.content().representation().identity()), (result, error) -> {
                    done.accept(result, error);
                    traceLoad(result, startedAt, entry.modelHash(), entry.displayPath(), key.targetId(),
                        key.selectedTexture(), entry.origin().name().toLowerCase(Locale.ROOT));
                });
        };
        var current = currentLookup(content, allowFallback);
        try (var ignored = StorageTrace.use(context.trace())) {
            return offline
                ? renderTargets.getOrStartOffline(request, content, key, preparation, current, context.owner(),
                    priority)
                : renderTargets.getOrStart(request, content, key, preparation, current, context.owner(), priority);
        }
    }

    private synchronized WorkContext currentWorkContext() {
        return sessionOwner == null ? new WorkContext(processOwner, null, clientTrace())
            : new WorkContext(sessionOwner.workOwner, sessionOwner, clientTrace());
    }

    private static TraceContext clientTrace() {
        var request = StorageTrace.current();
        return request == null ? ClientTrace.context() : request;
    }

    private void requireCurrentWorkContext(WorkContext context) {
        // Validation and acquisition share this monitor with session retirement.
        if (closed
            || context.owner() != processOwner && (sessionOwner == null || context.owner() != sessionOwner.workOwner)) {
            throw new CancellationException("Render-target work owner is no longer current");
        }
    }

    private @Nullable ResolvedResource resolve(ResourceRequest request, boolean allowFallback) {
        if (!bakeProfile.equals(request.bakeProfile())) {
            throw new IllegalArgumentException("Unsupported bake profile: " + request.bakeProfile().key());
        }
        var binding = request.modelId().isIntrinsicDefault() ? intrinsicBinding(request.targetId())
            : subjectBinding(request.expressionBinding().bindingPlan().rootSubjectType().orElse(null));
        if (!binding.equals(request.expressionBinding())) {
            throw new IllegalArgumentException("Resource expressionBinding is not current");
        }
        var entry = catalogs.get().find(request.modelId())
            .orElseThrow(() -> new IllegalArgumentException("Unknown model id: " + request.modelId()));
        var key = resolveKey(entry.displayRepresentation().view().getManifest(), request, allowFallback);
        return key == null ? null : new ResolvedResource(entry, key);
    }

    private CurrentLookup currentLookup(ModelContent content, boolean allowFallback) {
        var region = regionOf(content);
        return (identity, key, request) -> isCurrent(identity, region, key, request, allowFallback);
    }

    private static @Nullable CacheRegion regionOf(ModelContent content) {
        var storage = content.storageBinding();
        return storage == null ? null : storage.region();
    }

    private boolean isCurrent(ModelFileIdentity identity, @Nullable CacheRegion region, RenderTargetKey key,
        ResourceRequest request, boolean allowFallback) {
        var catalog = catalogs.get();
        if (!bakeProfile.equals(request.bakeProfile()) || !catalog.permitsRendering(request.modelId())) {
            return false;
        }
        var entry = catalog.find(request.modelId()).orElse(null);
        if (entry == null || !entry.content().representation().identity().equals(identity)
            || regionOf(entry.content()) != region) {
            return false;
        }
        try {
            return key.equals(resolveKey(entry.displayRepresentation().view().getManifest(), request, allowFallback));
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    public static RenderTargetKey resolveEffectiveKey(ManifestProto manifest, ResourceRequest request) {
        return Objects.requireNonNull(resolveKey(manifest, request, true));
    }

    private static @Nullable RenderTargetKey resolveKey(ManifestProto manifest, ResourceRequest request,
        boolean allowFallback) {
        var target = ModelManifestLookup.target(manifest, request.targetId());
        var requested = request.requestedTexture();
        var selected = requested;
        if (requested.isEmpty()) {
            selected = ModelManifestLookup.chooseTexture(manifest, target, "");
        } else if (!containsTexture(target, requested)) {
            if (!allowFallback)
                return null;
            selected = ModelManifestLookup.chooseTexture(manifest, target, "");
        }
        return new RenderTargetKey(request.targetId(), selected, request.bakeProfile(), request.expressionBinding(),
            request.purpose(), request.modelId().role());
    }

    private static boolean containsTexture(RenderTargetProto target, String name) {
        for (var texture : target.textures().object2ObjectEntrySet()) {
            if (texture.getKey().equals(name)) {
                return true;
            }
        }
        return false;
    }

    private ModelContent runtimeContent(ResolvedResource resolved) {
        return resolved.key().role() == PublishedModelId.Role.INTRINSIC_DEFAULT ? resolved.entry().content()
            : contentStore.exact(resolved.entry().content());
    }

    private ResourceLease requiredReady(ResourceRequest request, ResolvedResource resolved, boolean allowFallback) {
        var content = resolved.entry().content();
        return renderTargets
            .findReady(request, content, resolved.key(), currentLookup(content, allowFallback), clientTrace())
            .orElseThrow(() -> new IllegalStateException("Required intrinsic resource was not retained: " + request));
    }

    private void requireAvailable() {
        var initialization = defaultInitialization;
        if (closed || initialization == null || !initialization.isDone() || initialization.isCompletedExceptionally()) {
            throw new IllegalStateException("Builtin default resources are not ready");
        }
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            defaultRenderTarget = null;
        }
        Throwable failure = null;
        failure = closeOwned(leaseOwnership, failure);
        failure = closeOwned(defaultAnimations::clear, failure);
        failure = closeOwned(notifications, failure);
        failure = closeOwned(renderTargets, failure);
        failure = closeOwned(loader, failure);
        failures.clear();
        if (failure instanceof RuntimeException error)
            throw error;
        if (failure instanceof Error error)
            throw error;
        if (failure != null)
            throw new IllegalStateException("Failed to close client render-target resources", failure);
    }

    private static Throwable closeOwned(AutoCloseable owner, Throwable failure) {
        try {
            owner.close();
        } catch (Throwable closeFailure) {
            if (failure == null)
                return closeFailure;
            failure.addSuppressed(closeFailure);
        }
        return failure;
    }

    private record ResolvedResource(ClientCatalogEntry entry, RenderTargetKey key) {
    }

    private record WorkContext(Object owner, SessionOwner session, TraceContext trace) {
        RemoteChunkFetcher fetcher() {
            return session == null ? null : session.remoteFetcher;
        }
    }

    private static final class SessionOwner {
        private final Object workOwner;
        private final boolean remote;

        private SessionOwner(Object workOwner, boolean remote) {
            this.workOwner = workOwner;
            this.remote = remote;
        }

        private volatile RemoteChunkFetcher remoteFetcher;
    }
}
