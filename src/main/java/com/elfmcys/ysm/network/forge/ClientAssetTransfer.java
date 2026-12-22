package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.format.container.ChunkDecoding;

import java.util.ArrayDeque;
import java.util.Set;
import java.util.HashSet;

import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.buffer.BufferStorage;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.container.AssetContainerConstant;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.resource.client.preview.PreviewRepairTransport;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkFetcher;
import com.elfmcys.ysm.model.session.client.RemoteMetadataFetcher;
import com.elfmcys.ysm.model.resource.client.remote.RemotePresentationFetcher;
import com.elfmcys.ysm.model.storage.PreviewStore;
import com.elfmcys.ysm.proto.network.ModelChunkPurpose;
import com.elfmcys.ysm.proto.network.MissingPreviewQueryProto;
import com.elfmcys.ysm.proto.network.MissingPreviewFragmentProto;
import com.elfmcys.ysm.proto.network.PreviewUploadRequestProto;
import com.elfmcys.ysm.proto.network.PreviewUploadAdmissionProto;
import com.elfmcys.ysm.proto.network.PreviewUploadFragmentProto;
import com.elfmcys.ysm.proto.network.PreviewRepairResultProto;
import com.elfmcys.ysm.proto.network.PreviewRepairStatus;
import net.minecraft.network.Connection;
import com.elfmcys.ysm.network.NetworkHandler;
import com.elfmcys.ysm.network.NetworkTrace;
import com.elfmcys.ysm.network.NetworkTrace.Event;
import com.elfmcys.ysm.network.ProtocolBuffer;
import com.elfmcys.ysm.network.frame.FrameCodec;
import com.elfmcys.ysm.network.protocol.ProtocolMessages;
import com.elfmcys.ysm.proto.network.ChunkFragmentProto;
import com.elfmcys.ysm.proto.network.ChunkMemberProto;
import com.elfmcys.ysm.proto.network.IconFragmentProto;
import com.elfmcys.ysm.proto.network.IconMemberProto;
import com.elfmcys.ysm.proto.network.MetadataPrefixFragmentProto;
import com.elfmcys.ysm.proto.network.MetadataPrefixRequestProto;
import com.elfmcys.ysm.proto.network.ModelChunkRequestProto;
import com.elfmcys.ysm.proto.network.PackCoverFragmentProto;
import com.elfmcys.ysm.proto.network.PackCoverMemberProto;
import com.elfmcys.ysm.proto.network.PresentationDelivery;
import com.elfmcys.ysm.proto.network.PresentationPageRequestProto;
import com.elfmcys.ysm.proto.network.PreviewFragmentProto;
import com.elfmcys.ysm.proto.network.PreviewMemberProto;
import com.elfmcys.ysm.proto.network.ResourceFailureReason;
import com.elfmcys.ysm.proto.network.ResourceTransferCancelProto;
import com.elfmcys.ysm.proto.network.ResourceTransferFailureProto;
import com.elfmcys.ysm.util.ProtoBytes;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntPredicate;
import org.jetbrains.annotations.Nullable;
import us.hebi.quickbuf.ProtoMessage;

/** Connection owner for typed model-distribution children and their monotonic ID stream. */
final class ClientAssetTransfer
    implements RemoteChunkFetcher, RemoteMetadataFetcher, RemotePresentationFetcher, PreviewRepairTransport {
    static final int MAX_METADATA_MEMBERS = 16_384;
    static final int MAX_ACTION_MEMBERS = 256;
    static final int MAX_FRAGMENT_RECORDS = 16_384;
    static final long MAX_METADATA_BYTES = 128L * 1024 * 1024;
    static final long MAX_CHUNK_STORED_BYTES = 128L * 1024 * 1024;
    static final long MAX_CHUNK_DECODE_BYTES = 512L * 1024 * 1024;
    static final long MAX_PRESENTATION_STORED_BYTES = 128L * 1024 * 1024;
    static final long MAX_PRESENTATION_DECODE_BYTES = 256L * 1024 * 1024;

    private static final Comparator<String> UTF8_ORDER = (left, right) -> Arrays
        .compareUnsigned(left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));

    private static final int PUBLICATION_BUDGET = 32;
    private final Thread ownerThread = Thread.currentThread();
    private final ArrayDeque<Publication> completions = new ArrayDeque<>();
    private final Set<Request<?>> requests = new HashSet<>();
    private Sender sender;
    private final Map<Long, PendingChild> active = new HashMap<>();
    private long nextTransferId;
    private boolean transferIdExhausted;
    private boolean closed;

    ClientAssetTransfer(Connection connection) {
        this(new Sender() {
            @Override
            public TraceContext trace() {
                return RuntimeTrace.client().context();
            }

            @Override
            public void request(ProtoMessage<?> request, @Nullable TraceContext trace) {
                if (!connection.isConnected())
                    throw new IllegalStateException("Connection closed");
                NetworkHandler.sendToServer(connection, request, trace);
            }

            @Override
            public void cancel(ResourceTransferCancelProto cancel, @Nullable TraceContext trace) {
                if (connection.isConnected())
                    NetworkHandler.sendToServer(connection, cancel, trace);
            }

            @Override
            public boolean writable() {
                if (!connection.isConnected() || !connection.channel().isWritable())
                    return false;
                var outbound = connection.channel().unsafe().outboundBuffer();
                return outbound == null || outbound.totalPendingWriteBytes() + 30L * 1024 < connection.channel()
                    .config().getWriteBufferHighWaterMark();
            }

            @Override
            public int fragment(PreviewUploadFragmentProto fragment, UniBuffer bytes, @Nullable TraceContext trace) {
                return NetworkHandler.sendToServer(connection,
                    com.elfmcys.ysm.network.NetworkPayload.withRaw(fragment, bytes.share()), trace);
            }
        });
    }

    ClientAssetTransfer(Sender sender) {
        this(sender, 1);
    }

    ClientAssetTransfer(Sender sender, long firstTransferId) {
        if (firstTransferId == 0) {
            throw new IllegalArgumentException("Remote transfer id must be nonzero");
        }
        this.sender = Objects.requireNonNull(sender, "sender");
        nextTransferId = firstTransferId;
    }

    @Override
    public CompletableFuture<Void> fetchMetadata(List<ModelFileIdentity> identities, MetadataReceiver receiver) {
        var input = List.copyOf(identities);
        return admit(output -> new Pages<ModelFileIdentity>(output, canonicalMetadata(input)) {
            ProtoMessage<?> packet(long id, List<ModelFileIdentity> slice) {
                return metadataRequest(id, slice);
            }

            PendingChild child(long id, List<ModelFileIdentity> slice) {
                return new MetadataChild(id, slice, receiver);
            }
        }.advance());
    }

    @Override
    public CompletableFuture<Void> fetch(ModelFileIdentity identity, List<AssetContainerView.ChunkInfo> chunks,
        ChunkReceiver receiver) {
        return fetchModel(identity, chunks, receiver, ModelChunkPurpose.ORDINARY);
    }

    @Override
    public CompletableFuture<Void> fetchManagement(ModelFileIdentity identity,
        List<AssetContainerView.ChunkInfo> chunks, ChunkReceiver receiver) {
        return fetchModel(identity, chunks, receiver, ModelChunkPurpose.GEN_PREVIEW_MAIN);
    }

    private CompletableFuture<Void> fetchModel(ModelFileIdentity identity, List<AssetContainerView.ChunkInfo> chunks,
        ChunkReceiver receiver, ModelChunkPurpose purpose) {
        var input = List.copyOf(chunks);
        return admit(output -> new Pages<AssetContainerView.ChunkInfo>(output, canonicalChunks(input)) {
            ProtoMessage<?> packet(long id, List<AssetContainerView.ChunkInfo> slice) {
                return modelRequest(id, identity, slice, purpose);
            }

            PendingChild child(long id, List<AssetContainerView.ChunkInfo> slice) {
                return new ModelChild(id, slice, receiver);
            }
        }.advance());
    }

    @Override
    public CompletableFuture<Void> fetch(List<RemotePresentationFetcher.Member> members,
        PresentationReceiver receiver) {
        var input = List.copyOf(members);
        return admit(output -> new Pages<RemotePresentationFetcher.Member>(output, canonicalPresentation(input)) {
            ProtoMessage<?> packet(long id, List<RemotePresentationFetcher.Member> slice) {
                return presentationRequest(id, slice);
            }

            PendingChild child(long id, List<RemotePresentationFetcher.Member> slice) {
                return new PresentationChild(id, slice, receiver);
            }
        }.advance());
    }

    @Override
    public CompletableFuture<List<MissingItem>> queryMissingPreviews() {
        return admit(output -> {
            var child = new QueryChild(allocateId());
            send(child, MissingPreviewQueryProto.newBuilder().setDataTransferId(child.id).build(), output,
                () -> output.succeed(List.copyOf(child.entries)));
        });
    }

    @Override
    public CompletableFuture<PreviewRepairStatus> uploadPreview(ModelFileIdentity identity,
        PreviewStore.EncodedPreview preview) {
        // The batch lends the image only through this call on the client owner.
        return admit(output -> {
            var child = new UploadChild(allocateId(), preview.acquireBytes());
            send(child,
                PreviewUploadRequestProto.newBuilder().setDataTransferId(child.id)
                    .setModelId(identity.modelId().toString())
                    .setContainerId(ByteBuffer.wrap(identity.containerId().bytes())).setEncodedSize(child.bytes.size())
                    .build(),
                output, () -> output.succeed(child.status));
        });
    }

    synchronized void acceptMissingPreviews(MissingPreviewFragmentProto message) {
        var child = typed(message.dataTransferId(), QueryChild.class);
        if (child == null)
            return;
        var previous = child.fragments.get(message.sequence());
        if (previous != null) {
            if (!previous.equals(message))
                fail(child, content("Conflicting preview query fragment"), true);
            return;
        }
        if (message.sequence() != child.fragments.size() || message.sequence() >= 65_536
            || child.totalBytes + message.getSerializedSize() > MAX_METADATA_BYTES
            || child.entries.size() + message.entries().size() > MAX_METADATA_MEMBERS
            || message.entries().isEmpty() && !message.finalFragment()) {
            fail(child, content("Incomplete or oversized preview query"), true);
            return;
        }
        try {
            for (var entry : message.entries()) {
                if (!ModelId.isValid(entry.modelId()) || entry.containerId().remaining() != Hash256.SIZE
                    || entry.probeFailure() != ResourceFailureReason.UNSPECIFIED
                        && entry.probeFailure() != ResourceFailureReason.UNAVAILABLE) {
                    throw content("Invalid preview query member");
                }
                var identity = new ModelFileIdentity(ModelId.parse(entry.modelId()),
                    new Hash256(ProtoBytes.copy(entry.containerId())));
                var path = com.elfmcys.ysm.model.domain.CatalogLocation.parse(entry.hierarchyPath()).value();
                if (!path.equals(entry.hierarchyPath())
                    || child.previous != null && compareIdentity(child.previous, identity) >= 0)
                    throw content("Noncanonical preview query");
                child.entries.add(new MissingItem(identity, path, entry.probeFailure()));
                child.previous = identity;
            }
            child.fragments.put(message.sequence(), message);
            child.totalBytes += message.getSerializedSize();
            if (message.finalFragment())
                complete(child);
        } catch (IOException | RuntimeException invalid) {
            fail(child, content("Invalid preview query member", invalid), true);
        }
    }

    private static int compareIdentity(ModelFileIdentity left, ModelFileIdentity right) {
        var model = left.modelId().compareTo(right.modelId());
        return model != 0 ? model : left.containerId().compareTo(right.containerId());
    }

    synchronized void acceptUploadAdmission(PreviewUploadAdmissionProto message) {
        var child = typed(message.dataTransferId(), UploadChild.class);
        if (child != null)
            child.admitted = true;
    }

    synchronized void acceptRepairResult(PreviewRepairResultProto message) {
        var child = active.get(message.dataTransferId());
        if (child == null)
            return;
        var status = message.status();
        if (status == null || status == PreviewRepairStatus.UNSPECIFIED
            || status == PreviewRepairStatus.COMMITTED && (!(child instanceof UploadChild upload) || !upload.sentAll)) {
            fail(child, content("Invalid preview repair terminal"), true);
            return;
        }
        if (child instanceof UploadChild upload) {
            upload.status = status;
            complete(child);
        } else if (child instanceof ModelChild && status != PreviewRepairStatus.COMMITTED) {
            fail(child, new Skipped(status), false);
        } else
            fail(child, content("Preview repair terminal for unrelated request"), true);
    }

    /** Bounded cursor: no worker or client tick waits for transport pressure or rate time. */
    synchronized void tickUpload() {
        var remaining = 4;
        for (var child : List.copyOf(active.values())) {
            if (!(child instanceof UploadChild upload) || !upload.admitted || upload.sentAll)
                continue;
            while (remaining > 0 && sender.writable()) {
                remaining--;
                var size = Math.min(24 * 1024, upload.bytes.size() - upload.offset);
                var fragment = PreviewUploadFragmentProto.newBuilder().setDataTransferId(upload.id)
                    .setOffset(upload.offset).setFinalFragment(upload.offset + size == upload.bytes.size()).build();
                try {
                    progress(upload, Event.UPLOAD_ATTEMPT, 0);
                    var frameBytes =
                        sender.fragment(fragment, upload.bytes.slice(upload.offset, size), upload.owner.trace);
                    upload.offset += size;
                    upload.sentAll = upload.offset == upload.bytes.size();
                    progress(upload, Event.UPLOAD_SUBMIT, frameBytes);
                    if (upload.sentAll)
                        break;
                } catch (RuntimeException failure) {
                    progress(upload, Event.UPLOAD_FAILED, 0);
                    fail(upload, AssetLoadException.access("Preview upload transport failed", failure), true);
                    break;
                }
            }
        }
    }

    synchronized void acceptMetadata(MetadataPrefixFragmentProto message) {
        var child = typed(message.dataTransferId(), MetadataChild.class);
        if (child == null)
            return;
        if (++child.recordCount > MAX_FRAGMENT_RECORDS || message.sequence() < 0
            || message.containerId().remaining() != Hash256.SIZE || message.payload().remaining() == 0) {
            fail(child, content("Invalid metadata prefix fragment"), true);
            return;
        }
        var containerId = new Hash256(ProtoBytes.copy(message.containerId()));
        var member = child.members.get(containerId);
        if (member == null) {
            fail(child, content("Unknown metadata prefix member"), true);
            return;
        }
        var payload = ProtoBytes.copy(message.payload());
        var fragment = new SequenceFragment(payload, message.finalFragment());
        var previous = member.fragments.get(message.sequence());
        if (previous != null) {
            if (!previous.equals(fragment)) {
                fail(child, content("Conflicting metadata prefix fragment"), true);
            }
            return;
        }
        if (member.finalSequence != null && message.sequence() > member.finalSequence
            || message.finalFragment() && member.finalSequence != null && member.finalSequence != message.sequence()
            || child.totalBytes + payload.length > MAX_METADATA_BYTES) {
            fail(child, content("Metadata prefix coverage exceeds its bounds"), true);
            return;
        }
        member.fragments.put(message.sequence(), fragment);
        child.totalBytes += payload.length;
        progress(child, Event.FRAGMENT_ACCEPT, payload.length);
        if (message.finalFragment())
            member.finalSequence = message.sequence();
        completeMetadataMember(child, member);
    }

    synchronized void acceptChunk(ChunkFragmentProto message, UniBuffer data) {
        var child = typed(message.dataTransferId(), ModelChild.class);
        if (child == null)
            return;
        if (++child.recordCount > MAX_FRAGMENT_RECORDS) {
            fail(child, content("Model chunk fragment count exceeds its bound"), true);
            return;
        }
        var member = child.members.get(message.name());
        RangeMember range = member;
        var before = range == null ? 0 : range.received;
        if (range == null || !acceptRange(range, message.offset(), message.finalFragment(), data)) {
            fail(child, content("Invalid model chunk range"), true);
            return;
        }
        if (range.received != before)
            progress(child, Event.FRAGMENT_ACCEPT, range.received - before);
        if (member.complete() && !member.delivered) {
            member.delivered = true;
            deliver(child, () -> {
                try (var bytes = member.assemble()) {
                    child.receiver.accept(member.chunk, bytes);
                }
            });
        }
        completeIfDelivered(child, child.members.values());
    }

    synchronized void acceptPreview(PreviewFragmentProto message, UniBuffer data) {
        acceptPresentation(message.dataTransferId(), PresentationKind.PREVIEW, message.slot(), message.offset(),
            message.finalFragment(), message.delivery(), data);
    }

    synchronized void acceptIcon(IconFragmentProto message, UniBuffer data) {
        acceptPresentation(message.dataTransferId(), PresentationKind.ICON, message.slot(), message.offset(),
            message.finalFragment(), message.delivery(), data);
    }

    synchronized void acceptPackCover(PackCoverFragmentProto message, UniBuffer data) {
        acceptPresentation(message.dataTransferId(), PresentationKind.PACK_COVER, message.slot(), message.offset(),
            message.finalFragment(), message.delivery(), data);
    }

    synchronized void fail(ResourceTransferFailureProto failure) {
        var child = active.get(failure.dataTransferId());
        if (child != null)
            fail(child, rejection(failure.reason()), false);
    }

    void close() {
        List<Request<?>> pending;
        synchronized (this) {
            if (closed)
                return;
            closed = true;
            active.values().forEach(child -> {
                transfer(child, Event.TRANSFER_CANCEL, "session-closed");
                releaseChild(child);
            });
            active.clear();
            completions.clear();
            pending = List.copyOf(requests);
            pending.forEach(request -> request.current = null);
            requests.clear();
            sender = null;
        }
        var failure = AssetLoadException.access("Model session closed during asset transfer");
        pending.forEach(request -> request.completeExceptionally(failure));
    }

    private void acceptPresentation(long transferId, PresentationKind kind, int slot, long offset, boolean terminal,
        PresentationDelivery delivery, UniBuffer data) {
        var child = typed(transferId, PresentationChild.class);
        if (child == null)
            return;
        if (++child.recordCount > MAX_FRAGMENT_RECORDS || slot < 0 || delivery == null
            || delivery == com.elfmcys.ysm.proto.network.PresentationDelivery.UNSPECIFIED) {
            fail(child, content("Invalid presentation fragment"), true);
            return;
        }
        var member = child.members.get(new PresentationKey(kind, slot));
        if (member == null) {
            fail(child, content("Unknown presentation member"), true);
            return;
        }
        if (delivery == PresentationDelivery.UNAVAILABLE || delivery == PresentationDelivery.ABSENT) {
            if ((delivery == PresentationDelivery.ABSENT) != (kind == PresentationKind.PREVIEW)) {
                fail(child, content("Delivery is not valid for this presentation kind"), true);
                return;
            }
            if (data.size() != 0 || offset != 0 || !terminal || member.range.received != 0) {
                fail(child, content("Invalid unavailable presentation outcome"), true);
                return;
            }
            if (!member.delivered) {
                member.emptyDelivery = delivery;
                member.delivered = true;
                progress(child, Event.FRAGMENT_ACCEPT, 0);
                var outcome = delivery == PresentationDelivery.ABSENT ? RemotePresentationFetcher.Absent.INSTANCE
                    : RemotePresentationFetcher.Unavailable.INSTANCE;
                deliver(child, () -> child.receiver.accept(member.descriptor, outcome));
            } else if (member.emptyDelivery != delivery) {
                fail(child, content("Conflicting presentation outcome"), true);
                return;
            }
        } else {
            var before = member.range.received;
            if (member.emptyDelivery != null || !acceptRange(member.range, offset, terminal, data)) {
                fail(child, content("Invalid presentation data range"), true);
                return;
            }
            child.totalBytes += member.range.received - before;
            if (child.totalBytes > MAX_PRESENTATION_STORED_BYTES) {
                fail(child, content("Presentation data exceeds its aggregate bound"), true);
                return;
            }
            if (member.range.received != before)
                progress(child, Event.FRAGMENT_ACCEPT, member.range.received - before);
            if (member.range.complete() && !member.delivered) {
                member.delivered = true;
                deliver(child, () -> {
                    var bytes = com.elfmcys.ysm.buffer.SharedBuffer.adopt(member.range.assemble());
                    child.receiver.accept(member.descriptor, new RemotePresentationFetcher.Data(bytes));
                });
            }
        }
        if (child.members.values().stream().allMatch(value -> value.delivered))
            complete(child);
    }

    private void completeMetadataMember(MetadataChild child, MetadataMember member) {
        if (member.delivered || member.finalSequence == null || member.finalSequence >= MAX_FRAGMENT_RECORDS
            || member.fragments.size() != member.finalSequence + 1)
            return;
        member.delivered = true;
        deliver(child, () -> {
            var output = new ByteArrayOutputStream();
            for (var sequence = 0; sequence <= member.finalSequence; sequence++)
                output.writeBytes(member.fragments.get(sequence).payload);
            try (var bytes = ArrayBuffer.move(output.toByteArray())) {
                child.receiver.accept(member.identity, bytes);
            }
        });
        if (child.members.values().stream().allMatch(value -> value.delivered))
            complete(child);
    }

    private static boolean acceptRange(RangeMember member, long offset, boolean terminal, UniBuffer data) {
        if (offset < 0 || data.size() <= 0)
            return false;
        final long end;
        try {
            end = Math.addExact(offset, data.size());
        } catch (ArithmeticException overflow) {
            return false;
        }
        if (end > member.expectedSize || member.exactSize && terminal && end != member.expectedSize)
            return false;
        var payload = new byte[data.size()];
        try {
            data.nio().get(payload);
        } finally {
            java.lang.ref.Reference.reachabilityFence(data);
        }
        var previous = member.fragments.get(offset);
        var range = new RangeFragment(payload, terminal);
        if (previous != null)
            return previous.equals(range);
        var lower = member.fragments.lowerEntry(offset);
        if (lower != null && lower.getKey() + lower.getValue().payload.length > offset)
            return false;
        var higher = member.fragments.ceilingEntry(offset);
        if (higher != null && end > higher.getKey())
            return false;
        if (member.finalEnd != null && (end > member.finalEnd || terminal && member.finalEnd != end))
            return false;
        member.fragments.put(offset, range);
        member.received += payload.length;
        if (terminal)
            member.finalEnd = end;
        return true;
    }

    private <T extends PendingChild> T typed(long id, Class<T> type) {
        if (closed)
            return null;
        var child = active.get(id);
        if (child == null)
            return null;
        if (!type.isInstance(child)) {
            fail(child, content("Remote fragment type does not match its request"), true);
            return null;
        }
        return type.cast(child);
    }

    private void completeIfDelivered(PendingChild child, Iterable<? extends Deliverable> members) {
        for (var member : members)
            if (!member.delivered())
                return;
        complete(child);
    }

    private void complete(PendingChild child) {
        if (active.remove(child.id, child)) {
            transfer(child, Event.TRANSFER_DONE,
                child instanceof UploadChild upload ? upload.status.name() : "terminal-assembled");
            releaseChild(child);
            deliver(child, child.success);
        }
    }

    private void fail(PendingChild child, IOException failure, boolean notifyServer) {
        if (active.remove(child.id, child)) {
            transfer(child, Event.TRANSFER_FAILED, failure.getMessage());
            releaseChild(child);
            if (notifyServer)
                cancelTransfer(child, "local-rejection");
            deliver(child, () -> child.owner.reject(failure));
        }
    }

    private void cancelTransfer(PendingChild child, @Nullable String reason) {
        if (closed || !child.requestSent)
            return;
        if (reason != null)
            transfer(child, Event.TRANSFER_CANCEL, reason);
        try {
            sender.cancel(ResourceTransferCancelProto.newBuilder().setDataTransferId(child.id).build(),
                child.owner.trace);
        } catch (RuntimeException ignored) {
            // The local terminal owns the result; cancel delivery is best effort.
        }
    }

    private static void transfer(PendingChild child, Event phase, String reason) {
        NetworkTrace.transfer(child.owner.trace, null, child.id, phase, reason);
    }

    private static void progress(PendingChild child, Event phase, long bytes) {
        NetworkTrace.clientProgress(child.owner.trace, child.id, phase, bytes);
    }

    private static void releaseChild(PendingChild child) {
        if (child instanceof UploadChild upload && upload.bytes != null) {
            upload.bytes.close();
            upload.bytes = null;
        } else if (child instanceof QueryChild query)
            query.fragments.clear();
    }

    private synchronized void send(PendingChild child, ProtoMessage<?> packet, Request<?> output, Delivery success) {
        if (closed || output.isDone()) {
            releaseChild(child);
            return;
        }
        child.owner = output;
        child.success = success;
        output.current = child;
        active.put(child.id, child);
        child.requestSent = true;
        transfer(child, Event.TRANSFER_START, "request-registered");
        try {
            sender.request(packet, output.trace);
        } catch (RuntimeException failure) {
            fail(child, AssetLoadException.access("Failed to submit remote asset request", failure), false);
        }
    }

    @FunctionalInterface
    private interface Delivery {
        void run() throws IOException;
    }

    @FunctionalInterface
    private interface Admission<T> {
        void start(Request<T> output) throws IOException;
    }

    private record Publication(Request<?> owner, Delivery deliver) {
    }

    private void deliver(PendingChild child, Delivery deliver) {
        completions.add(new Publication(child.owner, deliver));
    }

    private <T> CompletableFuture<T> admit(Admission<T> admission) {
        final Request<T> output;
        final Publication start;
        synchronized (this) {
            if (closed)
                return CompletableFuture.failedFuture(AssetLoadException.access("Model session is closed"));
            output = new Request<>(sender.trace());
            start = new Publication(output, () -> {
                if (closed)
                    throw AssetLoadException.access("Model session is closed");
                admission.start(output);
            });
            requests.add(output);
            if (Thread.currentThread() != ownerThread) {
                completions.add(start);
                return output;
            }
        }
        publish(start);
        return output;
    }

    void drainCompletions() {
        for (var count = 0; count < PUBLICATION_BUDGET; count++) {
            final Publication next;
            synchronized (this) {
                next = completions.pollFirst();
            }
            if (next == null)
                return;
            publish(next);
        }
    }

    private void publish(Publication publication) {
        if (publication.owner.isDone())
            return;
        try {
            publication.deliver.run();
        } catch (IOException | RuntimeException failure) {
            publication.owner.reject(failure);
        }
    }

    private final class Request<T> extends CompletableFuture<T> {
        private final @Nullable TraceContext trace;
        private PendingChild current;

        Request(@Nullable TraceContext trace) {
            this.trace = trace;
        }

        void succeed(T value) {
            release(false, null);
            complete(value);
        }

        void reject(Throwable failure) {
            release(true, "request-rejected");
            completeExceptionally(failure);
        }

        @Override
        public boolean cancel(boolean interrupt) {
            var cancelled = release(true, null);
            var result = super.cancel(interrupt);
            if (cancelled != 0)
                NetworkTrace.transfer(trace, null, cancelled, Event.TRANSFER_CANCEL, "request-abandoned");
            return result;
        }

        private long release(boolean abandon, @Nullable String reason) {
            var cancelled = 0L;
            synchronized (ClientAssetTransfer.this) {
                requests.remove(this);
                if (abandon) {
                    completions.removeIf(item -> item.owner == this);
                    if (current != null && active.remove(current.id, current)) {
                        cancelled = current.id;
                        releaseChild(current);
                        cancelTransfer(current, reason);
                    }
                }
                current = null;
            }
            return cancelled;
        }
    }

    private long allocateId() throws IOException {
        if (closed)
            throw AssetLoadException.access("Model session is closed");
        if (transferIdExhausted)
            throw AssetLoadException.access("Remote transfer id space is exhausted; reconnect is required");
        var result = nextTransferId;
        if (result == -1L) {
            transferIdExhausted = true;
        } else {
            nextTransferId = result + 1;
        }
        return result;
    }

    private static boolean fitsFrame(ProtoMessage<?> request) {
        var spec = ProtocolMessages.REGISTRY.find(request.getClass()).orElseThrow();
        try (var protobuf = ProtocolBuffer.serialize(request); var attachment = ArrayBuffer.allocate(0);
            var frame = FrameCodec.encode(spec.id(), protobuf, attachment)) {
            return true;
        } catch (IllegalArgumentException oversized) {
            return false;
        }
    }

    private static List<ModelFileIdentity> canonicalMetadata(List<ModelFileIdentity> identities) throws IOException {
        Objects.requireNonNull(identities, "identities");
        if (identities.isEmpty() || identities.size() > MAX_METADATA_MEMBERS) {
            throw content("Metadata action member count is invalid");
        }
        var canonical = new ArrayList<>(List.copyOf(identities));
        canonical.sort(Comparator.comparing(ModelFileIdentity::containerId));
        for (var index = 1; index < canonical.size(); index++) {
            if (canonical.get(index - 1).containerId().equals(canonical.get(index).containerId())) {
                throw content("Metadata action contains duplicate container ids");
            }
        }
        return List.copyOf(canonical);
    }

    private static List<AssetContainerView.ChunkInfo> canonicalChunks(List<AssetContainerView.ChunkInfo> chunks)
        throws IOException {
        Objects.requireNonNull(chunks, "chunks");
        if (chunks.isEmpty() || chunks.size() > MAX_ACTION_MEMBERS) {
            throw content("Model action member count is invalid");
        }
        var canonical = new ArrayList<>(List.copyOf(chunks));
        canonical.sort(Comparator.comparing(AssetContainerView.ChunkInfo::type, UTF8_ORDER));
        long stored = 0;
        long decoded = 0;
        String previous = null;
        for (var chunk : canonical) {
            if (chunk.type() == null || chunk.type().isBlank() || !chunk.type().equals(chunk.type().trim())
                || chunk.hash() == null || chunk.hash().length != Hash256.SIZE || chunk.size() <= 0
                || chunk.size() > AssetContainerConstant.MAX_FILE_SIZE || chunk.decodeSize() < 0
                || Objects.equals(previous, chunk.type())) {
                throw content("Model action contains an invalid chunk descriptor");
            }
            stored = Math.addExact(stored, chunk.size());
            decoded =
                Math.addExact(decoded, ChunkDecoding.logicalSize(chunk.encoding(), chunk.size(), chunk.decodeSize()));
            previous = chunk.type();
        }
        if (stored > MAX_CHUNK_STORED_BYTES || decoded > MAX_CHUNK_DECODE_BYTES) {
            throw content("Model action exceeds its byte bounds");
        }
        return List.copyOf(canonical);
    }

    private static List<RemotePresentationFetcher.Member>
        canonicalPresentation(List<RemotePresentationFetcher.Member> members) throws IOException {
        Objects.requireNonNull(members, "members");
        if (members.isEmpty() || members.size() > MAX_ACTION_MEMBERS) {
            throw content("Presentation action member count is invalid");
        }
        var canonical = new ArrayList<>(List.copyOf(members));
        canonical.sort(Comparator.comparing(ClientAssetTransfer::presentationKind)
            .thenComparingInt(RemotePresentationFetcher.Member::slot));
        long stored = 0;
        long decoded = 0;
        PresentationKey previous = null;
        for (var member : canonical) {
            var key = new PresentationKey(presentationKind(member), member.slot());
            if (member.slot() < 0 || key.equals(previous)) {
                throw content("Presentation action contains an invalid slot");
            }
            var size = presentationSize(member);
            var decodeSize = presentationDecodeSize(member);
            var descriptorValid = member instanceof RemotePresentationFetcher.Preview
                || presentationHash(member).length == Hash256.SIZE && !presentationEncoding(member).isBlank();
            if (size <= 0 || size > AssetContainerConstant.MAX_FILE_SIZE || decodeSize < 0 || !descriptorValid) {
                throw content("Presentation action contains an invalid descriptor");
            }
            stored = Math.addExact(stored, member instanceof RemotePresentationFetcher.Preview ? 0 : size);
            decoded = Math.addExact(decoded, decodeSize);
            previous = key;
        }
        if (stored > MAX_PRESENTATION_STORED_BYTES || decoded > MAX_PRESENTATION_DECODE_BYTES) {
            throw content("Presentation action exceeds its byte bounds");
        }
        return List.copyOf(canonical);
    }

    private static PresentationKind presentationKind(RemotePresentationFetcher.Member member) {
        if (member instanceof RemotePresentationFetcher.Preview)
            return PresentationKind.PREVIEW;
        if (member instanceof RemotePresentationFetcher.Icon)
            return PresentationKind.ICON;
        return PresentationKind.PACK_COVER;
    }

    private static int presentationSize(RemotePresentationFetcher.Member member) {
        if (member instanceof RemotePresentationFetcher.Preview)
            return PreviewStore.MAX_STORED_BYTES;
        if (member instanceof RemotePresentationFetcher.Icon icon)
            return icon.chunk().size();
        return ((RemotePresentationFetcher.PackCover)member).pack().coverSize();
    }

    private static int presentationDecodeSize(RemotePresentationFetcher.Member member) {
        if (member instanceof RemotePresentationFetcher.Preview)
            return 0;
        if (member instanceof RemotePresentationFetcher.Icon icon)
            return icon.chunk().decodeSize();
        return ((RemotePresentationFetcher.PackCover)member).pack().coverSize();
    }

    private static byte[] presentationHash(RemotePresentationFetcher.Member member) {
        if (member instanceof RemotePresentationFetcher.Preview)
            return new byte[Hash256.SIZE];
        if (member instanceof RemotePresentationFetcher.Icon icon)
            return icon.chunk().hash();
        return ((RemotePresentationFetcher.PackCover)member).pack().coverHash().bytes();
    }

    private static String presentationEncoding(RemotePresentationFetcher.Member member) {
        if (member instanceof RemotePresentationFetcher.Preview)
            return "preview";
        if (member instanceof RemotePresentationFetcher.Icon icon)
            return icon.chunk().encoding();
        return ((RemotePresentationFetcher.PackCover)member).pack().coverFormat();
    }

    private static AssetLoadException content(String message) {
        return AssetLoadException.content(message);
    }

    private static AssetLoadException content(String message, Throwable cause) {
        return AssetLoadException.content(message, cause);
    }

    static AssetLoadException rejection(ResourceFailureReason reason) {
        var message = "Server rejected remote asset: " + (reason == null ? "UNSPECIFIED" : reason.getName());
        if (reason == null)
            return content(message);
        return switch (reason) {
            case UNAUTHORIZED, NOT_FOUND, BUSY, UNAVAILABLE -> AssetLoadException.access(message);
            default -> content(message);
        };
    }

    interface Sender {
        default @Nullable TraceContext trace() {
            return null;
        }

        void request(ProtoMessage<?> request, @Nullable TraceContext trace);

        void cancel(ResourceTransferCancelProto cancel, @Nullable TraceContext trace);

        default boolean writable() {
            return true;
        }

        default int fragment(PreviewUploadFragmentProto fragment, UniBuffer bytes, @Nullable TraceContext trace) {
            throw new UnsupportedOperationException("Upload transport is unavailable");
        }
    }

    private abstract class Pages<M> {
        private final Request<Void> output;
        private final List<M> members;
        private int next;

        Pages(Request<Void> output, List<M> members) {
            this.output = output;
            this.members = members;
        }

        abstract ProtoMessage<?> packet(long id, List<M> slice);

        abstract PendingChild child(long id, List<M> slice);

        void advance() throws IOException {
            if (next == members.size()) {
                output.succeed(null);
                return;
            }
            int from = next;
            var end = largestFitting(from, members.size(),
                limit -> fitsFrame(packet(nextTransferId, members.subList(from, limit))));
            if (end == from)
                throw content("Asset request member cannot fit one frame");
            var id = allocateId();
            var slice = members.subList(from, end);
            next = end;
            send(child(id, slice), packet(id, slice), output, this::advance);
        }
    }

    private static int largestFitting(int from, int size, IntPredicate fits) {
        if (fits.test(size))
            return size;
        var low = from + 1;
        var high = size - 1;
        var best = from;
        while (low <= high) {
            var middle = low + (high - low) / 2;
            if (fits.test(middle)) {
                best = middle;
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return best;
    }

    private static MetadataPrefixRequestProto metadataRequest(long id, List<ModelFileIdentity> members) {
        var request = MetadataPrefixRequestProto.newBuilder().setDataTransferId(id);
        members.forEach(member -> request.addContainerIds(ByteBuffer.wrap(member.containerId().bytes())));
        return request.build();
    }

    private static ModelChunkRequestProto modelRequest(long id, ModelFileIdentity identity,
        List<AssetContainerView.ChunkInfo> members, ModelChunkPurpose purpose) {
        var request = ModelChunkRequestProto.newBuilder().setPurpose(purpose).setDataTransferId(id)
            .setModelId(identity.modelId().toString()).setContainerId(ByteBuffer.wrap(identity.containerId().bytes()));
        members.forEach(chunk -> request.addChunks(
            ChunkMemberProto.newBuilder().setName(chunk.type()).setExpectedHash(ByteBuffer.wrap(chunk.hash()))
                .setStoredSize(chunk.size()).setDecodedSize(chunk.decodeSize()).setEncoding(chunk.encoding()).build()));
        return request.build();
    }

    private static PresentationPageRequestProto presentationRequest(long id,
        List<RemotePresentationFetcher.Member> members) {
        var request = PresentationPageRequestProto.newBuilder().setDataTransferId(id);
        for (var member : members) {
            if (member instanceof RemotePresentationFetcher.Preview preview) {
                request.addPreviews(PreviewMemberProto.newBuilder().setSlot(preview.slot())
                    .setModelId(preview.identity().modelId().toString())
                    .setContainerId(ByteBuffer.wrap(preview.identity().containerId().bytes())).build());
            } else if (member instanceof RemotePresentationFetcher.Icon icon) {
                request.addIcons(IconMemberProto.newBuilder().setSlot(icon.slot())
                    .setModelId(icon.identity().modelId().toString())
                    .setContainerId(ByteBuffer.wrap(icon.identity().containerId().bytes())).setName(icon.chunk().type())
                    .setExpectedHash(ByteBuffer.wrap(icon.chunk().hash())).setStoredSize(icon.chunk().size())
                    .setDecodedSize(icon.chunk().decodeSize()).setEncoding(icon.chunk().encoding()).build());
            } else {
                var cover = (RemotePresentationFetcher.PackCover)member;
                request.addPackCovers(
                    PackCoverMemberProto.newBuilder().setSlot(cover.slot()).setHierarchyPath(cover.pack().hierarchy())
                        .setExpectedHash(ByteBuffer.wrap(cover.pack().coverHash().bytes()))
                        .setStoredSize(cover.pack().coverSize()).setDecodedSize(cover.pack().coverSize())
                        .setEncoding(cover.pack().coverFormat()).build());
            }
        }
        return request.build();
    }

    private abstract static sealed class PendingChild permits MetadataChild, ModelChild, PresentationChild, QueryChild, UploadChild {
        final long id;
        Request<?> owner;
        Delivery success;
        boolean requestSent;

        private PendingChild(long id) {
            this.id = id;
        }
    }

    private static final class QueryChild extends PendingChild {
        private final Map<Integer, MissingPreviewFragmentProto> fragments = new LinkedHashMap<>();
        private final List<MissingItem> entries = new ArrayList<>();
        private long totalBytes;
        private ModelFileIdentity previous;

        private QueryChild(long id) {
            super(id);
        }
    }

    private static final class UploadChild extends PendingChild {
        private BufferStorage bytes;
        private int offset;
        private boolean admitted;
        private boolean sentAll;
        private PreviewRepairStatus status;

        private UploadChild(long id, BufferStorage bytes) {
            super(id);
            this.bytes = bytes;
        }
    }

    private static final class MetadataChild extends PendingChild {
        private final Map<Hash256, MetadataMember> members = new LinkedHashMap<>();
        private final MetadataReceiver receiver;
        private int recordCount;
        private long totalBytes;

        private MetadataChild(long id, List<ModelFileIdentity> identities, MetadataReceiver receiver) {
            super(id);
            this.receiver = receiver;
            identities.forEach(identity -> members.put(identity.containerId(), new MetadataMember(identity)));
        }
    }

    private static final class ModelChild extends PendingChild {
        private final Map<String, ModelMember> members = new LinkedHashMap<>();
        private final ChunkReceiver receiver;
        private int recordCount;

        private ModelChild(long id, List<AssetContainerView.ChunkInfo> chunks, ChunkReceiver receiver) {
            super(id);
            this.receiver = receiver;
            chunks.forEach(chunk -> members.put(chunk.type(), new ModelMember(chunk)));
        }
    }

    private static final class PresentationChild extends PendingChild {
        private final Map<PresentationKey, PresentationMember> members = new LinkedHashMap<>();
        private final PresentationReceiver receiver;
        private int recordCount;
        private long totalBytes;

        private PresentationChild(long id, List<RemotePresentationFetcher.Member> descriptors,
            PresentationReceiver receiver) {
            super(id);
            this.receiver = receiver;
            descriptors
                .forEach(descriptor -> members.put(new PresentationKey(presentationKind(descriptor), descriptor.slot()),
                    new PresentationMember(descriptor, presentationSize(descriptor),
                        !(descriptor instanceof RemotePresentationFetcher.Preview))));
        }
    }

    private interface Deliverable {
        boolean delivered();
    }

    private static final class MetadataMember implements Deliverable {
        private final ModelFileIdentity identity;
        private final TreeMap<Integer, SequenceFragment> fragments = new TreeMap<>();
        private Integer finalSequence;
        private boolean delivered;

        private MetadataMember(ModelFileIdentity identity) {
            this.identity = identity;
        }

        @Override
        public boolean delivered() {
            return delivered;
        }
    }

    private static final class ModelMember extends RangeMember implements Deliverable {
        private final AssetContainerView.ChunkInfo chunk;
        private boolean delivered;

        private ModelMember(AssetContainerView.ChunkInfo chunk) {
            super(chunk.size());
            this.chunk = chunk;
        }

        @Override
        public boolean delivered() {
            return delivered;
        }
    }

    private static final class PresentationMember {
        private final RemotePresentationFetcher.Member descriptor;
        private final RangeMember range;
        private PresentationDelivery emptyDelivery;
        private boolean delivered;

        private PresentationMember(RemotePresentationFetcher.Member descriptor, long expectedSize, boolean exactSize) {
            this.descriptor = descriptor;
            this.range = new RangeMember(expectedSize, exactSize);
        }
    }

    private static class RangeMember {
        private final long expectedSize;
        private final boolean exactSize;
        private final TreeMap<Long, RangeFragment> fragments = new TreeMap<>();
        private long received;
        private Long finalEnd;

        private RangeMember(long expectedSize) {
            this(expectedSize, true);
        }

        private RangeMember(long expectedSize, boolean exactSize) {
            this.expectedSize = expectedSize;
            this.exactSize = exactSize;
        }

        final boolean complete() {
            if (finalEnd == null || received != finalEnd || exactSize && finalEnd != expectedSize)
                return false;
            long next = 0;
            for (var fragment : fragments.entrySet()) {
                if (fragment.getKey() != next)
                    return false;
                next += fragment.getValue().payload.length;
            }
            return next == finalEnd;
        }

        final BufferStorage assemble() {
            var output = ArrayBuffer.allocate(Math.toIntExact(finalEnd));
            var target = output.nio();
            fragments.values().forEach(fragment -> target.put(fragment.payload));
            target.flip();
            return output;
        }
    }

    private record SequenceFragment(byte[] payload, boolean terminal) {
        @Override
        public boolean equals(Object other) {
            return other instanceof SequenceFragment fragment && terminal == fragment.terminal
                && Arrays.equals(payload, fragment.payload);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(payload) + Boolean.hashCode(terminal);
        }
    }

    private record RangeFragment(byte[] payload, boolean terminal) {
        @Override
        public boolean equals(Object other) {
            return other instanceof RangeFragment fragment && terminal == fragment.terminal
                && Arrays.equals(payload, fragment.payload);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(payload) + Boolean.hashCode(terminal);
        }
    }

    private enum PresentationKind {
        PREVIEW, ICON, PACK_COVER
    }

    private record PresentationKey(PresentationKind kind, int slot) {
    }
}
