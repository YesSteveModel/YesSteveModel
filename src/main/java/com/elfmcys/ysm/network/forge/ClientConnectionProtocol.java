package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.capability.ClientPlayerStateOwner;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.resource.client.preview.PreviewRepairTransport;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkFetcher;
import com.elfmcys.ysm.model.resource.client.remote.RemotePresentationFetcher;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.session.client.RemoteCatalogPublication;
import com.elfmcys.ysm.model.session.client.RemoteMetadataFetcher;
import com.elfmcys.ysm.model.session.client.RemoteRuntimePermissions;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.network.NetworkTrace;
import com.elfmcys.ysm.network.NetworkHandler;
import com.elfmcys.ysm.network.protocol.MessageDirection;
import com.elfmcys.ysm.proto.network.PreviewAvailableProto;
import com.elfmcys.ysm.proto.network.RuntimePermissionFragmentProto;
import com.elfmcys.ysm.proto.network.SessionDecision;
import com.elfmcys.ysm.proto.network.SessionDeltaFragmentProto;
import com.elfmcys.ysm.proto.network.SessionFullFragmentProto;
import com.elfmcys.ysm.proto.network.SessionResponseProto;
import com.elfmcys.ysm.util.ProtoBytes;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import net.minecraft.network.Connection;
import org.jetbrains.annotations.Nullable;
import us.hebi.quickbuf.ProtoMessage;

/** Adapts the exact Forge connection to the client tick owner. */
public final class ClientConnectionProtocol implements AutoCloseable {
    public interface Events {
        Optional<ClientModelSession.Response> hello(String version, boolean syncRoaming);

        void acceptSent();

        void catalogPublication(long transferId, RemoteCatalogPublication publication);

        void invalidCatalogWire();

        void runtimePermissions(RemoteRuntimePermissions publication);

        void startPreviewRepair();

        void previewAvailable(ModelFileIdentity identity);

        @Nullable
        ClientPlayerStateOwner playerState();

        @Nullable
        ClientPlayerStateOwner entityModels();

        void serverFlags(boolean allowed);

        void protocolFailed();
    }

    private @Nullable Connection connection;
    private final ClientNetworkIngress inbox;
    private final ClientProtocolGateway gateway;
    private final Events events;
    private SessionCollectionPublication.Receiver collection;
    private RuntimePermissionPublication.Receiver runtimePermissions;
    private ClientAssetTransfer assets;

    public ClientConnectionProtocol(Connection connection, Events events) {
        this.connection = connection;
        this.events = events;
        this.inbox = ClientNetworkIngress.open(connection);
        this.gateway = new ClientProtocolGateway(this::send);
    }

    public void openCatalog() {
        collection = new SessionCollectionPublication.Receiver();
        assets = new ClientAssetTransfer(Objects.requireNonNull(connection));
        inbox.bind(assets);
    }

    public ClientProtocolGateway gateway() {
        return gateway;
    }

    public @Nullable RemoteMetadataFetcher metadata() {
        return assets;
    }

    public @Nullable RemoteChunkFetcher chunks() {
        return assets;
    }

    public @Nullable RemotePresentationFetcher presentations() {
        return assets;
    }

    public @Nullable PreviewRepairTransport previewRepairs() {
        return assets;
    }

    public boolean matches(Connection candidate) {
        return connection != null && connection == candidate;
    }

    public boolean channelPresent() {
        return NetworkHandler.isChannelPresent(connection);
    }

    void playerState(ProtoMessage<?> message, TraceContext trace, Consumer<ClientPlayerStateOwner> action) {
        var playerState = events.playerState();
        if (playerState != null)
            action.accept(playerState);
        else
            NetworkTrace.dropped(trace, MessageDirection.SERVER_TO_CLIENT, message, "missing-session");
    }

    void entityModels(ProtoMessage<?> message, @Nullable TraceContext trace, Consumer<ClientPlayerStateOwner> action) {
        var entityModels = events.entityModels();
        if (entityModels != null)
            action.accept(entityModels);
        else
            NetworkTrace.dropped(trace, MessageDirection.SERVER_TO_CLIENT, message, "missing-entity-model-owner");
    }

    void serverFlags(boolean allowed) {
        events.serverFlags(allowed);
    }

    void onServerHello(String version, boolean syncRoaming) {
        var response = events.hello(version, syncRoaming).orElse(null);
        if (response == null)
            return;
        var decision = response.accepted() ? SessionDecision.ACCEPT : SessionDecision.DECLINE;
        if (send(SessionResponseProto.newBuilder().setDecision(decision).build())) {
            if (response.accepted()) {
                events.acceptSent();
            } else {
                runtimePermissions = new RuntimePermissionPublication.Receiver();
            }
        } else {
            failProtocolSession();
        }
    }

    void acceptRuntimePermissionFragment(RuntimePermissionFragmentProto message, TraceContext trace) {
        if (runtimePermissions == null) {
            NetworkTrace.dropped(trace, MessageDirection.SERVER_TO_CLIENT, message, "missing-runtime-permission-owner");
            return;
        }
        var result = runtimePermissions.accept(message);
        switch (result.status()) {
            case PENDING -> {
            }
            case INVALID_WIRE -> {
                NetworkTrace.dropped(trace, MessageDirection.SERVER_TO_CLIENT, message,
                    "invalid-runtime-permission-wire");
                YesSteveModel.LOGGER.warn("Rejecting invalid runtime permission transfer={}", message.transferId(),
                    result.cause());
                failProtocolSession();
            }
            case COMPLETE -> events.runtimePermissions(result.publication());
        }
    }

    void acceptSessionFullFragment(SessionFullFragmentProto message, TraceContext trace) {
        if (collection == null) {
            NetworkTrace.dropped(trace, MessageDirection.SERVER_TO_CLIENT, message, "missing-collection");
            return;
        }
        deliverCollection(message, trace, message.transferId(), collection.acceptFull(message));
    }

    void acceptSessionDeltaFragment(SessionDeltaFragmentProto message, TraceContext trace) {
        if (collection == null) {
            NetworkTrace.dropped(trace, MessageDirection.SERVER_TO_CLIENT, message, "missing-collection");
            return;
        }
        deliverCollection(message, trace, message.transferId(), collection.acceptDelta(message));
    }

    private void deliverCollection(ProtoMessage<?> fragment, TraceContext trace, long transferId,
        SessionCollectionPublication.Result result) {
        switch (result.status()) {
            case PENDING -> {
            }
            case INVALID_WIRE -> {
                NetworkTrace.dropped(trace, MessageDirection.SERVER_TO_CLIENT, fragment, "invalid-catalog-wire");
                YesSteveModel.LOGGER.warn("Rejecting invalid model-session publication wire transfer={}", transferId,
                    result.cause());
                events.invalidCatalogWire();
            }
            case COMPLETE -> events.catalogPublication(transferId, result.publication());
        }
    }

    void acceptGenPreviewStart() {
        events.startPreviewRepair();
    }

    void acceptPreviewAvailable(PreviewAvailableProto message, TraceContext trace) {
        if (!ModelId.isValid(message.modelId()) || message.containerId().remaining() != Hash256.SIZE) {
            NetworkTrace.dropped(trace, MessageDirection.SERVER_TO_CLIENT, message, "invalid-preview-notice");
            failProtocolSession();
            return;
        }
        events.previewAvailable(new ModelFileIdentity(ModelId.parse(message.modelId()),
            new Hash256(ProtoBytes.copy(message.containerId()))));
    }

    public void tick() {
        if (connection == null)
            return;
        inbox.drain(this);
        if (assets != null) {
            assets.drainCompletions();
            assets.tickUpload();
        }
    }

    public void failProtocolSession() {
        if (connection != null)
            events.protocolFailed();
    }

    private boolean send(ProtoMessage<?> message) {
        var source = connection;
        if (source == null || !source.isConnected())
            return false;
        try {
            NetworkHandler.sendToServer(source, message);
            return true;
        } catch (RuntimeException failure) {
            YesSteveModel.LOGGER.debug("Client message could not be submitted to its connection", failure);
            return false;
        }
    }

    public void closeCatalog() {
        inbox.bind(null);
        var transfer = assets;
        assets = null;
        collection = null;
        runtimePermissions = null;
        if (transfer != null)
            transfer.close();
    }

    @Override
    public void close() {
        if (connection == null)
            return;
        connection = null;
        inbox.close();
        closeCatalog();
    }
}
