package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.proto.network.GenPreviewStartProto;
import com.elfmcys.ysm.proto.network.MissingPreviewQueryProto;
import com.elfmcys.ysm.proto.network.MissingPreviewFragmentProto;
import com.elfmcys.ysm.proto.network.PreviewUploadRequestProto;
import com.elfmcys.ysm.proto.network.PreviewUploadAdmissionProto;
import com.elfmcys.ysm.proto.network.PreviewUploadFragmentProto;
import com.elfmcys.ysm.proto.network.PreviewRepairResultProto;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.capability.AuthModelsCapabilityProvider;
import com.elfmcys.ysm.capability.ModelInfoCapability;
import com.elfmcys.ysm.capability.ModelInfoCapabilityProvider;
import com.elfmcys.ysm.capability.ModelSelectionService;
import com.elfmcys.ysm.config.ServerConfig;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.service.ServerModelService;
import com.elfmcys.ysm.model.service.ServerModelService.SelectionNotice;
import com.elfmcys.ysm.model.session.server.ServerModelSession;
import com.elfmcys.ysm.model.session.server.state.Selection;
import com.elfmcys.ysm.network.NetworkHandler;
import com.elfmcys.ysm.network.NetworkPayload;
import com.elfmcys.ysm.network.NetworkTrace;
import com.elfmcys.ysm.network.protocol.MessageDirection;
import com.elfmcys.ysm.network.protocol.PlayerStateValidator;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import com.elfmcys.ysm.proto.network.ChunkFragmentProto;
import com.elfmcys.ysm.proto.network.IconFragmentProto;
import com.elfmcys.ysm.proto.network.MetadataPrefixFragmentProto;
import com.elfmcys.ysm.proto.network.MetadataPrefixRequestProto;
import com.elfmcys.ysm.proto.network.ModelChunkRequestProto;
import com.elfmcys.ysm.proto.network.ModelSessionClosedProto;
import com.elfmcys.ysm.proto.network.PackCoverFragmentProto;
import com.elfmcys.ysm.proto.network.PresentationPageRequestProto;
import com.elfmcys.ysm.proto.network.PreviewFragmentProto;
import com.elfmcys.ysm.proto.network.PreviewAvailableProto;
import com.elfmcys.ysm.proto.network.ResourceTransferCancelProto;
import com.elfmcys.ysm.proto.network.ResourceTransferFailureProto;
import com.elfmcys.ysm.proto.network.RuntimePermissionFragmentProto;
import com.elfmcys.ysm.proto.network.ServerHelloProto;
import com.elfmcys.ysm.proto.network.SessionDecision;
import com.elfmcys.ysm.proto.network.SessionDeltaFragmentProto;
import com.elfmcys.ysm.proto.network.SessionFullFragmentProto;
import com.elfmcys.ysm.proto.network.SessionResponseProto;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import net.minecraft.network.Connection;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;
import us.hebi.quickbuf.ProtoMessage;

/** Typed model-session handlers; game-state publication is gated onto the owner thread. */
public final class SessionProtocolHandler {
    private SessionProtocolHandler() {}

    public static void sendServerHello(ServerPlayer player) {
        if (!NetworkHandler.isPlayerChannelPresent(player)) {
            return;
        }
        var requestedSyncRoaming = !ServerConfig.LOW_BANDWIDTH_USAGE.get();
        var session = ServerModelService.instance().offerSession(player, requestedSyncRoaming);
        if (!session.pending()) {
            return;
        }
        NetworkHandler.sendToClientPlayer(ServerHelloProto.newBuilder()
            .setProtocolVersion(ProtocolVersion.TRANSPORT_VERSION).setSyncRoaming(session.syncRoaming()).build(),
            player);
    }

    public static void handleServerHello(NetworkPayload<ServerHelloProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "ServerHello");
            var message = payload.protobuf();
            var context = contextSupplier.get();
            var connection = context.getNetworkManager();
            ClientNetworkIngress.submit(connection,
                protocol -> protocol.onServerHello(message.protocolVersion(), message.syncRoaming()));
        }
    }

    public static void handleSessionResponse(NetworkPayload<SessionResponseProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "SessionResponse");
            var context = contextSupplier.get();
            var sender = context.getSender();
            if (sender == null) {
                return;
            }
            var connection = context.getNetworkManager();
            var service = ServerModelService.current().orElse(null);
            var owner = service == null ? null : service.session(sender, connection).orElse(null);
            if (owner != null) {
                var message = payload.protobuf();
                context.enqueueWork(() -> service.runIfCurrent(sender, connection, owner,
                    () -> acceptSession(sender.connection.player, service, owner, message)));
            }
        }
    }

    public static void handleSessionFullFragment(NetworkPayload<SessionFullFragmentProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "SessionFullFragment");
            var message = payload.protobuf();
            var context = contextSupplier.get();
            var connection = context.getNetworkManager();
            var trace = RuntimeTrace.client().context();
            ClientNetworkIngress.submit(connection, protocol -> protocol.acceptSessionFullFragment(message, trace));
        }
    }

    public static void handleSessionDeltaFragment(NetworkPayload<SessionDeltaFragmentProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "SessionDeltaFragment");
            var message = payload.protobuf();
            var context = contextSupplier.get();
            var connection = context.getNetworkManager();
            var trace = RuntimeTrace.client().context();
            ClientNetworkIngress.submit(connection, protocol -> protocol.acceptSessionDeltaFragment(message, trace));
        }
    }

    public static void handleRuntimePermissionFragment(NetworkPayload<RuntimePermissionFragmentProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "RuntimePermissionFragment");
            var connection = contextSupplier.get().getNetworkManager();
            var message = payload.protobuf();
            var trace = RuntimeTrace.client().context();
            ClientNetworkIngress.submit(connection,
                protocol -> protocol.acceptRuntimePermissionFragment(message, trace));
        }
    }

    public static void handleModelSessionClosed(NetworkPayload<ModelSessionClosedProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "ModelSessionClosed");
            ClientNetworkIngress.submit(contextSupplier.get().getNetworkManager(),
                ClientConnectionProtocol::failProtocolSession);
        }
    }

    public static void handlePreviewAvailable(NetworkPayload<PreviewAvailableProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "PreviewAvailable");
            var message = payload.protobuf();
            var context = contextSupplier.get();
            var connection = context.getNetworkManager();
            var trace = RuntimeTrace.client().context();
            ClientNetworkIngress.submit(connection, protocol -> protocol.acceptPreviewAvailable(message, trace));
        }
    }

    public static void handleMetadataPrefixRequest(NetworkPayload<MetadataPrefixRequestProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "MetadataPrefixRequest");
            submitAssetRequest(payload.protobuf(), contextSupplier.get(),
                ServerModelService::acceptMetadataPrefixRequest);
        }
    }

    public static void handleMissingPreviewQuery(NetworkPayload<MissingPreviewQueryProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "MissingPreviewQuery");
            submitAssetRequest(payload.protobuf(), contextSupplier.get(),
                ServerModelService::acceptMissingPreviewQuery);
        }
    }

    public static void handlePreviewUploadRequest(NetworkPayload<PreviewUploadRequestProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "PreviewUploadRequest");
            submitAssetRequest(payload.protobuf(), contextSupplier.get(),
                ServerModelService::acceptPreviewUploadRequest);
        }
    }

    public static void handlePreviewUploadFragment(NetworkPayload<PreviewUploadFragmentProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        var message = payload.protobuf();
        var context = contextSupplier.get();
        var sender = context.getSender();
        var connection = context.getNetworkManager();
        var service = ServerModelService.current().orElse(null);
        var owner = sender == null || service == null ? null : service.session(sender, connection).orElse(null);
        if (owner == null) {
            payload.close();
            missingAssetOwner(context, message);
            return;
        }
        var bytes = payload.raw().orElseThrow().share();
        payload.close();
        context.enqueueWork(() -> {
            service.acceptPreviewUploadFragment(sender, connection, owner, message, bytes);
        });
    }

    public static void handleGenPreviewStart(NetworkPayload<GenPreviewStartProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "GenPreviewStart");
            var context = contextSupplier.get();
            var connection = context.getNetworkManager();
            ClientNetworkIngress.submit(connection, ClientConnectionProtocol::acceptGenPreviewStart);
        }
    }

    public static void handleMissingPreviewFragment(NetworkPayload<MissingPreviewFragmentProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "MissingPreviewFragment");
            var message = payload.protobuf();
            var context = contextSupplier.get();
            var connection = context.getNetworkManager();
            ClientNetworkIngress.receive(connection, message, transfer -> transfer.acceptMissingPreviews(message));
        }
    }

    public static void handlePreviewUploadAdmission(NetworkPayload<PreviewUploadAdmissionProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "PreviewUploadAdmission");
            var message = payload.protobuf();
            var context = contextSupplier.get();
            var connection = context.getNetworkManager();
            ClientNetworkIngress.receive(connection, message, transfer -> transfer.acceptUploadAdmission(message));
        }
    }

    public static void handlePreviewRepairResult(NetworkPayload<PreviewRepairResultProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "PreviewRepairResult");
            var message = payload.protobuf();
            var context = contextSupplier.get();
            var connection = context.getNetworkManager();
            ClientNetworkIngress.receive(connection, message, transfer -> transfer.acceptRepairResult(message));
        }
    }

    public static void handleModelChunkRequest(NetworkPayload<ModelChunkRequestProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "ModelChunkRequest");
            submitAssetRequest(payload.protobuf(), contextSupplier.get(), ServerModelService::acceptModelChunkRequest);
        }
    }

    public static void handlePresentationPageRequest(NetworkPayload<PresentationPageRequestProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "PresentationPageRequest");
            submitAssetRequest(payload.protobuf(), contextSupplier.get(),
                ServerModelService::acceptPresentationPageRequest);
        }
    }

    public static void handleResourceTransferCancel(NetworkPayload<ResourceTransferCancelProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "ResourceTransferCancel");
            submitAssetRequest(payload.protobuf(), contextSupplier.get(), ServerModelService::cancelResourceTransfer);
        }
    }

    private static <T extends ProtoMessage<T>> void submitAssetRequest(T message, NetworkEvent.Context context,
        AssetRequest<T> handler) {
        var sender = context.getSender();
        var connection = context.getNetworkManager();
        var service = ServerModelService.current().orElse(null);
        var owner = sender == null || service == null ? null : service.session(sender, connection).orElse(null);
        if (owner == null)
            missingAssetOwner(context, message);
        else
            context.enqueueWork(() -> handler.handle(service, sender, connection, owner, message));
    }

    private static void missingAssetOwner(NetworkEvent.Context context, ProtoMessage<?> message) {
        NetworkTrace.dropped(NetworkHandler.receiveTrace(context), MessageDirection.CLIENT_TO_SERVER, message,
            "missing-asset-owner", NetworkHandler.serverPeer(context));
    }

    public static void handleResourceTransferFailure(NetworkPayload<ResourceTransferFailureProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "ResourceTransferFailure");
            var message = payload.protobuf();
            var context = contextSupplier.get();
            var connection = context.getNetworkManager();
            ClientNetworkIngress.receive(connection, message, transfer -> transfer.fail(message));
        }
    }

    public static void handleMetadataPrefixFragment(NetworkPayload<MetadataPrefixFragmentProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            requireNoAttachment(payload, "MetadataPrefixFragment");
            var message = payload.protobuf();
            var context = contextSupplier.get();
            var connection = context.getNetworkManager();
            ClientNetworkIngress.receive(connection, message, transfer -> transfer.acceptMetadata(message));
        }
    }

    public static void handleChunkFragment(NetworkPayload<ChunkFragmentProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        try (payload) {
            var data =
                payload.raw().orElseThrow(() -> new IllegalArgumentException("ChunkFragment requires an attachment"));
            ClientNetworkIngress.receive(contextSupplier.get().getNetworkManager(), payload.protobuf(),
                transfer -> transfer.acceptChunk(payload.protobuf(), data));
        }
    }

    public static void handlePreviewFragment(NetworkPayload<PreviewFragmentProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        handlePresentationFragment(payload, contextSupplier, ClientAssetTransfer::acceptPreview);
    }

    public static void handleIconFragment(NetworkPayload<IconFragmentProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        handlePresentationFragment(payload, contextSupplier, ClientAssetTransfer::acceptIcon);
    }

    public static void handlePackCoverFragment(NetworkPayload<PackCoverFragmentProto> payload,
        Supplier<NetworkEvent.Context> contextSupplier) {
        handlePresentationFragment(payload, contextSupplier, ClientAssetTransfer::acceptPackCover);
    }

    public static void refreshGrants(ServerPlayer player) {
        var service = ServerModelService.current().orElse(null);
        var session = service == null ? null : service.session(player).orElse(null);
        var previous = session == null ? null : session.committedPublication();
        if (previous == null)
            return;
        var members = previous.catalog().byModelId();
        var next = playerGrants(player).stream().filter(members::containsKey).collect(Collectors.toSet());
        if (!previous.grants().equals(next)) {
            session.setGrants(next);
            service.requireModelDelivery(player);
        }
    }

    private static Set<ModelId> playerGrants(ServerPlayer player) {
        var grants = player.getCapability(AuthModelsCapabilityProvider.AUTH_MODELS_CAP).orElse(null);
        return grants == null ? Set.of() : grants.getAuthModels();
    }

    public static void onPlayerEntityTick(ServerPlayer player) {
        var capability = player.getCapability(ModelInfoCapabilityProvider.MODEL_INFO_CAP).orElse(null);
        if (capability == null || capability.getModelId() == PublishedModelId.INTRINSIC_DEFAULT)
            return;
        var service = ServerModelService.current().orElse(null);
        if (service == null)
            return;
        var session = service.session(player).orElse(null);
        CatalogSnapshot catalog;
        Set<ModelId> grants;
        if (session != null && session.active() && session.hasPublishedCatalog()) {
            catalog = session.selectionCatalog();
            grants = session.grants();
        } else if (session == null && capability.isMandatory() && !NetworkHandler.isPlayerChannelPresent(player)) {
            catalog = service.catalog().orElseThrow().catalog();
            grants = playerGrants(player);
        } else {
            return;
        }
        if (ModelSelectionService.initialize(capability, catalog, grants)
            || ModelSelectionService.recover(capability, catalog, grants))
            service.publishPlayerSelection(player, capability, SelectionNotice.ASSIGNMENT);
    }

    public static boolean applyCommandSelection(ServerPlayer player, ModelInfoCapability persistence,
        Selection selection) {
        var service = ServerModelService.current().orElse(null);
        if (service == null)
            return false;
        var session = service.session(player).orElse(null);
        var active = session != null && session.active() && session.hasPublishedCatalog();
        var catalog = active ? session.selectionCatalog() : service.catalog().orElseThrow().catalog();
        var grants = active ? session.grants() : playerGrants(player);
        var identity = selection instanceof Selection.Model model ? PublishedModelId.model(model.modelId())
            : PublishedModelId.INTRINSIC_DEFAULT;
        var texture = selection instanceof Selection.Model model ? model.textureId() : "";
        var record = identity instanceof PublishedModelId.Model model ? catalog.byModelId().get(model.hash())
            : catalog.intrinsicDefault();
        if (record == null || !record.selectableWith(grants) || !PlayerStateValidator.validTextureId(texture))
            return false;
        persistence.setCommandSelection(identity, texture, record.location());
        service.publishPlayerSelection(player, persistence, SelectionNotice.ASSIGNMENT);
        var trace = service.trace().context();
        if (trace.enabled(TraceCategory.ENTITY))
            trace.info(TraceCategory.ENTITY,
                "server-assignment subject=" + player.getId() + " model=" + identity + " result=committed");
        return true;
    }

    private static void acceptSession(ServerPlayer player, ServerModelService service, ServerModelSession session,
        SessionResponseProto response) {
        try {
            var negotiated = switch (response.decision()) {
                case DECLINE -> session.decline();
                case ACCEPT -> session.activate();
                default -> false;
            };
            if (!negotiated)
                return;
            session.updateContentPolicy(ServerConfig.RESTRICTED_AUTH.get());
            var catalog = service.catalog().orElseThrow().catalog();
            var committed = session.commitCatalog(catalog, playerGrants(player)).current();
            if (session.active()) {
                var capability = player.getCapability(ModelInfoCapabilityProvider.MODEL_INFO_CAP).orElseThrow(
                    () -> new IllegalStateException("Active player is missing model selection capability"));
                if (ModelSelectionService.initialize(capability, catalog, committed.grants()))
                    service.publishPlayerSelection(player, capability, SelectionNotice.OBSERVERS);
            }
            service.initializeModelDelivery(player);
        } catch (RuntimeException invalidPublication) {
            service.failModelDelivery(player, invalidPublication);
        }
    }

    public static void publishCatalog(ServerPlayer player, CatalogSnapshot globalCatalog) {
        var service = ServerModelService.current().orElse(null);
        var session = service == null ? null : service.session(player).orElse(null);
        if (session == null || !session.hasPublishedCatalog())
            return;
        try {
            session.commitCatalog(globalCatalog, playerGrants(player));
            service.requireModelDelivery(player);
        } catch (RuntimeException invalidPublication) {
            service.failModelDelivery(player, invalidPublication);
        }
    }

    public static void refreshContentPolicy(ServerPlayer player) {
        var service = ServerModelService.current().orElse(null);
        var session = service == null ? null : service.session(player).orElse(null);
        if (session == null || !session.hasPublishedCatalog())
            return;
        if (session.updateContentPolicy(ServerConfig.RESTRICTED_AUTH.get()))
            service.requireModelDelivery(player);
    }

    private static <T extends ProtoMessage<T>> void requireNoAttachment(NetworkPayload<T> payload, String messageName) {
        if (payload.raw().isPresent()) {
            throw new IllegalArgumentException(messageName + " cannot have an attachment");
        }
    }

    private static <T extends ProtoMessage<T>> void handlePresentationFragment(NetworkPayload<T> payload,
        Supplier<NetworkEvent.Context> contextSupplier, PresentationFragmentConsumer<T> consumer) {
        try (payload) {
            var data = payload.raw().orElseGet(() -> com.elfmcys.ysm.buffer.SharedArrayBuffer.allocate(0));
            ClientNetworkIngress.receive(contextSupplier.get().getNetworkManager(), payload.protobuf(),
                transfer -> consumer.accept(transfer, payload.protobuf(), data));
        }
    }

    @FunctionalInterface
    private interface PresentationFragmentConsumer<T extends ProtoMessage<T>> {
        void accept(ClientAssetTransfer transfer, T message, UniBuffer data);
    }

    @FunctionalInterface
    private interface AssetRequest<T extends ProtoMessage<T>> {
        void handle(ServerModelService service, ServerPlayer player, Connection connection, ServerModelSession owner,
            T message);
    }
}
