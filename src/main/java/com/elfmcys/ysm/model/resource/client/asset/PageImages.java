package com.elfmcys.ysm.model.resource.client.asset;

import com.elfmcys.ysm.client.texture.TextureHolder;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelPackDescriptor;
import com.elfmcys.ysm.natives.image.ImageInput;
import org.jetbrains.annotations.Nullable;
import java.util.ArrayList;
import java.util.concurrent.CompletionException;
import java.util.function.Function;

/**
 * Slots own uses; acquisition and physical release keep their original owners.
 *
 * <p>
 * Execution: page/slot access and host publication are render-owner confined. Only a claimed Preparation may cross to
 * its designated worker; its result must return to the render owner.
 *
 * <p>
 * Ownership: construction takes the batch's close responsibility. Slots borrow acquired inputs from that batch and hold
 * independent resident uses. Claimed preparation has its own completion obligation and must be published or closed even
 * after this page ends.
 *
 * <p>
 * Seam: implements [page result handoff](docs/architecture/client-presentation/overview.md#页面需求与展示消费) and [page
 * retirement](docs/architecture/client-presentation/overview.md#生命周期与失败).
 */
public final class PageImages implements AutoCloseable {
    private final ClientAssetBatch firstBatch;
    private final ArrayList<ClientAssetBatch> batches = new ArrayList<>();
    private ClientAssetBatch collecting;
    private final ResidentImages owner;
    private final java.util.function.BooleanSupplier accepting;
    private final ArrayList<Image> images = new ArrayList<>();
    private boolean submitted;
    private boolean closed;

    public PageImages(ClientAssetBatch batch) {
        this(batch, () -> true);
    }

    public PageImages(ClientAssetBatch batch, java.util.function.BooleanSupplier accepting) {
        this(batch, batch.images(), accepting);
    }

    PageImages(ClientAssetBatch batch, ResidentImages owner) {
        this(batch, owner, () -> true);
    }

    private PageImages(ClientAssetBatch batch, ResidentImages owner, java.util.function.BooleanSupplier accepting) {
        this.accepting = java.util.Objects.requireNonNull(accepting);
        this.firstBatch = batch;
        this.collecting = batch;
        batches.add(batch);
        this.owner = owner;
    }

    public Image preview(ModelId model) {
        return add(batch -> batch.imageRequest(model, ModelAssetSelector.preview()));
    }

    public Image presentation(ModelId model, ModelAssetSelector.PresentationAsset asset, int index) {
        return add(batch -> batch.imageRequest(model, ModelAssetSelector.presentation(asset, index)));
    }

    public Image packCover(ModelPackDescriptor pack) {
        return add(batch -> batch.coverRequest(pack));
    }

    private Image add(Function<ClientAssetBatch, ImageRequest> request) {
        if (closed || submitted || !accepting.getAsBoolean())
            throw new IllegalStateException("Page image batch is closed or submitted");
        var image = new Image(request);
        images.add(image);
        return image;
    }

    /**
     * Advances acquisition without decoding or host publication. READY only checks resident use; ONLINE also submits
     * this batch once. A closed page is a no-op. CPU work requires a separate claim.
     */
    public void advanceAcquisition(boolean allowLocal, boolean allowRemote) {
        if (closed || !accepting.getAsBoolean())
            return;
        images.forEach(image -> image.advance(allowLocal));
        if (allowRemote && collecting != null) {
            submitted = true;
            collecting.submit();
            collecting = null;
        }
        int remaining = 32;
        for (var batch : batches) {
            remaining -= batch.advance(remaining);
            if (remaining == 0)
                break;
        }
        refreshResidents();
    }

    /** Synchronously prepares and publishes claimed CPU work on the caller, for non-frame consumers. */
    public void advance(boolean allowLocal, boolean allowRemote) {
        if (closed || !accepting.getAsBoolean())
            return;
        advanceAcquisition(allowLocal, allowRemote);
        for (var image : images) {
            var preparation = image.claimPreparation();
            if (preparation == null)
                continue;
            try (preparation) {
                image.publish(preparation.prepare());
            } catch (Exception failure) {
                image.failed(failure);
            }
        }
        refreshResidents();
    }

    public void refreshResidents() {
        if (!closed)
            images.forEach(image -> image.advance(false));
    }

    @Override
    public void close() {
        if (closed)
            return;
        closed = true;
        Throwable failure = null;
        for (var batch : batches) {
            try {
                batch.close();
            } catch (Throwable error) {
                if (failure == null)
                    failure = error;
                else if (failure != error)
                    failure.addSuppressed(error);
            }
        }
        batches.clear();
        collecting = null;
        for (var image : images) {
            try {
                image.close();
            } catch (Throwable error) {
                if (failure == null)
                    failure = error;
                else if (failure != error)
                    failure.addSuppressed(error);
            }
        }
        images.clear();
        if (failure instanceof Error error)
            throw error;
        if (failure instanceof RuntimeException error)
            throw error;
    }

    /** A page-owned projection; loading, absence, and failure are distinct from host-texture readiness. */
    public final class Image {
        private Function<ClientAssetBatch, ImageRequest> requestFactory;
        private ImageRequest request;
        private ImageRequest.Load source;
        private ImageInput input;
        private ResidentImages.Use use;
        private Throwable failure;
        private boolean loading = true;
        private PreviewResult.Absent absent;
        private boolean discarded;
        private boolean displayed;
        private boolean closed;

        private Image(Function<ClientAssetBatch, ImageRequest> request) {
            requestFactory = request;
        }

        private void advance(boolean admitted) {
            if (closed || failure != null || absent != null || discarded)
                return;
            try {
                if (request == null) {
                    request = requestFactory.apply(firstBatch);
                }
                if (!request.allowed())
                    return;
                if (use != null && use.texture() != null)
                    return;
                if (use != null) {
                    use.close();
                    use = null;
                }
                use = owner.lookup(effectiveRequest());
                if (use != null) {
                    loading = false;
                    return;
                }
                loading = true;
                if (source == null && admitted) {
                    if (collecting == null) {
                        collecting = firstBatch.next();
                        batches.add(collecting);
                    }
                    if (collecting != firstBatch)
                        request = requestFactory.apply(collecting);
                    source = request.acquire();
                }
                var outcome = source == null ? null : source.poll();
                if (outcome == null)
                    return;
                if (outcome == PreviewResult.Discarded.INSTANCE) {
                    discarded = true;
                    loading = false;
                    return;
                }
                if (outcome instanceof PreviewResult.Absent missing) {
                    loading = false;
                    absent = missing;
                } else if (outcome instanceof PreviewResult.Data data) {
                    input = data.image();
                } else {
                    throw new IllegalStateException("Image operation returned no result");
                }
            } catch (RuntimeException error) {
                failed(error);
            }
        }

        private ImageRequest effectiveRequest() {
            if (input == null)
                return request;
            return new ImageRequest(ignored -> request.identity(input), request::allowed,
                ignored -> request.current(input), () -> source);
        }

        /** Returns a borrowed live host texture or null; does not start work or extend the slot's lifetime. */
        public @Nullable TextureHolder texture() {
            if (closed || use == null || !request.current(input))
                return null;
            var texture = use.texture();
            if (texture != null && !displayed) {
                displayed = true;
                request.displayed();
            }
            return texture;
        }

        /** Observes eligibility without delivering the image or recording usage. */
        public boolean ready() {
            return !closed && use != null && request.current(input) && use.texture() != null;
        }

        public boolean loading() {
            return !closed && loading;
        }

        public boolean absent() {
            return !closed && absent != null && request.allowed() && absent.current().getAsBoolean();
        }

        public @Nullable Throwable failure() {
            return closed ? null : failure;
        }

        public @Nullable ImageIdentity identity() {
            return request == null ? null : request.identity(input);
        }

        public boolean cpuReady() {
            return !closed && use == null && failure == null && input != null && request.current(input);
        }

        /**
         * Claims at most one preparation for this content identity. A null result means no claim was obtained; it is
         * not proof of absence. The caller owns a returned claim and must execute or close it.
         */
        public @Nullable ResidentImages.Preparation claimPreparation() {
            try {
                return accepting.getAsBoolean() && cpuReady() ? owner.claim(request, input) : null;
            } catch (RuntimeException failure) {
                failed(failure);
                return null;
            }
        }

        /**
         * Consumes this slot's prepared result on the render owner, including closed-page rejection. Publication
         * failure is recorded and propagated; the caller must not retry a consumed result.
         */
        public void publish(ResidentImages.Prepared image) {
            if (closed) {
                image.close();
                return;
            }
            try {
                owner.publish(image);
                if (closed)
                    return;
                use = owner.lookup(effectiveRequest());
                if (use != null)
                    loading = false;
            } catch (RuntimeException | Error error) {
                if (!closed)
                    failed(error);
                throw error;
            }
        }

        public void failed(Throwable error) {
            while (error instanceof CompletionException && error.getCause() != null)
                error = error.getCause();
            failure = error;
            loading = false;
        }

        /** Restores this slot's display use while the page still accepts it. */
        public void reopen() {
            if (PageImages.this.closed || !accepting.getAsBoolean())
                throw new IllegalStateException("Page no longer accepts image uses");
            if (closed) {
                closed = false;
                if (discarded || (absent != null && !absent.current().getAsBoolean())) {
                    source = null;
                    absent = null;
                    discarded = false;
                }
                loading = failure == null && absent == null;
            }
        }

        public void close() {
            closed = true;
            loading = false;
            if (use != null)
                use.close();
            use = null;
            displayed = false;
            if (PageImages.this.closed) {
                input = null;
                request = null;
                source = null;
                requestFactory = null;
            }
        }
    }
}
