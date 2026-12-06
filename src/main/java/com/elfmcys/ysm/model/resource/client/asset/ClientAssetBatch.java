package com.elfmcys.ysm.model.resource.client.asset;

import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelPackDescriptor;

/**
 * Collects asset loads against one catalog/session snapshot for one consumer lifetime.
 *
 * <p>
 * Execution: register requests before one submit. Local reads or probes may start and complete during registration;
 * submit enables remaining remote work. The page owner drains leaf completions through advance before publishing
 * textures. Closing retires pending inputs without requiring another advance.
 *
 * <p>
 * Ownership: this batch owns delivered encoded inputs until close. A consumer that outlives the batch must acquire
 * independent retention before closing it. The page owner closes the batch once its display uses end.
 *
 * <p>
 * Seam: implements [page image acquisition](docs/architecture/client-presentation/overview.md#页面需求与展示消费); bytes and CPU
 * completion do not imply a registered host texture.
 */
public final class ClientAssetBatch implements AutoCloseable {
    private final ClientAssetRepository.Batch delegate;

    public ClientAssetBatch(ClientAssetRepository.Batch delegate) {
        this.delegate = delegate;
    }

    public ResidentImages images() {
        return delegate.images();
    }

    public ImageRequest imageRequest(ModelId model, ModelAssetSelector selector) {
        return delegate.imageRequest(model, selector);
    }

    public ImageRequest coverRequest(ModelPackDescriptor pack) {
        return delegate.coverRequest(pack);
    }

    /**
     * Seals registration and allows remote dispatch once pending local probes have finished.
     *
     * @throws IllegalStateException on repeated submit or after close
     */
    public void submit() {
        delegate.submit();
    }

    ClientAssetBatch next() {
        return new ClientAssetBatch(delegate.next());
    }

    int advance(int budget) {
        return delegate.advance(budget);
    }

    /**
     * Ends this consumer's use, requests cancellation, and releases delivered encoded inputs. Does not join producers
     * or retire other batches, model leases, or verified disk content.
     */
    @Override
    public void close() {
        delegate.close();
    }
}
