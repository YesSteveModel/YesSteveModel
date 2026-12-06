package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.format.container.AssetContainerView.ChunkInfo;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.resource.client.preview.PreviewRepairTransport;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkFetcher;
import com.elfmcys.ysm.model.storage.PreviewStore;
import com.elfmcys.ysm.model.session.server.ServerModelSession;
import com.elfmcys.ysm.model.session.server.state.Selection;
import com.elfmcys.ysm.network.NetworkHandler;
import com.elfmcys.ysm.network.ProtocolBuffer;
import com.elfmcys.ysm.network.frame.FrameCodec;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import com.elfmcys.ysm.network.protocol.ProtocolMessages;
import com.elfmcys.ysm.proto.network.ChunkFragmentProto;
import com.elfmcys.ysm.proto.network.ModelChunkPurpose;
import com.elfmcys.ysm.proto.network.ModelChunkRequestProto;
import com.elfmcys.ysm.proto.network.PreviewRepairResultProto;
import com.elfmcys.ysm.proto.network.PreviewRepairStatus;
import com.elfmcys.ysm.proto.network.PreviewUploadAdmissionProto;
import com.elfmcys.ysm.proto.network.PreviewUploadFragmentProto;
import com.elfmcys.ysm.proto.network.PreviewUploadRequestProto;
import com.elfmcys.ysm.proto.network.ResourceTransferCancelProto;
import com.elfmcys.ysm.proto.network.ServerFlagsProto;
import com.elfmcys.ysm.proto.network.SessionDeltaFragmentProto;
import com.elfmcys.ysm.proto.network.SessionFullFragmentProto;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.buffer.ByteBuf;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraftforge.network.ICustomPacket;
import us.hebi.quickbuf.ProtoMessage;
import com.elfmcys.ysm.network.protocol.ProtocolMessageSpec;
import static org.junit.jupiter.api.Assertions.*;

/** Uses the real Minecraft connection, Forge packet, frame codec and exact client ingress without a live level. */
public final class ClientSessionWireProbe implements AutoCloseable {
    public final Connection connection = new Connection(PacketFlow.CLIENTBOUND);
    private final EmbeddedChannel channel = new EmbeddedChannel(connection);

    public ClientSessionWireProbe() {
        connection.setProtocol(net.minecraft.network.ConnectionProtocol.PLAY);
    }

    public void hello() {
        ClientNetworkIngress.submit(connection,
            protocol -> protocol.onServerHello(ProtocolVersion.TRANSPORT_VERSION, true));
    }

    public void startPreview() {
        ClientNetworkIngress.submit(connection, ClientConnectionProtocol::acceptGenPreviewStart);
    }

    public void invalidFull() {
        var message = SessionFullFragmentProto.newBuilder().setTransferId(1).setFinalFragment(true).build();
        catalogFull(message);
    }

    public void queueEmptyFullEnding(Map<String, Hash256> animations, Runnable tick) {
        var authority = new ServerModelSession.AuthoritySnapshot(CatalogSnapshot.empty(), Map.of(), Set.of(),
            new Selection.IntrinsicDefault(), true);
        int pending = 0;
        for (var fragment : SessionCollectionPublication.fullFragments(authority, 1, animations)) {
            if (fragment.finalFragment() || pending == ClientNetworkIngress.TICK_BUDGET) {
                tick.run();
                pending = 0;
            }
            catalogFull(fragment);
            pending++;
        }
    }

    private void catalogFull(SessionFullFragmentProto fragment) {
        var trace = RuntimeTrace.client().context();
        ClientNetworkIngress.submit(connection, protocol -> protocol.acceptSessionFullFragment(fragment, trace));
    }

    public void catalogDelta(SessionDeltaFragmentProto fragment) {
        var trace = RuntimeTrace.client().context();
        ClientNetworkIngress.submit(connection, protocol -> protocol.acceptSessionDeltaFragment(fragment, trace));
    }

    public void playerFlags(boolean allowed) {
        var message = ServerFlagsProto.newBuilder().setCanSwitchModel(allowed).build();
        ClientNetworkIngress.submit(connection, protocol -> protocol.playerState(message,
            RuntimeTrace.client().context(), owner -> protocol.serverFlags(message.canSwitchModel())));
    }

    public void lateCommit(long transferId) {
        var message = PreviewRepairResultProto.newBuilder().setDataTransferId(transferId)
            .setStatus(PreviewRepairStatus.COMMITTED).build();
        ClientNetworkIngress.receive(connection, message, transport -> transport.acceptRepairResult(message));
    }

    public PendingUpload startUpload(PreviewRepairTransport transport, ModelFileIdentity identity,
        PreviewStore.EncodedPreview preview) throws ReflectiveOperationException {
        var completion = transport.uploadPreview(identity, preview);
        var request = received(ProtocolMessages.PREVIEW_UPLOAD_REQUEST_ID, PreviewUploadRequestProto::parseFrom);
        var id = request.dataTransferId();
        var active = (Map<?, ?>)field(transport, "active");
        var storage = field(active.get(id), "bytes");
        var pooled = assertInstanceOf(ByteBuf.class, field(storage, "pooled"));
        assertEquals(1, pooled.refCnt());
        var admission = PreviewUploadAdmissionProto.newBuilder().setDataTransferId(id).build();
        ClientNetworkIngress.receive(connection, admission, assets -> assets.acceptUploadAdmission(admission));
        return new PendingUpload(id, completion, pooled);
    }

    public void verifyUploadFragment(long transferId) {
        var fragment =
            received(ProtocolMessages.PREVIEW_UPLOAD_FRAGMENT_ID, PreviewUploadFragmentProto::parseFrom, true);
        assertEquals(transferId, fragment.dataTransferId());
        assertTrue(fragment.finalFragment());
    }

    public record PendingUpload(long transferId, CompletableFuture<PreviewRepairStatus> completion, ByteBuf bytes) {
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    public void failProtocol() {
        ClientNetworkIngress.submit(connection, ClientConnectionProtocol::failProtocolSession);
    }

    public ChunkLink openChunkLink() {
        return new ChunkLink(new ClientAssetTransfer(connection));
    }

    public long expectOrdinaryChunkRequest(ModelFileIdentity identity, ChunkInfo chunk) {
        var request = received(ProtocolMessages.MODEL_CHUNK_REQUEST_ID, ModelChunkRequestProto::parseFrom);
        assertEquals(ModelChunkPurpose.ORDINARY, request.purpose());
        assertEquals(identity.modelId().toString(), request.modelId());
        assertEquals(ByteBuffer.wrap(identity.containerId().bytes()), request.containerId());
        assertEquals(1, request.chunks().size());
        var member = request.chunks().get(0);
        assertEquals(chunk.type(), member.name());
        assertEquals(ByteBuffer.wrap(chunk.hash()), member.expectedHash());
        assertEquals(chunk.encoding(), member.encoding());
        assertEquals(chunk.size(), member.storedSize());
        assertEquals(chunk.decodeSize(), member.decodedSize());
        return request.dataTransferId();
    }

    public void expectTransferCancel(long transferId) {
        var packet = received(ProtocolMessages.RESOURCE_TRANSFER_CANCEL_ID, ResourceTransferCancelProto::parseFrom);
        assertEquals(transferId, packet.dataTransferId());
    }

    public static final class ChunkLink implements RemoteChunkFetcher, AutoCloseable {
        private final ClientAssetTransfer transfer;

        private ChunkLink(ClientAssetTransfer transfer) {
            this.transfer = transfer;
        }

        @Override
        public CompletableFuture<Void> fetch(ModelFileIdentity identity, List<ChunkInfo> chunks,
            ChunkReceiver receiver) {
            return transfer.fetch(identity, chunks, receiver);
        }

        public void reply(long id, String name, byte[] bytes) {
            transfer.acceptChunk(
                ChunkFragmentProto.newBuilder().setDataTransferId(id).setName(name).setFinalFragment(true).build(),
                ArrayBuffer.borrow(bytes));
            tick();
        }

        public void tick() {
            transfer.drainCompletions();
        }

        @Override
        public void close() {
            transfer.close();
        }
    }

    public <T extends ProtoMessage<T>> T received(int messageId, ProtocolMessageSpec.Parser<T> parser) {
        return received(messageId, parser, false);
    }

    private <T extends ProtoMessage<T>> T received(int messageId, ProtocolMessageSpec.Parser<T> parser,
        boolean hasAttachment) {
        channel.runPendingTasks();
        var custom = assertInstanceOf(ICustomPacket.class, channel.readOutbound());
        assertEquals(NetworkHandler.CHANNEL_NAME, custom.getName());
        var data = custom.getInternalData();
        try {
            var wire = new byte[data.readableBytes()];
            data.getBytes(data.readerIndex(), wire);
            try (var frame = FrameCodec.decode(wire, id -> id == messageId)) {
                assertEquals(hasAttachment, frame.attachment().size() > 0);
                return ProtocolBuffer.parse(frame.protobuf(), parser);
            }
        } finally {
            data.release();
        }
    }

    public void noOutbound() {
        channel.runPendingTasks();
        assertNull(channel.readOutbound());
    }

    public void closeLink() {
        channel.close();
    }

    @Override
    public void close() {
        channel.finishAndReleaseAll();
    }
}
