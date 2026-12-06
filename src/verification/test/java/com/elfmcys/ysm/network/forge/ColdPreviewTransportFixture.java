package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.diagnostics.TraceContext;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.model.catalog.content.CatalogContentBinding;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.ModelScanReport;
import com.elfmcys.ysm.model.resource.client.remote.RemotePresentationFetcher;
import com.elfmcys.ysm.model.resource.server.ServerResourceRuntime;
import com.elfmcys.ysm.model.session.server.ServerModelSession;
import com.elfmcys.ysm.model.storage.PreviewStore;
import com.elfmcys.ysm.network.ProtocolBuffer;
import com.elfmcys.ysm.network.dispatch.ResourceDispatchWorker;
import com.elfmcys.ysm.network.dispatch.SendResult;
import com.elfmcys.ysm.network.dispatch.ServerAssetTransfers;
import com.elfmcys.ysm.network.dispatch.TransportPort;
import com.elfmcys.ysm.network.frame.FrameCodec;
import com.elfmcys.ysm.network.frame.OutboundFrame;
import com.elfmcys.ysm.network.protocol.ProtocolMessages;
import com.elfmcys.ysm.proto.network.PresentationDelivery;
import com.elfmcys.ysm.proto.network.PresentationPageRequestProto;
import com.elfmcys.ysm.proto.network.PreviewFragmentProto;
import com.elfmcys.ysm.proto.network.ResourceTransferFailureProto;
import com.elfmcys.ysm.proto.network.ResourceTransferCancelProto;
import com.elfmcys.ysm.util.ProtoBytes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.jetbrains.annotations.Nullable;
import us.hebi.quickbuf.ProtoMessage;

import static org.junit.jupiter.api.Assertions.*;

/** Holds the production dispatch frames until the client test is ready to deliver them. */
public final class ColdPreviewTransportFixture implements AutoCloseable {
    private final List<PresentationPageRequestProto> requests = new ArrayList<>();
    private final List<ResourceTransferCancelProto> cancellations = new ArrayList<>();
    private final ClientAssetTransfer client = new ClientAssetTransfer(new ClientAssetTransfer.Sender() {
        @Override
        public void request(ProtoMessage<?> request, TraceContext trace) {
            requests.add(assertInstanceOf(PresentationPageRequestProto.class, request));
        }

        @Override
        public void cancel(ResourceTransferCancelProto cancel, TraceContext trace) {
            cancellations.add(cancel);
        }
    });

    public RemotePresentationFetcher fetcher() {
        return client;
    }

    public int requests() {
        return requests.size();
    }

    public void assertCancelled() {
        assertEquals(1, cancellations.size());
        assertEquals(request().dataTransferId(), cancellations.get(0).dataTransferId());
    }

    public Reply serve(ManagedContainer source, PreviewStore store) {
        var request = request();
        assertEquals(1, request.previews().size());
        assertEquals(0, request.icons().size());
        assertEquals(0, request.packCovers().size());
        var member = request.previews().get(0);
        var identity = source.representation().identity();
        assertEquals(0, member.slot());
        assertEquals(identity.modelId().toString(), member.modelId());
        assertTrue(ProtoBytes.equals(identity.containerId(), member.containerId()));

        var record = new CatalogRecord(source.location(), new CatalogContentBinding(identity.modelId(), source));
        var catalog = new CatalogSnapshot(Map.of(identity.modelId(), record), List.of(), ModelScanReport.empty());
        var session = new ServerModelSession(() -> catalog, false);
        assertTrue(session.activate());
        session.commitCatalog(catalog);
        var port = new RecordingPort();
        var failures = new ArrayList<ResourceTransferFailureProto>();
        try (var runtime = new ServerResourceRuntime(store, ignored -> {
        }); var worker = new ResourceDispatchWorker(1, 8, 0);
            var server = new ServerAssetTransfers(session, worker, port, () -> false, failures::add, runtime)) {
            worker.register(session, port);
            assertTrue(server.accept(request));
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (worker.queued(session) == 0 && failures.isEmpty() && System.nanoTime() < deadline) {
                runtime.tick();
                server.tick();
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            }
            while (worker.queued(session) != 0) {
                assertTrue(worker.dispatchOnce());
                server.tick();
            }
            assertEquals(1, (port.frames.isEmpty() ? 0 : 1) + failures.size(), "Expected a reply or a server failure");
            return new Reply(List.copyOf(port.frames), failures.isEmpty() ? null : failures.get(0));
        } finally {
            session.close();
        }
    }

    public void deliver(Reply reply, PresentationDelivery expectedDelivery, byte[] expectedBytes) {
        assertNull(reply.failure());
        var request = request();
        int offset = 0;
        for (int index = 0; index < reply.frames().size(); index++) {
            try (var decoded =
                FrameCodec.decode(reply.frames().get(index), id -> id == ProtocolMessages.PREVIEW_FRAGMENT_ID)) {
                var fragment = ProtocolBuffer.parse(decoded.protobuf(), PreviewFragmentProto::parseFrom);
                var attachment = decoded.attachment();
                assertEquals(request.dataTransferId(), fragment.dataTransferId());
                assertEquals(request.previews().get(0).slot(), fragment.slot());
                assertEquals(expectedDelivery, fragment.delivery());
                assertEquals(offset, fragment.offset());
                assertEquals(index + 1 == reply.frames().size(), fragment.finalFragment());
                var bytes = new byte[attachment.size()];
                attachment.nio().get(bytes);
                assertTrue(offset + bytes.length <= expectedBytes.length);
                assertArrayEquals(java.util.Arrays.copyOfRange(expectedBytes, offset, offset + bytes.length), bytes);
                offset += bytes.length;
                client.acceptPreview(fragment, attachment);
                client.drainCompletions();
            }
        }
        assertEquals(expectedBytes.length, offset);
        assertFalse(reply.frames().isEmpty());
    }

    public void deliverFailure(ResourceTransferFailureProto failure) {
        assertEquals(request().dataTransferId(), failure.dataTransferId());
        client.fail(failure);
        client.drainCompletions();
    }

    public void deliverFragment(long offset, boolean terminal, PresentationDelivery delivery, byte[] bytes) {
        client.acceptPreview(fragment(offset, terminal, delivery), ArrayBuffer.borrow(bytes));
        client.drainCompletions();
    }

    public void deliverFramedData(byte[] bytes) {
        for (int offset = 0; offset < bytes.length;) {
            int length = Math.min(24 * 1024, bytes.length - offset);
            int end = offset + length;
            var fragment = fragment(offset, end == bytes.length, PresentationDelivery.DATA);
            try (var protobuf = ProtocolBuffer.serialize(fragment);
                var frame = FrameCodec.encode(ProtocolMessages.PREVIEW_FRAGMENT_ID, protobuf,
                    ArrayBuffer.borrow(bytes, offset, length));
                var decoded = FrameCodec.decode(frame.bytes(), id -> id == ProtocolMessages.PREVIEW_FRAGMENT_ID)) {
                client.acceptPreview(ProtocolBuffer.parse(decoded.protobuf(), PreviewFragmentProto::parseFrom),
                    decoded.attachment());
            }
            client.drainCompletions();
            offset = end;
        }
    }

    private PreviewFragmentProto fragment(long offset, boolean terminal, PresentationDelivery delivery) {
        var request = request();
        return PreviewFragmentProto.newBuilder().setDataTransferId(request.dataTransferId())
            .setSlot(request.previews().get(0).slot()).setOffset(offset).setFinalFragment(terminal)
            .setDelivery(delivery).build();
    }

    private PresentationPageRequestProto request() {
        assertEquals(1, requests.size());
        return requests.get(0);
    }

    @Override
    public void close() {
        client.close();
    }

    public record Reply(List<byte[]> frames, @Nullable ResourceTransferFailureProto failure) {
    }

    private static final class RecordingPort implements TransportPort {
        private final List<byte[]> frames = new ArrayList<>();

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public boolean isWritable() {
            return true;
        }

        @Override
        public long highWatermarkBytes() {
            return 64 * 1024;
        }

        @Override
        public long pendingBytes() {
            return 0;
        }

        @Override
        public SendResult trySend(OutboundFrame frame) {
            frames.add(frame.bytes());
            return SendResult.SUCCESS;
        }
    }
}
