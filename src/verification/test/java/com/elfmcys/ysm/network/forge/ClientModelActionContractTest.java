package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.diagnostics.TraceContext;

import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.proto.network.ChunkFragmentProto;
import com.elfmcys.ysm.proto.network.ModelChunkRequestProto;
import com.elfmcys.ysm.proto.network.ResourceFailureReason;
import com.elfmcys.ysm.proto.network.ResourceTransferCancelProto;
import com.elfmcys.ysm.proto.network.ResourceTransferFailureProto;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;
import us.hebi.quickbuf.ProtoMessage;

import static org.junit.jupiter.api.Assertions.*;

class ClientModelActionContractTest {
    @Test
    void fittingDescriptorUsesOneIdAndCompletesOutOfOrderRanges() {
        var sender = new RecordingSender();
        var transfers = new ClientAssetTransfer(sender);
        var received = new HashMap<String, byte[]>();
        var result = transfers.fetch(identity(), List.of(chunk("b", 4), chunk("a", 2)), (chunk, bytes) -> {
            var copy = new byte[bytes.size()];
            bytes.nio().get(copy);
            received.put(chunk.type(), copy);
        });

        var request = assertInstanceOf(ModelChunkRequestProto.class, sender.requests.get(0));
        assertEquals(1, request.dataTransferId());
        assertEquals("a", request.chunks().get(0).name());
        assertEquals("b", request.chunks().get(1).name());

        accept(transfers, 1, "b", 2, true, 3, 4);
        accept(transfers, 1, "b", 0, false, 1, 2);
        accept(transfers, 1, "b", 0, false, 1, 2);
        accept(transfers, 1, "a", 0, true, 5, 6);

        result.join();
        assertArrayEquals(new byte[] {1, 2, 3, 4}, received.get("b"));
        assertArrayEquals(new byte[] {5, 6}, received.get("a"));
    }

    @Test
    void directMediaKeepsPackedDimensionsWithoutChargingThemAsExpandedBytes() {
        var sender = new RecordingSender();
        var transfers = new ClientAssetTransfer(sender);
        var packed = (16384 << 16) | 128;
        var hash = new byte[Hash256.SIZE];
        var image = new AssetContainerView.ChunkInfo("blob-1", "ZTX", 0, 1, packed, 0, 0, 0, hash);
        var compressed = new AssetContainerView.ChunkInfo("blob-2", "zstd", 0, 1, 512 << 20, 0, 0, 0, hash);
        assertTrue(transfers.fetch(identity(), List.of(image, compressed), (chunk, bytes) -> fail())
            .isCompletedExceptionally());
        assertTrue(sender.requests.isEmpty());
        var received =
            transfers.fetch(identity(), List.of(image), (chunk, bytes) -> assertEquals(packed, chunk.decodeSize()));
        var request = assertInstanceOf(ModelChunkRequestProto.class, sender.requests.get(0));
        assertEquals(packed, request.chunks().get(0).decodedSize());
        accept(transfers, request.dataTransferId(), "blob-1", 0, true, 1);
        received.join();
    }

    @Test
    void wrongTypedMemberFailsWholeChildAndLateDataCannotReopenIt() {
        var sender = new RecordingSender();
        var transfers = new ClientAssetTransfer(sender);
        var result = transfers.fetch(identity(), List.of(chunk("required", 1)), (chunk, bytes) -> fail());

        accept(transfers, 1, "other", 0, true, 1);
        assertThrows(CompletionException.class, result::join);
        assertEquals(List.of(1L), sender.cancels);
        accept(transfers, 1, "required", 0, true, 1);
        assertEquals(1, sender.requests.size());
    }

    @Test
    void oversizedDescriptorUsesSequentialExactChildrenAndKeepsCommittedMembers() {
        var sender = new RecordingSender();
        var transfers = new ClientAssetTransfer(sender);
        var random = new Random(23);
        var chunks = new ArrayList<AssetContainerView.ChunkInfo>();
        for (var index = 0; index < ClientAssetTransfer.MAX_ACTION_MEMBERS; index++) {
            chunks.add(chunk(randomText(random, 240) + index, 1));
        }
        var delivered = new ArrayList<String>();
        var result = transfers.fetch(identity(), chunks, (chunk, bytes) -> delivered.add(chunk.type()));

        assertEquals(1, sender.requests.size());
        var first = (ModelChunkRequestProto)sender.requests.get(0);
        assertTrue(first.chunks().size() < chunks.size());
        for (var member : first.chunks()) {
            accept(transfers, first.dataTransferId(), member.name(), 0, true, 7);
        }
        assertEquals(2, sender.requests.size());
        var second = (ModelChunkRequestProto)sender.requests.get(1);
        transfers.fail(ResourceTransferFailureProto.newBuilder().setDataTransferId(second.dataTransferId())
            .setReason(ResourceFailureReason.BUSY).build());
        transfers.drainCompletions();

        assertThrows(CompletionException.class, result::join);
        assertEquals(first.chunks().size(), delivered.size());
    }

    @Test
    void wireOrderGovernsPartialDeliveryBeforeMainThreadPublication() {
        var sender = new RecordingSender();
        var transfers = new ClientAssetTransfer(sender);
        var received = new ArrayList<String>();
        var result = transfers.fetch(identity(), List.of(chunk("first", 1), chunk("last", 1)),
            (chunk, bytes) -> received.add(chunk.type()));
        var bytes = ArrayBuffer.borrow(new byte[] {42});
        transfers.acceptChunk(
            ChunkFragmentProto.newBuilder().setDataTransferId(1).setName("first").setFinalFragment(true).build(),
            bytes);
        transfers.fail(ResourceTransferFailureProto.newBuilder().setDataTransferId(1)
            .setReason(ResourceFailureReason.BUSY).build());
        transfers.acceptChunk(
            ChunkFragmentProto.newBuilder().setDataTransferId(1).setName("last").setFinalFragment(true).build(), bytes);
        assertTrue(received.isEmpty());
        assertFalse(result.isDone());

        transfers.drainCompletions();

        assertEquals(List.of("first"), received);
        assertThrows(CompletionException.class, result::join);

        var completed =
            transfers.fetch(identity(), List.of(chunk("last", 1)), (chunk, value) -> received.add(chunk.type()));
        transfers.acceptChunk(
            ChunkFragmentProto.newBuilder().setDataTransferId(2).setName("last").setFinalFragment(true).build(), bytes);
        transfers.fail(ResourceTransferFailureProto.newBuilder().setDataTransferId(2)
            .setReason(ResourceFailureReason.BUSY).build());
        transfers.drainCompletions();
        completed.join();
        assertEquals(List.of("first", "last"), received);
    }

    @Test
    void drainingABacklogYieldsAndOldConnectionCannotDeliverRemainingBytes() {
        var previous = new ClientAssetTransfer(new RecordingSender());
        var current = new ClientAssetTransfer(new RecordingSender());
        var oldDeliveries = new ArrayList<String>();
        var newDeliveries = new ArrayList<String>();
        var chunks = new ArrayList<AssetContainerView.ChunkInfo>();
        for (int i = 0; i < 64; i++)
            chunks.add(chunk("item" + i, 1));
        var obsolete = previous.fetch(identity(), chunks, (chunk, bytes) -> oldDeliveries.add(chunk.type()));
        var bytes = ArrayBuffer.borrow(new byte[] {7});
        for (var chunk : chunks)
            previous.acceptChunk(ChunkFragmentProto.newBuilder().setDataTransferId(1).setName(chunk.type())
                .setFinalFragment(true).build(), bytes);
        previous.drainCompletions();
        var beforeClose = List.copyOf(oldDeliveries);
        assertFalse(beforeClose.isEmpty());
        assertTrue(beforeClose.size() < chunks.size());
        assertFalse(obsolete.isDone());
        previous.close();
        assertTrue(obsolete.isCompletedExceptionally());

        var live =
            current.fetch(identity(), List.of(chunk("new", 1)), (chunk, value) -> newDeliveries.add(chunk.type()));
        var terminal =
            ChunkFragmentProto.newBuilder().setDataTransferId(1).setName("new").setFinalFragment(true).build();
        previous.acceptChunk(terminal, bytes);
        previous.fail(ResourceTransferFailureProto.newBuilder().setDataTransferId(1)
            .setReason(ResourceFailureReason.UNAVAILABLE).build());
        previous.drainCompletions();
        assertEquals(beforeClose, oldDeliveries);
        assertFalse(live.isDone());
        current.acceptChunk(terminal, bytes);
        current.drainCompletions();
        live.join();
        assertEquals(List.of("new"), newDeliveries);
    }

    @Test
    void oneOversizedMemberFailsLocallyWithoutAllocatingAnId() {
        var sender = new RecordingSender();
        var transfers = new ClientAssetTransfer(sender);
        var name = randomText(new Random(29), 70_000);
        var result = transfers.fetch(identity(), List.of(chunk(name, 1)), (chunk, bytes) -> fail());

        assertThrows(CompletionException.class, result::join);
        assertTrue(sender.requests.isEmpty());
    }

    private static void accept(ClientAssetTransfer transfers, long id, String name, long offset, boolean terminal,
        int... values) {
        var bytes = new byte[values.length];
        for (var index = 0; index < values.length; index++)
            bytes[index] = (byte)values[index];
        transfers.acceptChunk(ChunkFragmentProto.newBuilder().setDataTransferId(id).setName(name).setOffset(offset)
            .setFinalFragment(terminal).build(), ArrayBuffer.borrow(bytes));
        transfers.drainCompletions();
    }

    private static AssetContainerView.ChunkInfo chunk(String name, int size) {
        var hash = new byte[Hash256.SIZE];
        Arrays.fill(hash, (byte)name.hashCode());
        return new AssetContainerView.ChunkInfo(name, "raw", 0, size, size, 0, 0, 0, hash);
    }

    private static ModelFileIdentity identity() {
        return new ModelFileIdentity(ModelId.fromHash(hash(1)), hash(2));
    }

    private static Hash256 hash(int value) {
        var bytes = new byte[Hash256.SIZE];
        Arrays.fill(bytes, (byte)value);
        return new Hash256(bytes);
    }

    private static String randomText(Random random, int size) {
        var alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        var result = new StringBuilder(size);
        for (var index = 0; index < size; index++) {
            result.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return result.toString();
    }

    private static final class RecordingSender implements ClientAssetTransfer.Sender {
        private final List<ProtoMessage<?>> requests = new ArrayList<>();
        private final List<Long> cancels = new ArrayList<>();

        @Override
        public void request(ProtoMessage<?> request, TraceContext trace) {
            requests.add(request);
        }

        @Override
        public void cancel(ResourceTransferCancelProto cancel, TraceContext trace) {
            cancels.add(cancel.dataTransferId());
        }
    }
}
