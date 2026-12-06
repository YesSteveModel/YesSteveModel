package com.elfmcys.ysm.model.service;

import com.elfmcys.ysm.command.sub.CacheCommand;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.diagnostics.TraceScope;
import com.elfmcys.ysm.config.ServerConfig;
import com.elfmcys.ysm.model.ModelRuntime;
import com.elfmcys.ysm.model.catalog.ReloadResult;
import com.elfmcys.ysm.model.catalog.ReloadStatus;
import com.elfmcys.ysm.model.catalog.ReloadableModelCatalog;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.catalog.snapshot.ServerCatalog;
import com.elfmcys.ysm.model.domain.ModelScanReport;
import com.elfmcys.ysm.model.session.server.ServerConnectionRegistry;
import com.elfmcys.ysm.model.session.server.ServerModelSession;
import com.elfmcys.ysm.model.storage.PreviewStorage;
import com.elfmcys.ysm.model.resource.server.ServerResourceRuntime;
import com.elfmcys.ysm.network.NetworkHandler;
import com.elfmcys.ysm.network.NetworkTrace;
import com.elfmcys.ysm.network.protocol.MessageDirection;
import com.elfmcys.ysm.network.dispatch.ResourceDispatchWorker;
import com.elfmcys.ysm.network.dispatch.SessionPublicationPacket;
import com.elfmcys.ysm.network.dispatch.TransportPort;
import com.elfmcys.ysm.network.forge.MinecraftStateHandler;
import com.elfmcys.ysm.network.forge.ModelSessionDelivery;
import com.elfmcys.ysm.network.forge.PlayerStateHandler;
import com.elfmcys.ysm.network.forge.ServerPlayerBinding;
import com.elfmcys.ysm.capability.EntityModelInfoCapability;
import com.elfmcys.ysm.capability.ModelInfoCapability;
import com.elfmcys.ysm.capability.ModelInfoCapabilityProvider;
import com.elfmcys.ysm.capability.ModelInfoSyncAssembler;
import com.elfmcys.ysm.network.dispatch.ServerAssetTransfers;
import com.elfmcys.ysm.network.dispatch.ServerPreviewWork;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.proto.network.MissingPreviewQueryProto;
import com.elfmcys.ysm.proto.network.PreviewUploadRequestProto;
import com.elfmcys.ysm.proto.network.PreviewUploadFragmentProto;
import com.elfmcys.ysm.proto.network.PreviewAvailableProto;
import com.elfmcys.ysm.proto.network.GenPreviewStartProto;
import com.elfmcys.ysm.network.forge.ForgeTransportPort;
import com.elfmcys.ysm.network.forge.SessionProtocolHandler;
import com.elfmcys.ysm.proto.network.MetadataPrefixRequestProto;
import com.elfmcys.ysm.proto.network.ModelChunkRequestProto;
import com.elfmcys.ysm.proto.network.ModelSessionClosedProto;
import com.elfmcys.ysm.proto.network.PresentationPageRequestProto;
import com.elfmcys.ysm.proto.network.ResourceTransferCancelProto;
import com.elfmcys.ysm.proto.network.SelectionChangeProto;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import net.minecraft.network.Connection;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.jetbrains.annotations.Nullable;
import us.hebi.quickbuf.ProtoMessage;

/** Side-local owner of the server catalog, connections, and global distribution worker. */
public final class ServerModelService implements AutoCloseable {
    private static volatile ServerModelService INSTANCE;

    private final MinecraftServer server;
    private final CacheCommand.Feedback cacheCommands;
    private final TraceScope trace;
    private final GameTrackingView tracking = GameTrackingView.live();
    private final ReloadableModelCatalog catalog;
    private final ResourceDispatchWorker dispatch;
    private final ModelExportService.Environment exports;
    private final ServerPreviewWork previewWork = new ServerPreviewWork();
    private final ReloadableModelCatalog.Subscription publicationSubscription;
    private final ServerConnectionRegistry<ConnectionState> connections = new ServerConnectionRegistry<>();
    private final AtomicBoolean publicationPending = new AtomicBoolean();
    private final PreviewStorage previews;
    private final ServerResourceRuntime serverResources;
    private final ServerCatalogReload manualReload;
    private volatile CatalogSnapshot publication;
    private boolean appliedCanSwitch = ServerConfig.CAN_SWITCH_MODEL.get();
    private com.elfmcys.ysm.model.session.server.RestrictedModelPolicy appliedPolicy;

    private ServerModelService(MinecraftServer server, TraceScope trace) {
        this.server = server;
        this.trace = trace;
        var system = ModelRuntime.system();
        cacheCommands = new CacheCommand.Feedback(system.storage());
        catalog = system.catalog();
        appliedPolicy = ServerConfig.modelPolicy();
        publication =
            com.elfmcys.ysm.model.session.server.RestrictedModelPolicy.classify(catalog.current(), appliedPolicy);
        previews = system.previews();
        serverResources = system.serverResources();
        manualReload = new ServerCatalogReload(catalog, serverResources);
        dispatch = new ResourceDispatchWorker(ServerModelService::dispatchSettings, trace.context());
        dispatch.start();
        exports = server.isDedicatedServer() ? null
            : net.minecraftforge.fml.DistExecutor.unsafeCallWhenOn(net.minecraftforge.api.distmarker.Dist.CLIENT,
                () -> () -> ClientModelService.createExportEnvironment(server, () -> new ServerCatalog(publication),
                    trace.context()));
        publicationSubscription = catalog.subscribe(() -> publicationPending.set(true));
    }

    /** Applies cross-owner catalog facts and transfer completions on the server tick. */
    public synchronized void tick() {
        if (INSTANCE != this) {
            return;
        }
        cacheCommands.tick();
        if (appliedCanSwitch != ServerConfig.CAN_SWITCH_MODEL.get()) {
            appliedCanSwitch = ServerConfig.CAN_SWITCH_MODEL.get();
            broadcastServerState(PlayerStateHandler.serverFlags());
        }
        var catalogChanged = publicationPending.getAndSet(false);
        var policy = ServerConfig.modelPolicy();
        if (catalogChanged || policy != appliedPolicy) {
            appliedPolicy = policy;
            publication =
                com.elfmcys.ysm.model.session.server.RestrictedModelPolicy.classify(catalog.current(), policy);
            for (var player : server.getPlayerList().getPlayers()) {
                try {
                    SessionProtocolHandler.publishCatalog(player, publication);
                } catch (RuntimeException failure) {
                    YesSteveModel.LOGGER.error("Failed to publish catalog to {}", player.getGameProfile().getName(),
                        failure);
                }
            }
        }
        if (exports != null)
            exports.tick();
        manualReload.tick();
        for (var player : server.getPlayerList().getPlayers()) {
            SessionProtocolHandler.refreshContentPolicy(player);
            flushModelDelivery(player);
        }
        connections.forEach(state -> state.assetTransfers.tick());
    }

    public static synchronized ServerModelService start(MinecraftServer server) {
        if (INSTANCE != null)
            INSTANCE.closeCurrent();
        var trace = RuntimeTrace.startServer();
        try {
            INSTANCE = new ServerModelService(server, trace);
        } catch (RuntimeException | Error failure) {
            RuntimeTrace.stopServer(trace);
            throw failure;
        }
        if (server.isDedicatedServer()) {
            INSTANCE.catalog.reload(trace.context());
        }
        return INSTANCE;
    }

    public static ServerModelService instance() {
        var service = INSTANCE;
        if (service == null) {
            throw new IllegalStateException("Server model service is not running");
        }
        return service;
    }

    public static Optional<ServerModelService> current() {
        return Optional.ofNullable(INSTANCE);
    }

    public CacheCommand.Feedback cacheCommands() {
        return cacheCommands;
    }

    public static synchronized void stop(MinecraftServer server) {
        if (INSTANCE != null && INSTANCE.server == server)
            INSTANCE.closeCurrent();
    }

    public TraceScope trace() {
        return trace;
    }

    public static TraceScope traceFor(MinecraftServer server) {
        var service = instance();
        if (service.server != server)
            throw new IllegalStateException("The command source does not own the active server trace scope");
        return service.trace;
    }

    public static @org.jetbrains.annotations.Nullable TraceContext networkTrace(MinecraftServer server) {
        var service = INSTANCE;
        return service != null && service.server == server ? service.trace.context() : null;
    }

    public Optional<ServerCatalog> catalog() {
        return Optional.of(new ServerCatalog(publication));
    }

    public synchronized ServerModelSession offerSession(ServerPlayer player, boolean syncRoaming) {
        if (INSTANCE != this) {
            throw new IllegalStateException("Server model service is not running");
        }
        var playerId = player.getUUID();
        var current = connections.current(playerId, player.connection.connection).orElse(null);
        if (current != null) {
            return current.session;
        }
        var session = new ServerModelSession(() -> publication, syncRoaming);
        session.bindSelection(() -> {
            var currentPlayer = server.getPlayerList().getPlayer(playerId);
            var capability = currentPlayer == null ? null : currentPlayer
                .getCapability(com.elfmcys.ysm.capability.ModelInfoCapabilityProvider.MODEL_INFO_CAP).orElse(null);
            return capability == null || capability.selection() == null
                ? new com.elfmcys.ysm.model.session.server.state.Selection.IntrinsicDefault()
                : capability.selection().selection();
        });
        var transport = new ForgeTransportPort(player.connection.connection);
        NetworkHandler.bindServerTrace(player.connection.connection, trace.context(), playerId);
        connections.replace(playerId, player.connection.connection, new ConnectionState(player, session, transport));
        return session;
    }

    public synchronized Optional<ServerModelSession> session(ServerPlayer player) {
        return player.connection == null ? Optional.empty() : session(player, player.connection.connection);
    }

    public synchronized Optional<ServerModelSession> session(ServerPlayer player, Connection connection) {
        return connections.current(player.getUUID(), connection).filter(state -> !state.closed)
            .map(state -> state.session);
    }

    public synchronized boolean runIfCurrent(ServerPlayer player, ServerModelSession owner, Runnable action) {
        return runIfCurrent(player, player.connection.connection, owner, action);
    }

    public synchronized boolean runIfCurrent(ServerPlayer player, Connection connection, ServerModelSession owner,
        Runnable action) {
        var state = connections.current(player.getUUID(), connection).orElse(null);
        if (state == null || state.closed || state.session != owner) {
            return false;
        }
        return connections.runIfCurrent(player.getUUID(), connection, state, action);
    }

    public synchronized void closeSession(ServerPlayer player) {
        connections.remove(player.getUUID(), player.connection.connection);
    }

    public synchronized boolean sendState(ServerPlayer player, us.hebi.quickbuf.ProtoMessage<?> message) {
        return sendState(player, message, false);
    }

    private boolean sendState(ServerPlayer player, us.hebi.quickbuf.ProtoMessage<?> message, boolean broadcast) {
        var state = connectionState(player);
        if (state == null) {
            NetworkTrace.stateQueue(trace.context(), player.getUUID(), message, broadcast, false);
            return false;
        }
        if (message instanceof SelectionChangeProto && state.session.active() && state.delivery.authorityPending()) {
            try {
                refreshSelectionBinding(player, state);
                if (!state.delivery.publishAuthority(player)) {
                    NetworkTrace.stateQueue(trace.context(), state.playerId, message, broadcast, false);
                    return false;
                }
                updatePublicationPending(state);
            } catch (RuntimeException failure) {
                failModelDelivery(player, failure);
                return false;
            }
        }
        return sendState(state, message, broadcast);
    }

    public enum SelectionNotice {
        ASSIGNMENT, PRODUCER, OBSERVERS
    }

    /** Records the current own disposition and marks any observer whose complete update did not enter its queue. */
    public synchronized void publishPlayerSelection(ServerPlayer subject, ModelInfoCapability capability,
        SelectionNotice notice) {
        var message = PlayerStateHandler.committedUpdate(subject.getId(), capability);
        var own = connectionState(subject);
        if (own != null && own.session.active() && notice != SelectionNotice.OBSERVERS) {
            try {
                var instanceId = playerInstanceId(subject);
                own.playerInstanceId = instanceId;
                if (notice == SelectionNotice.ASSIGNMENT) {
                    var observed = own.session.observedSelectionIntentId();
                    var selected = capability.selection();
                    own.delivery.setPendingSelection(selected.model().isIntrinsicDefault()
                        ? PlayerStateHandler.forcedDefault(message, instanceId, observed)
                        : PlayerStateHandler.directive(selected.model(), selected.texture(), instanceId, observed));
                } else {
                    own.delivery.setPendingSelection(null);
                }
                updatePublicationPending(own);
            } catch (RuntimeException failure) {
                failModelDelivery(subject, failure);
            }
        }
        for (var observer : tracking.observers(subject)) {
            if (observer == subject || sendState(observer, message, true))
                continue;
            var state = connectionState(observer);
            var relation = state == null ? null : state.modelTracking.get(subject.getId());
            if (relation != null && relation.subject() == subject) {
                state.pendingTracking.put(relation, true);
                updatePublicationPending(state);
            }
        }
        if (notice == SelectionNotice.PRODUCER)
            sendState(subject, message, true);
    }

    private static long playerInstanceId(ServerPlayer player) {
        var instanceId = ServerPlayerBinding.instanceId(player);
        if (instanceId <= 0)
            throw new IllegalStateException("No active player instance for selection delivery");
        return instanceId;
    }

    private void refreshSelectionBinding(ServerPlayer player, ConnectionState state) {
        if (!state.session.active())
            return;
        var instanceId = playerInstanceId(player);
        if (state.playerInstanceId == instanceId)
            return;
        state.playerInstanceId = instanceId;
        var capability = player.getCapability(ModelInfoCapabilityProvider.MODEL_INFO_CAP)
            .orElseThrow(() -> new IllegalStateException("Active player is missing model selection capability"));
        var selected = capability.selection();
        state.delivery.setPendingSelection(selected == null ? null : PlayerStateHandler.directive(selected.model(),
            selected.texture(), instanceId, state.session.observedSelectionIntentId()));
        updatePublicationPending(state);
    }

    public synchronized void sendTrackedState(ServerPlayer subject, us.hebi.quickbuf.ProtoMessage<?> message) {
        var recipients = new java.util.LinkedHashSet<>(tracking.observers(subject));
        recipients.add(subject);
        recipients.forEach(observer -> sendState(observer, message, true));
    }

    public synchronized void broadcastServerState(us.hebi.quickbuf.ProtoMessage<?> message) {
        connections.forEach(state -> sendState(state, message, true));
    }

    /** Installs delivery for relationships established before the first successful response. */
    public synchronized void initializeModelDelivery(ServerPlayer observer) {
        var state = connectionState(observer);
        if (state == null)
            return;
        requireModelDelivery(observer);
        tracking.forEachTracked(observer, subject -> {
            if (subject instanceof ServerPlayer player)
                startPlayerTracking(player, observer);
            else
                startEntityTracking(state, subject, observer, true);
        });
        flushModelDelivery(observer);
    }

    /** Registers this authority commit before another catalog, grant or content-policy commit can replace it. */
    public synchronized void requireModelDelivery(ServerPlayer observer) {
        var state = connectionState(observer);
        if (state == null || state.closed)
            return;
        try {
            state.delivery.authorityCommitted();
            updatePublicationPending(state);
        } catch (RuntimeException failure) {
            failModelDelivery(observer, failure);
        }
    }

    /** Forge StartTracking supplies the host relationship before any later state can be observed. */
    public synchronized void startPlayerTracking(ServerPlayer subject, ServerPlayer observer) {
        var state = connectionState(observer);
        if (state == null || !state.session.active())
            return;
        var capability = subject.getCapability(ModelInfoCapabilityProvider.MODEL_INFO_CAP).orElse(null);
        var existing = state.modelTracking.get(subject.getId());
        if ((existing == null || existing.subject() != subject) && capability != null
            && (capability.isMandatory() || NetworkHandler.isPlayerChannelPresent(subject)))
            beginTracking(state, new ModelTracking(subject, 0));
    }

    /** Called before the host submits the spawn for a new pairing. */
    public synchronized void startEntityTracking(Entity subject, ServerPlayer observer) {
        var state = connectionState(observer);
        if (state == null)
            return;
        try {
            startEntityTracking(state, subject, observer, false);
        } catch (RuntimeException failure) {
            failModelDelivery(observer, failure);
        }
    }

    private void startEntityTracking(ConnectionState state, Entity subject, ServerPlayer observer,
        boolean attachExisting) {
        if (!state.session.hasPublishedCatalog() || EntityModelInfoCapability.find(subject) == null)
            return;
        var existing = state.modelTracking.get(subject.getId());
        if (existing != null && existing.subject() == subject)
            return;
        var pairing = Math.incrementExact(state.lastPairing);
        MinecraftStateHandler.sendPairingMarker(subject, observer, pairing, attachExisting);
        state.lastPairing = pairing;
        beginTracking(state, new ModelTracking(subject, pairing));
    }

    private void beginTracking(ConnectionState state, ModelTracking next) {
        var previous = state.modelTracking.put(next.subject().getId(), next);
        state.pendingTracking.remove(previous);
        state.pendingTracking.put(next, false);
        updatePublicationPending(state);
    }

    public synchronized void stopModelTracking(Entity subject, ServerPlayer observer) {
        var state = connectionState(observer);
        if (state == null)
            return;
        var current = state.modelTracking.get(subject.getId());
        if (current != null && current.subject() == subject) {
            state.modelTracking.remove(subject.getId());
            state.pendingTracking.remove(current);
            updatePublicationPending(state);
        }
    }

    public synchronized void broadcastEntityModel(Entity subject) {
        for (var observer : tracking.observers(subject)) {
            var state = connectionState(observer);
            var current = state == null ? null : state.modelTracking.get(subject.getId());
            if (current != null && current.subject() == subject) {
                state.pendingTracking.put(current, true);
                updatePublicationPending(state);
            }
        }
    }

    private void flushModelDelivery(ServerPlayer observer) {
        var state = connectionState(observer);
        if (state == null)
            return;
        var failed = state.publicationFailure.get();
        if (failed != null) {
            failModelDelivery(observer, failed);
            return;
        }
        if (!state.session.hasPublishedCatalog())
            return;
        try {
            refreshSelectionBinding(observer, state);
            if (!deliveryPending(state))
                return;
            if (!state.delivery.publishAuthority(observer))
                return;
            var pending = state.pendingTracking.entrySet().iterator();
            var budget = ServerConfig.DISPATCH_HARD_LIMIT.get();
            while (budget-- > 0 && (pending.hasNext() || state.delivery.selectionPending())
                && state.delivery.hasSlot()) {
                if (state.delivery.selectionPending() && (state.preferOwnSelection || !pending.hasNext())) {
                    if (!state.delivery.publishSelection())
                        return;
                    state.preferOwnSelection = false;
                    continue;
                }
                var entry = pending.next();
                var pairing = entry.getKey();
                var subject = pairing.subject();
                if (subject.level() != observer.level() || !tracking.isTracking(observer, subject)) {
                    state.modelTracking.remove(subject.getId(), pairing);
                    pending.remove();
                    continue;
                }
                var snapshot = trackingSnapshot(pairing);
                if (snapshot != null) {
                    var broadcast = entry.getValue();
                    var accepted = state.delivery.sendTracking(snapshot, broadcast);
                    NetworkTrace.stateQueue(trace.context(), state.playerId, snapshot, broadcast, accepted);
                    if (!accepted)
                        return;
                    state.preferOwnSelection = true;
                }
                pending.remove();
            }
            updatePublicationPending(state);
        } catch (RuntimeException failure) {
            failModelDelivery(observer, failure);
        }
    }

    private static boolean deliveryPending(ConnectionState state) {
        return state.delivery.authorityPending() || state.delivery.selectionPending()
            || !state.pendingTracking.isEmpty();
    }

    private void updatePublicationPending(ConnectionState state) {
        dispatch.setPublicationPending(state.session, deliveryPending(state));
    }

    private static @Nullable ProtoMessage<?> trackingSnapshot(ModelTracking pairing) {
        if (pairing.subject() instanceof ServerPlayer player) {
            return player.getCapability(ModelInfoCapabilityProvider.MODEL_INFO_CAP).resolve()
                .flatMap(capability -> ModelInfoSyncAssembler.build(player, capability)).orElse(null);
        }
        var capability = EntityModelInfoCapability.find(pairing.subject());
        if (capability == null)
            throw new IllegalStateException("A tracked entity lost its model capability");
        return MinecraftStateHandler.entityModel(pairing.subject().getId(), pairing.id(), capability);
    }

    public synchronized void failModelDelivery(ServerPlayer observer, RuntimeException failure) {
        var state = connectionState(observer);
        if (state == null)
            return;
        if (!state.closed) {
            state.publicationFailure.compareAndSet(null, failure);
            YesSteveModel.LOGGER.warn("Retiring model publication for {}", state.playerId, failure);
            var closeFailure = closeOwner(null, state::close);
            if (closeFailure != null)
                YesSteveModel.LOGGER.warn("Model session for {} failed while closing", state.playerId, closeFailure);
        }
        if (state.transport.isOpen()) {
            try {
                NetworkHandler.sendToClientPlayer(ModelSessionClosedProto.newBuilder().build(), observer);
            } catch (RuntimeException unavailable) {
                // A tick will retry the small control message while the physical connection survives.
                YesSteveModel.LOGGER.debug("Model session close could not be submitted for {}", state.playerId,
                    unavailable);
                return;
            }
        }
        connections.remove(state.playerId, observer.connection.connection);
    }

    private @Nullable ConnectionState connectionState(ServerPlayer player) {
        var connection = player.connection;
        return connection == null ? null : connections.current(player.getUUID(), connection.connection).orElse(null);
    }

    private record ModelTracking(Entity subject, long id) {
    }

    private boolean sendState(ConnectionState state, us.hebi.quickbuf.ProtoMessage<?> message, boolean broadcast) {
        if (!state.session.active()) {
            NetworkTrace.stateQueue(trace.context(), state.playerId, message, broadcast, false);
            return false;
        }
        SessionPublicationPacket packet = null;
        final boolean accepted;
        try {
            packet = new SessionPublicationPacket(java.util.List.of(message));
            var packets = java.util.List.of(packet);
            accepted = broadcast ? dispatch.enqueueBroadcast(state.session, state.transport, packets)
                : dispatch.enqueue(state.session, state.transport, packets);
        } catch (RuntimeException failure) {
            if (packet != null)
                packet.close();
            YesSteveModel.LOGGER.warn("Failed to enqueue state for {}", state.playerId, failure);
            NetworkTrace.stateQueue(trace.context(), state.playerId, message, broadcast, false);
            return false;
        }
        if (!accepted)
            packet.close();
        NetworkTrace.stateQueue(trace.context(), state.playerId, message, broadcast, accepted);
        return accepted;
    }

    public ResourceDispatchWorker dispatch() {
        return dispatch;
    }

    public synchronized TransportPort transport(ServerPlayer player, ServerModelSession owner) {
        var state = connections.current(player.getUUID(), player.connection.connection).orElse(null);
        if (state == null || state.closed || state.session != owner) {
            throw new IllegalStateException("Model session is not current");
        }
        return state.transport;
    }

    public ModelScanReport lastReport() {
        return catalog.current().report();
    }

    public synchronized void acceptMetadataPrefixRequest(ServerPlayer player, Connection connection,
        ServerModelSession owner, MetadataPrefixRequestProto request) {
        acceptResourceRequest(player, connection, owner, request, transfers -> transfers.accept(request));
    }

    public synchronized void acceptModelChunkRequest(ServerPlayer player, Connection connection,
        ServerModelSession owner, ModelChunkRequestProto request) {
        acceptResourceRequest(player, connection, owner, request, transfers -> transfers.accept(request));
    }

    public synchronized void acceptPresentationPageRequest(ServerPlayer player, Connection connection,
        ServerModelSession owner, PresentationPageRequestProto request) {
        acceptResourceRequest(player, connection, owner, request, transfers -> transfers.accept(request));
    }

    public synchronized boolean startGenPreview(ServerPlayer player) {
        var state = connections.current(player.getUUID(), player.connection.connection).orElse(null);
        if (INSTANCE != this || !player.hasPermissions(2) || state == null || !state.session.active()
            || !state.session.hasPublishedCatalog())
            return false;
        NetworkHandler.sendToClientPlayer(GenPreviewStartProto.newBuilder().build(), player);
        return true;
    }

    public synchronized void acceptMissingPreviewQuery(ServerPlayer player, Connection connection,
        ServerModelSession owner, MissingPreviewQueryProto query) {
        acceptResourceRequest(player, connection, owner, query, transfers -> transfers.accept(query));
    }

    public synchronized void acceptPreviewUploadRequest(ServerPlayer player, Connection connection,
        ServerModelSession owner, PreviewUploadRequestProto request) {
        acceptResourceRequest(player, connection, owner, request, transfers -> transfers.accept(request));
    }

    public synchronized void acceptPreviewUploadFragment(ServerPlayer player, Connection connection,
        ServerModelSession owner, PreviewUploadFragmentProto fragment, UniBuffer bytes) {
        acceptResourceRequest(player, connection, owner, fragment, transfers -> transfers.accept(fragment, bytes));
    }

    private void publishCommittedPreview(ModelFileIdentity identity) {
        server.execute(() -> {
            synchronized (ServerModelService.this) {
                if (INSTANCE != this)
                    return;
                var notification = PreviewAvailableProto.newBuilder().setModelId(identity.modelId().toString())
                    .setContainerId(java.nio.ByteBuffer.wrap(identity.containerId().bytes())).build();
                for (var player : server.getPlayerList().getPlayers()) {
                    var state = connections.current(player.getUUID(), player.connection.connection).orElse(null);
                    if (state == null || !state.session.active())
                        continue;
                    try {
                        NetworkHandler.sendToClientPlayer(notification, player);
                    } catch (RuntimeException failure) {
                        YesSteveModel.LOGGER.warn("Failed to notify committed preview to {}", player.getUUID(),
                            failure);
                    }
                }
            }
        });
    }

    public synchronized void cancelResourceTransfer(ServerPlayer player, Connection connection,
        ServerModelSession owner, ResourceTransferCancelProto request) {
        acceptResourceRequest(player, connection, owner, request,
            transfers -> transfers.cancel(request.dataTransferId()));
    }

    public synchronized CompletableFuture<ReloadResult> reload() {
        if (INSTANCE != this) {
            return CompletableFuture
                .completedFuture(new ReloadResult(ReloadStatus.FAILED, 0, 0, "Server model service is closed"));
        }
        try (var ignored = StorageTrace.use(trace.context())) {
            return manualReload.start();
        }
    }

    ModelExportService.Environment exportEnvironment() {
        if (exports == null)
            throw new IllegalStateException("Export requires an integrated server");
        return exports;
    }

    @Override
    public void close() {
        synchronized (ServerModelService.class) {
            if (INSTANCE == this)
                closeCurrent();
        }
    }

    private void closeCurrent() {
        try {
            var failure = closeBusiness();
            if (failure != null)
                throw failure;
        } finally {
            RuntimeTrace.stopServer(trace);
        }
    }

    private synchronized RuntimeException closeBusiness() {
        INSTANCE = null;
        cacheCommands.close();
        var failure = closeOwner(null, manualReload::close);
        failure = closeOwner(failure, publicationSubscription::close);
        publicationPending.set(false);
        failure = closeOwner(failure, connections::close);
        if (exports != null)
            failure = closeOwner(failure, exports::close);
        failure = closeOwner(failure, previewWork::close);
        return closeOwner(failure, dispatch::close);
    }

    private static RuntimeException closeOwner(RuntimeException failure, Runnable close) {
        try {
            close.run();
        } catch (RuntimeException closeFailure) {
            if (failure == null) {
                return closeFailure;
            }
            failure.addSuppressed(closeFailure);
        }
        return failure;
    }

    private void acceptResourceRequest(ServerPlayer player, Connection connection, ServerModelSession owner,
        ProtoMessage<?> message, Predicate<ServerAssetTransfers> request) {
        var state = connections.current(player.getUUID(), connection).orElse(null);
        if (state == null || state.closed || state.session != owner) {
            NetworkTrace.dropped(trace.context(), MessageDirection.CLIENT_TO_SERVER, message, "retired-connection",
                player.getUUID());
            return;
        }
        if (!request.test(state.assetTransfers)) {
            NetworkTrace.dropped(trace.context(), MessageDirection.CLIENT_TO_SERVER, message, "invalid-asset-message",
                player.getUUID());
            connections.remove(player.getUUID(), connection);
        }
    }

    private static ResourceDispatchWorker.Settings dispatchSettings() {
        var megabits = ServerConfig.BANDWIDTH_LIMIT.get();
        var bytesPerSecond = megabits == 0 ? 0L : megabits * 1_000_000L / 8;
        return new ResourceDispatchWorker.Settings(ServerConfig.DISPATCH_SOFT_LIMIT.get(),
            ServerConfig.DISPATCH_HARD_LIMIT.get(), bytesPerSecond);
    }

    private final class ConnectionState implements AutoCloseable {
        private final ServerModelSession session;
        private final java.util.UUID playerId;
        private final TransportPort transport;
        private final ServerAssetTransfers assetTransfers;
        private final ModelSessionDelivery delivery;
        private final AtomicReference<RuntimeException> publicationFailure = new AtomicReference<>();
        private final HashMap<Integer, ModelTracking> modelTracking = new HashMap<>();
        private final LinkedHashMap<ModelTracking, Boolean> pendingTracking = new LinkedHashMap<>();
        private long lastPairing;
        private long playerInstanceId;
        private boolean preferOwnSelection = true;
        private boolean closed;

        private ConnectionState(ServerPlayer player, ServerModelSession session, ForgeTransportPort transport) {
            this.session = session;
            this.playerId = player.getUUID();
            this.transport = transport;
            delivery = new ModelSessionDelivery(session, dispatch, transport,
                failure -> publicationFailure.compareAndSet(null, failure));
            assetTransfers = new ServerAssetTransfers(session, dispatch, transport, ServerConfig.RESTRICTED_AUTH::get,
                failure -> ServerModelService.this
                    .runIfCurrent(player, session, () -> NetworkHandler.sendToClientPlayer(failure, player)),
                serverResources, previews,
                new ServerAssetTransfers.Management(previewWork, () -> player.hasPermissions(2),
                    message -> ServerModelService.this.runIfCurrent(player, session,
                        () -> NetworkHandler.sendToClientPlayer(message, player)),
                    ServerModelService.this::publishCommittedPreview),
                playerId);
            dispatch.register(session, transport, playerId);
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            modelTracking.clear();
            pendingTracking.clear();
            delivery.close();
            var player = server.getPlayerList().getPlayer(playerId);
            RuntimeException failure = null;
            if (player != null) {
                failure = closeOwner(null, () -> player.getCapability(ModelInfoCapabilityProvider.MODEL_INFO_CAP)
                    .ifPresent(capability -> capability.retireProducer(session)));
            }
            failure = closeOwner(failure, assetTransfers::close);
            failure = closeOwner(failure, () -> dispatch.disconnect(session));
            failure = closeOwner(failure, session::close);
            if (failure != null)
                throw failure;
        }
    }
}
