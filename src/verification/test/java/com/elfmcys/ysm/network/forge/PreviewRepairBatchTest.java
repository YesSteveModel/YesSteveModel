package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.diagnostics.TraceContext;

import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.catalog.content.CatalogContentBinding;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogEntry;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogPresentation;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.ModelRepresentation;
import com.elfmcys.ysm.format.schema.file.ChunkDataSource;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkFetcher;
import com.elfmcys.ysm.model.session.client.state.ActivationSnapshot;
import com.elfmcys.ysm.model.storage.PreviewStore;
import com.elfmcys.ysm.model.storage.TestPreviews;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelWorkSummary;
import com.elfmcys.ysm.model.resource.client.preview.PreviewRepairBatch;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.session.client.state.PublicationEntry;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import com.elfmcys.ysm.network.session.SessionMode;
import com.elfmcys.ysm.proto.network.*;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PreviewRepairBatchTest {
    @Test
    void completeSelectionKeepsProbeFailureAndKnownRepairAsFiniteOutcomes() {
        var fixture = new Fixture();
        fixture.query(ResourceFailureReason.UNAVAILABLE, ResourceFailureReason.UNSPECIFIED);
        fixture.batch.repaired(identity(2));
        fixture.batch.tick();
        fixture.batch.tick();
        fixture.batch.tick();
        assertTrue(fixture.batch.terminal());
        var summary = fixture.summaries.get(0);
        assertEquals(2, summary.total());
        assertEquals(1, summary.failed());
        assertEquals(1, summary.skipped());
        assertEquals(0, summary.unprocessed());
        assertEquals(1, fixture.requests.size());
    }

    @Test
    void removeAndReaddDoesNotRestoreAnUnstartedSelectionIncarnation() {
        var fixture = new Fixture();
        fixture.query(ResourceFailureReason.UNSPECIFIED);
        fixture.batch.tick(); // Metadata remains Pending; the fixed item has not started.
        fixture.session.publishPublication(new RemotePublicationSnapshot(List.of(), Set.of(), List.of(), Map.of()));
        fixture.session.publishPublication(publication(1));
        fixture.batch.tick();
        fixture.batch.tick();
        assertEquals(1, fixture.summaries.get(0).skipped());
        assertEquals(1, fixture.requests.size());
    }

    @Test
    void disconnectAfterCompleteQueryAccountsEveryUnstartedItem() {
        var fixture = new Fixture();
        fixture.query(ResourceFailureReason.UNSPECIFIED, ResourceFailureReason.UNSPECIFIED);
        fixture.batch.close();
        fixture.batch.close();
        var summary = fixture.summaries.get(0);
        assertTrue(summary.stopped());
        assertEquals(2, summary.unprocessed());
        assertTrue(summary.items().isEmpty());
        assertEquals(1, fixture.summaries.size());
    }

    @Test
    void queryFailureDoesNotPretendAnIncompleteSelectionIsACompleteBatch() {
        var fixture = new Fixture();
        fixture.transfer.fail(ResourceTransferFailureProto.newBuilder().setDataTransferId(1)
            .setReason(ResourceFailureReason.BUSY).build());
        fixture.transfer.drainCompletions();
        fixture.batch.tick();
        assertTrue(fixture.batch.terminal());
        assertEquals(1, fixture.failures.size());
        assertTrue(fixture.summaries.isEmpty());
    }

    @Test
    void closeReleasesBothQueuedAndUncancellableLateImagesWithoutUploading() throws Exception {
        for (var readyBeforeClose : List.of(true, false)) {
            var image = new CompletableFuture<PreviewStore.EncodedPreview>() {
                @Override
                public boolean cancel(boolean interrupt) {
                    return false;
                }
            };
            var starts = new java.util.concurrent.atomic.AtomicInteger();
            var fixture = new Fixture((content, fetcher) -> {
                starts.incrementAndGet();
                return image;
            });
            fixture.activate();
            fixture.query(ResourceFailureReason.UNSPECIFIED);
            fixture.batch.tick();
            assertEquals(1, starts.get());

            try (var encoded = TestPreviews.blank()) {
                if (readyBeforeClose)
                    image.complete(encoded);
                fixture.batch.close();
                if (!readyBeforeClose)
                    image.complete(encoded);
                assertThrows(IllegalStateException.class, encoded::acquireBytes);
            }
            assertEquals(1, fixture.requests.size());
            assertEquals(1, fixture.summaries.size());
            assertTrue(fixture.summaries.get(0).stopped());
        }
    }

    @Test
    void closeAccountsACommitAlreadyDeliveredAndRetiresPendingUpload() throws Exception {
        for (var committedBeforeClose : List.of(true, false)) {
            try (var encoded = TestPreviews.blank()) {
                var fixture = new Fixture((content, fetcher) -> CompletableFuture.completedFuture(encoded));
                fixture.activate();
                fixture.query(ResourceFailureReason.UNSPECIFIED);
                fixture.batch.tick();
                fixture.batch.tick();
                var request = assertInstanceOf(PreviewUploadRequestProto.class, fixture.requests.get(1));
                var transferId = request.dataTransferId();
                fixture.transfer.acceptUploadAdmission(
                    PreviewUploadAdmissionProto.newBuilder().setDataTransferId(transferId).build());
                fixture.transfer.tickUpload();
                assertEquals(1, fixture.uploadFragments.size());
                assertTrue(fixture.uploadFragments.get(0).finalFragment());
                assertTrue(fixture.summaries.isEmpty());

                var result = PreviewRepairResultProto.newBuilder().setDataTransferId(transferId)
                    .setStatus(PreviewRepairStatus.COMMITTED).build();
                if (committedBeforeClose) {
                    fixture.transfer.acceptRepairResult(result);
                    fixture.transfer.drainCompletions();
                }
                fixture.batch.close();
                if (!committedBeforeClose) {
                    fixture.transfer.acceptRepairResult(result);
                    fixture.transfer.drainCompletions();
                }
                fixture.batch.tick();
                fixture.batch.close();
                assertTrue(fixture.batch.terminal());
                assertEquals(1, fixture.summaries.size());
                var summary = fixture.summaries.get(0);
                assertTrue(summary.stopped());
                assertEquals(committedBeforeClose ? 1 : 0, summary.success());
                assertEquals(committedBeforeClose ? 0 : 1, summary.failed());
                assertEquals(0, summary.unprocessed());
                assertEquals(committedBeforeClose ? List.of() : List.of(transferId), fixture.cancellations);
                assertThrows(IllegalStateException.class, encoded::acquireBytes);
            }
        }
    }

    private static final class Fixture {
        final ClientModelSession session = new ClientModelSession(SessionMode.AUTO, true, CatalogSnapshot::empty);
        final List<us.hebi.quickbuf.ProtoMessage<?>> requests = new ArrayList<>();
        final List<PreviewUploadFragmentProto> uploadFragments = new ArrayList<>();
        final List<Long> cancellations = new ArrayList<>();
        final ClientAssetTransfer transfer;
        final List<ModelWorkSummary> summaries = new ArrayList<>();
        final List<Throwable> failures = new ArrayList<>();
        final PreviewRepairBatch batch;

        Fixture() {
            this((content, fetcher) -> {
                throw new AssertionError("Unstarted items must not generate");
            });
        }

        Fixture(BiFunction<ModelContent, RemoteChunkFetcher, CompletableFuture<PreviewStore.EncodedPreview>> images) {
            session.onServerHello(ProtocolVersion.CURRENT, false);
            session.commitAcceptedSession();
            session.publishFull(publication(1, 2));
            transfer = new ClientAssetTransfer(new ClientAssetTransfer.Sender() {
                @Override
                public void request(us.hebi.quickbuf.ProtoMessage<?> message, TraceContext trace) {
                    requests.add(message);
                }

                @Override
                public void cancel(ResourceTransferCancelProto message, TraceContext trace) {
                    cancellations.add(message.dataTransferId());
                }

                @Override
                public int fragment(PreviewUploadFragmentProto message, UniBuffer bytes, TraceContext trace) {
                    uploadFragments.add(message);
                    return bytes.size();
                }
            });
            batch = new PreviewRepairBatch(session, transfer, images, ignored -> {
            }, summaries::add, failures::add);
        }

        void activate() {
            var id = identity(1);
            var publication = publication(1);
            var authority = publication.entries().get(id.modelId());
            var content = new ModelContent() {
                @Override
                public ModelId modelId() {
                    return id.modelId();
                }

                @Override
                public ModelRepresentation representation() {
                    throw new AssertionError();
                }

                @Override
                public ChunkDataSource chunks() {
                    throw new AssertionError();
                }
            };
            var record = new CatalogRecord(
                new CatalogEntry(id.modelId(), authority.path(), authority.access(),
                    CatalogPresentation.empty("preview")),
                CatalogLocation.parse(authority.path().value()), new CatalogContentBinding(id.modelId(), content));
            session.publishFull(publication);
            session.publishActivation(new ActivationSnapshot(publication,
                Map.of(id.modelId(), new ActivationSnapshot.Ready(authority, record))));
        }

        void query(ResourceFailureReason... failures) {
            var result = MissingPreviewFragmentProto.newBuilder().setDataTransferId(1).setFinalFragment(true);
            for (int i = 0; i < failures.length; i++) {
                var member = identity(i + 1);
                result.addEntries(MissingPreviewEntryProto.newBuilder().setModelId(member.modelId().toString())
                    .setContainerId(ByteBuffer.wrap(member.containerId().bytes()))
                    .setHierarchyPath("local:fixture/" + (i + 1)).setProbeFailure(failures[i]).build());
            }
            transfer.acceptMissingPreviews(result.build());
            transfer.drainCompletions();
        }
    }

    private static RemotePublicationSnapshot publication(int... markers) {
        var entries = new ArrayList<PublicationEntry>();
        for (int marker : markers)
            entries.add(new PublicationEntry(identity(marker), new HierarchyPath("local:fixture/" + marker),
                CatalogAccess.PUBLIC, true));
        return new RemotePublicationSnapshot(entries, Set.of(), List.of(), Map.of());
    }

    private static ModelFileIdentity identity(int marker) {
        var bytes = new byte[32];
        bytes[0] = (byte)marker;
        var container = new byte[32];
        container[0] = (byte)(marker + 100);
        return new ModelFileIdentity(ModelId.fromHash(new Hash256(bytes)), new Hash256(container));
    }
}
