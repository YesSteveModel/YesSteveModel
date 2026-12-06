package com.elfmcys.ysm.model.resource.client.preview;

import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkFetcher.ChunkReceiver;
import com.elfmcys.ysm.model.storage.PreviewStore;
import com.elfmcys.ysm.proto.network.PreviewRepairStatus;
import com.elfmcys.ysm.proto.network.ResourceFailureReason;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Requests the finite missing-preview selection, the main target's generation inputs, and upload for one connection.
 *
 * <p>
 * Execution: the client owner requests the selection and uploads. Generation workers may request inputs. Cancelling a
 * result retires its transport work on the same connection.
 *
 * <p>
 * Seam: [Management preview repair](docs/architecture/network/overview.md#显式管理补图).
 */
public interface PreviewRepairTransport {
    CompletableFuture<List<MissingItem>> queryMissingPreviews();

    CompletableFuture<Void> fetchManagement(ModelFileIdentity identity, List<AssetContainerView.ChunkInfo> chunks,
        ChunkReceiver receiver);

    /**
     * <p>
     * Ensures: {@code COMMITTED} reflects the server's durable preview commit.
     *
     * <p>
     * Ownership: the adapter borrows {@code preview} through the call and retains the bytes needed for upload.
     */
    CompletableFuture<PreviewRepairStatus> uploadPreview(ModelFileIdentity identity,
        PreviewStore.EncodedPreview preview);

    record MissingItem(ModelFileIdentity identity, String path, ResourceFailureReason probeFailure) {
    }

    /** The server ended generation input delivery because the repair was skipped. */
    final class Skipped extends IOException {
        private final PreviewRepairStatus status;

        public Skipped(PreviewRepairStatus status) {
            super("Preview repair skipped: " + status);
            this.status = status;
        }

        public PreviewRepairStatus status() {
            return status;
        }
    }
}
