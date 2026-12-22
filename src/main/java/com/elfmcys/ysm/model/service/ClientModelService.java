package com.elfmcys.ysm.model.service;

import com.elfmcys.ysm.command.sub.CacheCommand;
import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.client.ClientRenderContext;
import com.elfmcys.ysm.client.physics.recording.PhysicsRecordings;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.client.compat.IrisCompat;
import com.elfmcys.ysm.expression.host.MolangExtensionLoader;
import com.elfmcys.ysm.model.resource.client.asset.ClientAssetBatch;
import com.elfmcys.ysm.model.resource.client.BakeProfile;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.api.client.audio.AudioBackends;
import com.elfmcys.ysm.client.sound.instance.AudioPlaybackFactory;
import com.elfmcys.ysm.client.sound.instance.MinecraftAudioHost;
import com.elfmcys.ysm.expression.aot.ExpressionEngineMetrics;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.model.resource.client.render.RegionalBakeStores;
import com.elfmcys.ysm.expression.host.HostAvailability;
import com.elfmcys.ysm.model.session.client.ClientCatalogSnapshot;
import com.elfmcys.ysm.model.catalog.ReloadResult;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.resource.client.asset.ClientAssetRepository;
import com.elfmcys.ysm.model.session.client.ClientCatalogProjection;
import com.elfmcys.ysm.model.session.client.RemoteCatalogActivation;
import com.elfmcys.ysm.model.resource.client.ClientModelRenderTargetManager;
import com.elfmcys.ysm.model.resource.client.SoundSource;
import com.elfmcys.ysm.model.resource.client.audio.ClientAudioRuntime;
import com.elfmcys.ysm.model.resource.client.preview.ClientPreviewGenerator;
import com.elfmcys.ysm.model.resource.client.render.ModelRenderTargetLoader;
import com.elfmcys.ysm.model.resource.client.render.DefaultAnimationRuntime;
import com.elfmcys.ysm.client.texture.CustomTexture;
import com.elfmcys.ysm.model.ModelSystem;
import com.elfmcys.ysm.util.ThreadScheduling;
import com.elfmcys.ysm.util.ThreadScheduling.ThreadRole;
import com.elfmcys.ysm.util.ThreadScheduling.ThreadPolicy;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelScanReport;
import com.elfmcys.ysm.model.domain.RenderTargetIds;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelStore;
import com.elfmcys.ysm.model.resource.RuntimeContentStore;
import com.elfmcys.ysm.model.storage.PreviewStore;
import com.elfmcys.ysm.natives.image.ImageSource;
import com.elfmcys.ysm.natives.NativeRuntime;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.file.Path;
import net.minecraft.resources.ResourceLocation;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.network.Connection;
import com.elfmcys.ysm.network.session.SessionMode;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.network.NetworkHandler;
import com.elfmcys.ysm.model.selection.ClientSelectionOwner;
import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator;
import org.jetbrains.annotations.Nullable;
import com.elfmcys.ysm.model.catalog.builtin.BuiltinModelIndex;
import com.elfmcys.ysm.model.session.client.RemoteMetadataFetcher;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkFetcher;
import com.elfmcys.ysm.client.event.RegisterEntityRenderersEvent;
import com.elfmcys.ysm.config.ClientConfig;

/**
 * Client composition boundary for catalog projection, resource acquisition, and demand progression.
 *
 * <p>
 * Invariant: a published service has completed required preparation and transferred its close responsibility to the
 * process system. Ordinary catalog activation is a separate operation.
 *
 * <p>
 * Execution: live client operations run in the render owner's window. Publication accessors are thread-visible
 * snapshots, not lifetime pins. Controlled domain closure excludes new operations and follows entity retirement; JVM
 * termination abandons the process domain.
 *
 * <p>
 * Ownership: child accessors borrow service-owned components. Acquired leases, batches, and playback uses retain their
 * own release obligations; disconnect does not close the process system.
 *
 * <p>
 * Seam: implements [client startup](docs/architecture/runtime/overview.md#启动与进入世界) and [client
 * shutdown](docs/architecture/runtime/overview.md#结束与替换). Resource results follow the [client-resource
 * contract](docs/architecture/model-management/client-resources/overview.md#seam-contract) and do not imply entity
 * installation.
 */
public final class ClientModelService implements AutoCloseable {
    private static volatile ClientModelService INSTANCE;

    private final ModelSystem system;
    private final CacheCommand.Feedback cacheCommands;
    private final PhysicsRecordings physicsRecordings;
    private final RegionalBakeStores bakeStores;
    private final ClientResourceScheduler scheduler;
    private final ScheduledThreadPoolExecutor notificationTimer;
    private final ClientCatalogProjection catalogManager;
    private final ClientAssetRepository assetRepository;
    private final ClientModelRenderTargetManager renderTargetManager;
    private final ClientAudioRuntime audioRuntime;
    private final ClientPreviewGenerator previewOperations;
    private @Nullable ClientSessionScope scope;
    private final Path gameDirectory;

    private RemoteModelStore remoteStore;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final java.util.concurrent.CountDownLatch closeCompleted = new java.util.concurrent.CountDownLatch(1);
    private volatile Thread closingThread;
    private final StartupModelWarmup startupWarmup;

    private ClientModelService(ModelSystem system, ClientResourceScheduler scheduler,
        ScheduledThreadPoolExecutor notificationTimer, ClientCatalogProjection catalogManager,
        ClientAssetRepository assetRepository, ClientModelRenderTargetManager renderTargetManager,
        ClientPreviewGenerator previewOperations, RegionalBakeStores bakeStores, Path gameDirectory) {
        this.bakeStores = bakeStores;
        this.system = java.util.Objects.requireNonNull(system, "system");
        cacheCommands = new CacheCommand.Feedback(system.storage());
        physicsRecordings = new PhysicsRecordings(system.paths().physicsRecordingsRoot());
        this.scheduler = scheduler;
        this.notificationTimer = notificationTimer;
        this.catalogManager = catalogManager;
        this.assetRepository = assetRepository;
        this.renderTargetManager = renderTargetManager;
        this.audioRuntime = new ClientAudioRuntime(scheduler.backgroundExecutor(), renderTargetManager::resolveSound,
            new MinecraftAudioHost(), AudioBackends.freeze().orElse(null));
        this.previewOperations = previewOperations;
        this.gameDirectory = gameDirectory;
        catalogManager.adopt(null);
        startupWarmup = new StartupModelWarmup(() -> {
            var minecraft = Minecraft.getInstance();
            return new StartupModelWarmup.HostState(minecraft.player != null, renderTargetManager.hasActiveSession(),
                renderTargetManager.isRemoteSession(), ClientConfig.NETWORK_SESSION_MODE.get(),
                minecraft.getUser().getProfileId());
        }, new StartupModelWarmup.ClientInputs(system.catalog(), system.storage().preferences(), catalogManager,
            renderTargetManager, RuntimeTrace.client().context()), failure -> {
                if (ClientTrace.context().enabled(TraceCategory.RESOURCE))
                    YesSteveModel.LOGGER.debug("Startup model warmup failed", failure);
            });
    }

    private ClientModelService(ModelSystem system, ClientResourceScheduler scheduler,
        ScheduledThreadPoolExecutor notificationTimer, ClientCatalogProjection catalogManager,
        ClientAssetRepository assetRepository, ClientModelRenderTargetManager renderTargetManager, Path gameDirectory) {
        this(system, scheduler, notificationTimer, catalogManager, assetRepository, renderTargetManager, null, null,
            gameDirectory);
    }

    static BootstrapCandidate createCandidate(ModelSystem system, Supplier<ExpressionHost> expressionHost) {
        var threadCount = Math.max(2, Math.min(8, NativeRuntime.availableProcessors() / 2));
        var candidateScheduler = new ClientResourceScheduler(threadCount);
        ScheduledThreadPoolExecutor candidateTimer = null;
        RegionalBakeStores candidateStores = null;
        ModelRenderTargetLoader candidateLoader = null;
        ClientCatalogProjection candidateCatalog = null;
        ClientModelRenderTargetManager candidateTargets = null;
        ClientPreviewGenerator candidatePreviews = null;
        boolean ownsDevice = false;
        try {
            candidateTimer = new ScheduledThreadPoolExecutor(1, runnable -> {
                var thread = new Thread(
                    ThreadScheduling.entry(ThreadRole.CLIENT_NOTIFICATION_TIMER, ThreadPolicy.BELOW_NORMAL, runnable),
                    "YSM Client Notification Timer");
                thread.setDaemon(true);
                return thread;
            });
            candidateTimer.setRemoveOnCancelPolicy(true);
            candidateTimer.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
            candidateTimer.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
            var background = candidateScheduler.backgroundExecutor();
            var storage = system.storage();
            var gameDirectory = system.paths().gameDirectory();
            var builtins = system.builtins();
            candidateCatalog = new ClientCatalogProjection(system.catalog());
            var defaultAnimations = new DefaultAnimationRuntime(system.builtinContract());
            candidateStores = new RegionalBakeStores(storage, expressionHost.get(), new ExpressionEngineMetrics());
            var renderTargetLoader = new ModelRenderTargetLoader(candidateStores, candidateScheduler, defaultAnimations,
                IrisCompat.isInstalled(), ClientModelService::executeOnRenderThread);
            candidateLoader = renderTargetLoader;
            var contentStore = new RuntimeContentStore(
                error -> ClientTrace.context().error(TraceCategory.RESOURCE, "Model source failure", error));
            candidateTargets =
                new ClientModelRenderTargetManager(candidateCatalog::snapshot, renderTargetLoader, defaultAnimations,
                    candidateScheduler, candidateTimer, ClientModelService::executeOnRenderThread, contentStore);
            var previewStore = system.previews();
            var previews = new ClientPreviewGenerator(candidateTargets, previewStore,
                com.elfmcys.ysm.client.gui.PreviewRenderHost::render, ClientModelService::executeOnRenderThread,
                candidateScheduler);
            candidatePreviews = previews;
            var candidateAssets = new ClientAssetRepository(candidateCatalog, contentStore, previewStore, background,
                previews::resolveLocal, previews::probeRemote, previews::resolveRemoteReply);
            candidateCatalog.setListener(candidateTargets::catalogChanged);
            // Required FULL targets precede INSTANCE publication and normal render frames.
            ClientRenderContext.initialize(candidateStores.shaders(),
                candidateScheduler.dispatch(WorkPriority.LOCAL_PLAYER), background,
                ClientModelService::executeOnRenderThread, candidateTimer);
            ownsDevice = true;
            var required = candidateTargets.startRequired(candidateCatalog.initialize());
            return new BootstrapCandidate(new ClientModelService(system, candidateScheduler, candidateTimer,
                candidateCatalog, candidateAssets, candidateTargets, candidatePreviews, candidateStores, gameDirectory),
                required);
        } catch (Throwable error) {
            var failure = unwrap(error);
            if (candidatePreviews != null) {
                try {
                    candidatePreviews.close();
                } catch (Throwable closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            if (candidateTargets != null) {
                try {
                    candidateTargets.close();
                } catch (Throwable closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            if (candidateTargets == null && candidateLoader != null) {
                try {
                    candidateLoader.close();
                } catch (Throwable closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            if (candidateCatalog != null) {
                try {
                    candidateCatalog.close();
                } catch (Throwable closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            if (ownsDevice)
                closeOwned(ClientRenderContext::shutdown, failure);
            try {
                finishExecutors(candidateScheduler, candidateTimer);
            } catch (Throwable closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            closeOwned(candidateStores, failure);
            throw sneakyThrow(failure);
        }
    }

    /**
     * Completes required preparation before publishing the service; returns the existing service if running.
     *
     * <p>
     * Requires: non-null process system and fixed host availability, in the client setup render-owner window. Repeated
     * calls do not reconfigure the existing service from the supplied arguments.
     *
     * <p>
     * Execution: may block while pumping host work for required preparation. Ordinary catalog activation does not wait
     * for a scan result.
     *
     * <p>
     * Failure: required preparation or ownership rejection closes the private candidate and propagates the original
     * cause. Ordinary catalog failure does not revoke an already published service.
     */
    public static synchronized ClientModelService start(ModelSystem system, HostAvailability availability) {
        java.util.Objects.requireNonNull(system, "system");
        java.util.Objects.requireNonNull(availability, "availability");
        if (INSTANCE != null) {
            return INSTANCE;
        }
        var candidate =
            publishRequired(() -> createCandidate(system, () -> MolangExtensionLoader.createHost(availability)),
                ClientModelService::completeRequired, value -> system.attachClientRuntime(value.service),
                value -> INSTANCE = value.service, () -> system.catalog().activate(RuntimeTrace.startup().context()));
        return candidate.service;
    }

    private static void completeRequired(BootstrapCandidate candidate) {
        var minecraft = Minecraft.getInstance();
        if (minecraft.isSameThread()) {
            minecraft.managedBlock(candidate.required::isDone);
        }
        candidate.required.join();
        ClientRenderContext.device().started();
    }

    private static void executeOnRenderThread(Runnable task) {
        var minecraft = Minecraft.getInstance();
        if (minecraft.isSameThread()) {
            task.run();
            return;
        }
        // BlockableEventLoop.execute may run inline during startup; tell keeps GPU publication
        // on the render owner while managedBlock drains the same task queue.
        minecraft.tell(task);
    }

    static <T extends AutoCloseable> T publishRequired(Supplier<T> factory, Consumer<T> completeRequired,
        Consumer<T> attach, Consumer<T> publish, Runnable activate) {
        T candidate = null;
        try {
            candidate = factory.get();
            completeRequired.accept(candidate);
            attach.accept(candidate);
        } catch (Throwable error) {
            var failure = unwrap(error);
            if (candidate != null) {
                try {
                    candidate.close();
                } catch (Throwable closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            throw sneakyThrow(failure);
        }
        publish.accept(candidate);
        activate.run();
        return candidate;
    }

    /**
     * Returns the borrowed published service; the reference does not prevent shutdown.
     *
     * @throws IllegalStateException if no client service is published
     */
    public static ClientModelService instance() {
        var service = INSTANCE;
        if (service == null) {
            throw new IllegalStateException("Client model service is not running");
        }
        return service;
    }

    /** Returns the current publication snapshot; absence does not start or await a service. */
    public static Optional<ClientModelService> current() {
        return Optional.ofNullable(INSTANCE);
    }

    public CompletableFuture<PreviewStore.EncodedPreview> managementPreview(ModelContent content,
        RemoteChunkFetcher fetcher) {
        if (closed.get() || previewOperations == null)
            return CompletableFuture
                .failedFuture(new java.util.concurrent.CancellationException("Client preview owner is closed"));
        return previewOperations.resolveEncoded(content, fetcher);
    }

    public ClientCatalogSnapshot catalog() {
        return catalogManager.snapshot();
    }

    public String describeSelection(SelectionTarget target) {
        var identity = target.identity();
        var path = catalog().find(identity).map(entry -> entry.displayPath())
            .orElse(identity.isIntrinsicDefault() ? "builtin:default" : "unavailable model");
        return target.texture().isEmpty() ? path : path + " (" + target.texture() + ")";
    }

    /** A remote session can replace the visible catalog without replacing the local scan report. */
    public ModelScanReport lastLocalReport() {
        return system.catalog().current().report();
    }

    public CompletableFuture<ReloadResult> reloadLocalCatalog() {
        return system.catalog().reload(ClientTrace.context());
    }

    public void beginConnection(Connection connection) {
        if (replaceConnection(connection))
            openConnection(connection, ClientConfig.NETWORK_SESSION_MODE.get(),
                NetworkHandler.isChannelPresent(connection), !Minecraft.getInstance().isLocalServer());
    }

    void beginConnection(Connection connection, SessionMode mode, boolean channelPresent, boolean missingServerNotice) {
        if (replaceConnection(connection))
            openConnection(connection, mode, channelPresent, missingServerNotice);
    }

    private boolean replaceConnection(Connection connection) {
        java.util.Objects.requireNonNull(connection);
        if (scope != null && scope.matches(connection))
            return false;
        retireScope();
        return true;
    }

    private void openConnection(Connection connection, SessionMode mode, boolean channelPresent,
        boolean missingServerNotice) {
        var session = new ClientModelSession(mode, channelPresent, system.catalog()::current);
        var candidate = new ClientSessionScope(this, connection, session, system.storage());
        try {
            boolean remote = !connection.isMemoryConnection() || session.state() != ClientModelSession.State.LOCAL;
            candidate.start(renderTargetManager.beginSession(startupWarmup.beginSession(remote), remote),
                missingServerNotice);
            scope = candidate;
            refreshCatalog();
        } catch (Throwable failure) {
            scope = null;
            closeOwned(candidate, failure);
            closeOwned(this::refreshCatalog, failure);
            if (failure instanceof IOException)
                throw new IllegalStateException("Failed to open the remote model store", failure);
            throw sneakyThrow(failure);
        }
    }

    private void retireScope() {
        var previous = scope;
        scope = null;
        if (previous != null) {
            try {
                previous.close();
            } finally {
                try {
                    RegisterEntityRenderersEvent.releaseFirstPersonArm();
                } finally {
                    refreshCatalog();
                }
            }
        }
    }

    void releaseSessionResources(Object resourceOwner) {
        try {
            audioRuntime.stopAll();
        } finally {
            if (resourceOwner != null)
                renderTargetManager.disconnect(resourceOwner);
        }
    }

    public ClientCatalogProjection catalogProjection() {
        return catalogManager;
    }

    void refreshCatalog() {
        catalogManager.adopt(scope == null ? null : scope.session());
    }

    public Optional<ClientModelSession> modelSession() {
        return scope == null ? Optional.empty() : Optional.of(scope.session());
    }

    public ClientModelSession.RuntimePermission worldRuntimePermission(ModelId modelId, boolean serverAssigned) {
        var connection = scope;
        if (connection != null)
            return connection.session().worldRuntimePermission(modelId, serverAssigned);
        return serverAssigned ? ClientModelSession.RuntimePermission.PENDING
            : ClientModelSession.RuntimePermission.ALLOWED;
    }

    @Nullable
    ClientSessionScope connectionScope() {
        return scope;
    }

    public Optional<com.elfmcys.ysm.capability.ClientPlayerStateOwner> playerState() {
        return Optional.ofNullable(scope).map(ClientSessionScope::entityModels);
    }

    public void reopenCatalog() {
        if (scope != null)
            scope.reopenCatalog();
    }

    public BuiltinModelIndex builtinContract() {
        return system.builtinContract();
    }

    public DefaultAnimationRuntime defaultAnimations() {
        return renderTargetManager.defaultAnimations();
    }

    RemoteCatalogActivation beginRemoteActivation(RemoteMetadataFetcher fetcher, RemoteChunkFetcher chunkFetcher,
        Object sessionOwner) throws IOException {
        renderTargetManager.bindRemoteFetcher(sessionOwner, chunkFetcher);
        return new RemoteCatalogActivation(catalogManager::localIndex, catalogManager.localState().snapshot(),
            remoteStore(), fetcher, scheduler.backgroundExecutor());
    }

    public boolean contains(ModelId hash) {
        return catalogManager.contains(hash);
    }

    public Optional<String> findRenderTarget(ModelId hash,
        com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind kind, ResourceLocation entityType) {
        return catalogManager.findRenderTarget(hash, kind, entityType);
    }

    public Optional<String> findIntrinsicRenderTarget(com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind kind,
        ResourceLocation entityType) {
        return catalogManager.findRenderTarget(com.elfmcys.ysm.model.domain.PublishedModelId.INTRINSIC_DEFAULT, kind,
            entityType);
    }

    public Optional<com.elfmcys.ysm.model.domain.PublishedModelId> resolvePath(String path) {
        return catalogManager.resolvePath(path);
    }

    public String displayPath(ModelId hash) {
        return catalogManager.displayPath(hash);
    }

    public String displayPath(com.elfmcys.ysm.model.domain.PublishedModelId modelId) {
        return catalogManager.displayPath(modelId);
    }

    public ModelRenderTarget defaultRenderTarget() {
        return renderTargetManager.defaultRenderTarget();
    }

    public BakeProfile bakeProfile() {
        return renderTargetManager.bakeProfile();
    }

    public ResourceRequest resourceRequest(ModelId modelId, String textureName) {
        return resourceRequest(modelId, RenderTargetIds.PLAYER, textureName);
    }

    public ResourceRequest resourceRequest(ModelId modelId, String targetId, String textureName) {
        return renderTargetManager.request(modelId, targetId, textureName);
    }

    public ResourceRequest resourceRequest(ModelId modelId, String targetId, String textureName,
        com.elfmcys.ysm.model.resource.client.ModelResourcePurpose purpose, Class<?> subjectType) {
        return renderTargetManager.request(modelId, targetId, textureName, purpose, subjectType);
    }

    public ResourceRequest resourceRequest(com.elfmcys.ysm.model.domain.PublishedModelId modelId, String targetId,
        String textureName) {
        return resourceRequest(modelId, targetId, textureName,
            com.elfmcys.ysm.model.resource.client.ModelResourcePurpose.FULL, null);
    }

    public ResourceRequest resourceRequest(com.elfmcys.ysm.model.domain.PublishedModelId modelId, String targetId,
        String textureName, com.elfmcys.ysm.model.resource.client.ModelResourcePurpose purpose, Class<?> subjectType) {
        return renderTargetManager.request(modelId, targetId, textureName, purpose, subjectType);
    }

    public ResourceRequest defaultResourceRequest(String targetId) {
        return renderTargetManager.defaultRequest(targetId);
    }

    public ResourceRequest defaultResourceRequest(String targetId,
        com.elfmcys.ysm.model.resource.client.ModelResourcePurpose purpose, Class<?> subjectType) {
        return renderTargetManager.defaultRequest(targetId, purpose, subjectType);
    }

    public ResourceLease getOrStart(ResourceRequest request) {
        return getOrStart(request, WorkPriority.BACKGROUND);
    }

    public ResourceLease getOrStart(ResourceRequest request, WorkPriority priority) {
        return renderTargetManager.getOrStart(request, priority);
    }

    public boolean permitsAcquisition(ResourceRequest request) {
        return renderTargetManager.permitsAcquisition(request);
    }

    public Optional<ResourceLease> findReady(ResourceRequest request) {
        return renderTargetManager.findReady(request);
    }

    public Optional<ResourceLease> findReadyForEntity(ResourceRequest request) {
        return renderTargetManager.findReadyForEntity(request);
    }

    public boolean hasReadyForEntity(ResourceRequest request) {
        return renderTargetManager.hasReadyForEntity(request);
    }

    boolean hasExactReady(ResourceRequest request) {
        return renderTargetManager.hasExactReady(request);
    }

    public @Nullable ClientSelectionOwner selection() {
        return scope == null ? null : scope.selection();
    }

    public @Nullable ClientDemandCoordinator demands() {
        return scope == null ? null : scope.demands();
    }

    public ResourceLease getOrStartOffline(ResourceRequest request) {
        return getOrStartOffline(request, WorkPriority.BACKGROUND);
    }

    public ResourceLease getOrStartOffline(ResourceRequest request, WorkPriority priority) {
        return renderTargetManager.getOrStartOffline(request, priority);
    }

    public void reportActiveModelFailure(ModelContent version, boolean fallbackAvailable) {
        renderTargetManager.reportActiveFailure(version, fallbackAvailable);
    }

    public void reportActiveModelUse(ResourceRequest request) {
        renderTargetManager.reportActiveUse(request);
    }

    /** Returns an independent asset batch whose submission and close responsibility belong to the caller. */
    public ClientAssetBatch createAssetBatch() {
        var session = scope == null ? null : scope.session();
        return new ClientAssetBatch(
            assetRepository.openBatch(session, scope == null ? null : scope.protocol().presentations(),
                () -> (scope == null ? null : scope.session()) == session));
    }

    public CustomTexture createTexture(ImageSource source) {
        return new CustomTexture(source);
    }

    public AudioPlaybackFactory createSoundPlayback(SoundSource source) {
        return audioRuntime.createPlayback(source);
    }

    /** An earlier logout can arrive after another world has already opened. */
    public void disconnect(Connection connection) {
        if (scope != null && scope.matches(connection))
            retireScope();
    }

    /** A change of graphics capability does not revoke permission or restart metadata activation. */
    public void textureLimitChanged() {
        catalogManager.textureLimitChanged();
        startupWarmup.textureLimitChanged();
        if (scope != null)
            scope.selection().textureLimitChanged();
    }

    public void tick() {
        physicsRecordings.tick();
        cacheCommands.tick();
        system.tickCatalog();
        catalogManager.adoptLocalPublication();
        if (scope != null)
            scope.tick();
        if (scope != null)
            scope.selection().tick();
        system.tickStorage();
        system.tickServerRuntime();
        startupWarmup.tick();
        if (scope != null)
            scope.demands().tick();
        renderTargetManager.tick();
        audioRuntime.maintain();
        if (previewOperations != null) {
            previewOperations.tick();
        }
    }

    public com.elfmcys.ysm.model.catalog.CatalogScanProgress catalogProgress() {
        return catalogManager.scanProgress();
    }

    public CacheCommand.Feedback cacheCommands() {
        return cacheCommands;
    }

    public PhysicsRecordings physicsRecordings() {
        return physicsRecordings;
    }

    /**
     * Ends an unpublished candidate or a controlled service domain and drains its owned workers. JVM termination does
     * not invoke this operation or retire installed entities through this service.
     *
     * <p>
     * Execution: admission is serialized with publication; cleanup runs outside that monitor on the host owner. May
     * block without a timeout; must not run on an owned worker or depend on further host ticks. Interrupt status is
     * restored after draining.
     *
     * <p>
     * Failure: cleanup continues across owners and propagates the first cause with later causes suppressed. A later
     * close waits for the first cleanup without retaining the publication monitor.
     */
    @Override
    public void close() {
        final boolean closing;
        synchronized (ClientModelService.class) {
            closing = closed.compareAndSet(false, true);
            if (closing)
                closingThread = Thread.currentThread();
            if (INSTANCE == this) {
                INSTANCE = null;
            }
        }
        if (!closing) {
            awaitClose();
            return;
        }
        try {
            closeResourcesUnchecked();
        } finally {
            closingThread = null;
            closeCompleted.countDown();
        }
    }

    private void awaitClose() {
        if (Thread.currentThread() == closingThread)
            return;
        var interrupted = false;
        try {
            while (true) {
                try {
                    closeCompleted.await();
                    return;
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }

    private void closeResourcesUnchecked() {
        cacheCommands.close();
        Throwable failure = closeOwned(physicsRecordings, null);
        failure = closeOwned(startupWarmup, failure);
        failure = closeOwned(this::retireScope, failure);
        failure = closeOwned(audioRuntime, failure);
        failure = closeOwned(previewOperations, failure);
        failure = closeOwned(renderTargetManager, failure);
        if (bakeStores != null)
            failure = closeOwned(ClientRenderContext::shutdown, failure);
        failure = closeOwned(catalogManager, failure);
        failure = closeOwned(detachRemoteStore(), failure);
        try {
            finishExecutors(scheduler, notificationTimer);
        } catch (Throwable closeFailure) {
            if (failure == null)
                failure = closeFailure;
            else if (failure != closeFailure)
                failure.addSuppressed(closeFailure);
        }
        failure = closeOwned(bakeStores, failure);
        if (failure != null)
            throw sneakyThrow(failure);
    }

    static Throwable closeOwned(AutoCloseable owner, Throwable failure) {
        if (owner != null) {
            try {
                owner.close();
            } catch (Throwable closeFailure) {
                if (failure == null)
                    return closeFailure;
                if (failure != closeFailure)
                    failure.addSuppressed(closeFailure);
            }
        }
        return failure;
    }

    private static void finishExecutors(ClientResourceScheduler scheduler, ScheduledThreadPoolExecutor timer) {
        try {
            if (timer != null)
                timer.shutdown();
        } finally {
            scheduler.shutdown();
        }
        var interrupted = false;
        try {
            if (timer != null) {
                while (!timer.isTerminated()) {
                    try {
                        timer.awaitTermination(Long.MAX_VALUE, java.util.concurrent.TimeUnit.NANOSECONDS);
                    } catch (InterruptedException ignored) {
                        interrupted = true;
                    }
                }
            }
            while (true) {
                try {
                    scheduler.awaitTermination();
                    break;
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }

    static ModelExportService.Environment createExportEnvironment(net.minecraft.server.MinecraftServer server,
        java.util.function.Supplier<com.elfmcys.ysm.model.catalog.snapshot.ServerCatalog> catalog, TraceContext trace) {
        var service = instance();
        return new ModelExportService.Environment(server,
            () -> !service.closed.get() && Minecraft.getInstance().getSingleplayerServer() == server, catalog,
            request -> service.previewOperations.export(request, trace));
    }

    private synchronized RemoteModelStore remoteStore() throws IOException {
        if (closed.get()) {
            throw new IllegalStateException("Client model service is closed");
        }
        if (remoteStore == null) {
            remoteStore = RemoteModelStore.create(system.storage());
        }
        return remoteStore;
    }

    private synchronized RemoteModelStore detachRemoteStore() {
        var store = remoteStore;
        remoteStore = null;
        return store;
    }

    private static Throwable unwrap(Throwable error) {
        var current = error;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
            && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    static RuntimeException sneakyThrow(Throwable error) {
        ClientModelService.<RuntimeException>throwUnchecked(error);
        throw new AssertionError("unreachable");
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void throwUnchecked(Throwable error) throws E {
        throw (E)error;
    }

    private record BootstrapCandidate(ClientModelService service,
        CompletableFuture<Void> required) implements AutoCloseable {
        @Override
        public void close() {
            service.close();
        }
    }

}
