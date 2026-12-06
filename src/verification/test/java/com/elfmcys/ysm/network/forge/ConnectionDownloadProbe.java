package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.diagnostics.TraceContext;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.resource.client.remote.RemotePresentationFetcher;
import com.elfmcys.ysm.proto.network.PresentationDelivery;
import com.elfmcys.ysm.proto.network.PresentationPageRequestProto;
import com.elfmcys.ysm.proto.network.PreviewFragmentProto;
import com.elfmcys.ysm.proto.network.ResourceTransferCancelProto;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.network.Connection;
import us.hebi.quickbuf.ProtoMessage;

import static org.junit.jupiter.api.Assertions.*;

/** Keeps a partially received presentation attached to the actual connection's ingress. */
public final class ConnectionDownloadProbe {
    private final Connection connection;
    private final CompletableFuture<Void> completion;
    private long requestId;

    public ConnectionDownloadProbe(Connection connection, ClientConnectionProtocol protocol, ModelFileIdentity identity)
        throws ReflectiveOperationException {
        this.connection = connection;
        var transfer = (ClientAssetTransfer)protocol.presentations();
        var field = ClientAssetTransfer.class.getDeclaredField("sender");
        field.setAccessible(true);
        field.set(transfer, new ClientAssetTransfer.Sender() {
            public void request(ProtoMessage<?> message, TraceContext trace) {
                requestId = assertInstanceOf(PresentationPageRequestProto.class, message).dataTransferId();
            }

            public void cancel(ResourceTransferCancelProto ignored, TraceContext trace) {}
        });
        completion = transfer.fetch(List.of(new RemotePresentationFetcher.Preview(0, identity)),
            (member, result) -> fail("Retired download reached its receiver"));
        assertTrue(requestId > 0);
        fragment(0, false);
        assertFalse(completion.isDone());
    }

    public void verifyRetired() {
        assertTrue(completion.isCompletedExceptionally());
        fragment(1, true);
        var late = PreviewFragmentProto.newBuilder().setDataTransferId(requestId).build();
        ClientNetworkIngress.receive(connection, late, ignored -> fail("Old ingress still has a transfer"));
    }

    private void fragment(long offset, boolean last) {
        try (var bytes = ArrayBuffer.move(new byte[] {7})) {
            var fragment = PreviewFragmentProto.newBuilder().setDataTransferId(requestId).setSlot(0).setOffset(offset)
                .setFinalFragment(last).setDelivery(PresentationDelivery.DATA).build();
            ClientNetworkIngress.receive(connection, fragment, transfer -> transfer.acceptPreview(fragment, bytes));
        }
    }
}
