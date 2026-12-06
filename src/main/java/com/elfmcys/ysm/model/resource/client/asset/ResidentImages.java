package com.elfmcys.ysm.model.resource.client.asset;

import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.client.texture.CustomTexture;
import com.elfmcys.ysm.client.texture.CustomTextureManager;
import com.elfmcys.ysm.client.texture.TextureHolder;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TextureTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.model.storage.PreviewPixels;
import com.elfmcys.ysm.model.storage.PreviewStore;
import com.elfmcys.ysm.natives.image.ImageInput;
import com.elfmcys.ysm.natives.image.ImageSource;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;

/**
 * Content associations and consumer uses; host retention and physical release stay in the manager.
 *
 * <p>
 * Execution: lookup, claim, publication, and Use access run on the render owner. Synchronization also permits
 * preparation completion from workers; it does not permit host texture work on any thread. A Preparation is
 * single-consumer work and a Prepared result needs an ordered handoff before publication.
 *
 * <p>
 * Seam: implements [independent image use and host
 * retention](docs/architecture/client-presentation/overview.md#页面与资源-owner) without owning
 * model-target textures.
 */
public final class ResidentImages {
    private final Map<ImageIdentity, Entry> residents = new HashMap<>();
    private final Map<ImageIdentity, Preparation> preparing = new HashMap<>();
    private final Host host;
    private final Decoder decoder;

    public ResidentImages() {
        this(new Host() {
            public CustomTexture create(PreviewPixels image, TraceContext trace, ImageIdentity identity) {
                return new CustomTexture(image, trace, identity);
            }

            public TextureHolder register(CustomTexture texture) {
                return CustomTextureManager.register(texture);
            }

            public CustomTextureManager.Registration observe(CustomTexture texture, Runnable invalidated) {
                return CustomTextureManager.observe(texture, invalidated);
            }

            public void release(CustomTexture texture) {
                CustomTextureManager.release(texture);
            }
        });
    }

    ResidentImages(Host host) {
        this(host, source -> new PreviewPixels.Owner().prepare(source));
    }

    ResidentImages(Host host, Decoder decoder) {
        this.host = host;
        this.decoder = decoder;
    }

    /**
     * Returns an independently closeable use only for current authority and a live host registration; returns null on a
     * miss. Does not read, decode, or acquire model content.
     */
    public synchronized Use lookup(ImageRequest request) {
        if (!request.current(null))
            return null;
        var entry = residents.get(request.identity());
        if (entry == null)
            return null;
        if (!entry.registration.live()) {
            invalidate(entry);
            return null;
        }
        if (entry.uses == 0)
            entry.holder = entry.registration.acquire();
        entry.uses++;
        TextureTrace.RESIDENT_REUSED.report(ClientTrace.context(), entry.identity);
        return new Use(entry, request);
    }

    /**
     * Reserves one current identity for CPU preparation, or returns null if stale, resident, or already claimed.
     *
     * <p>
     * Ownership: retains an independent use of an owned input on success. The caller remains responsible for its
     * original input and must close an unused claim; successful prepare transfers cleanup to Prepared.
     */
    public synchronized Preparation claim(ImageRequest request, ImageInput source) {
        if (!request.current(source))
            return null;
        var identity = request.identity(source);
        if (residents.containsKey(identity) || preparing.containsKey(identity))
            return null;
        var owned = source;
        if (source instanceof PreviewStore.EncodedPreview encoded) {
            owned = encoded.acquire();
            encoded.releasePixels();
        } else if (source instanceof PreviewPixels pixels) {
            owned = pixels.acquire();
        }
        var preparation = new Preparation(identity, request, owned, ClientTrace.context());
        preparing.put(identity, preparation);
        return preparation;
    }

    /**
     * Consumes a non-null, unconsumed Prepared result on every path, including rejection and failure. Normal return may
     * discard a stale or duplicate result; it does not create a consumer use. Host registration/upload failures
     * propagate after this result's cleanup.
     */
    public synchronized void publish(Prepared image) {
        Objects.requireNonNull(image);
        if (image.pixels == null)
            throw new IllegalStateException("Prepared image was already consumed");
        try (image) {
            if (!image.request.current(image.content))
                return;
            var identity = image.request.identity(image.content);
            if (residents.containsKey(identity))
                return;
            CustomTexture texture = null;
            boolean registered = false;
            try {
                texture = host.create(image.pixels, image.preparation.trace, identity);
                var holder = host.register(texture);
                registered = true;
                if (texture.failure().isPresent())
                    throw new IllegalStateException("Standalone texture upload failed",
                        texture.failure().orElseThrow());
                var entry = new Entry(identity, texture, holder);
                entry.registration = host.observe(texture, () -> invalidate(entry));
                residents.put(identity, entry);
                texture.report(TextureTrace.PUBLISHED);
                // Publication does not create a consumer. Unclaimed results enter the original retention policy.
                host.release(texture);
            } catch (RuntimeException | Error failure) {
                if (!(failure instanceof CancellationException) && (texture == null || texture.failure().isEmpty()))
                    TextureTrace.Failure.REGISTER.report(image.preparation.trace, identity, failure);
                if (texture != null) {
                    try {
                        if (registered)
                            host.release(texture);
                        else
                            texture.close();
                    } catch (Throwable cleanup) {
                        failure.addSuppressed(cleanup);
                    }
                    if (!registered) {
                        try {
                            texture.releaseId();
                        } catch (Throwable cleanup) {
                            failure.addSuppressed(cleanup);
                        }
                    }
                }
                throw failure;
            }
        }
    }

    private synchronized void invalidate(Entry entry) {
        if (residents.remove(entry.identity, entry))
            entry.texture.report(TextureTrace.RETIRED);
    }

    private synchronized void returned(Preparation preparation) {
        preparing.remove(preparation.identity, preparation);
    }

    /** One consumer's host retention; closing it never closes another consumer's use. */
    public final class Use implements AutoCloseable {
        private final Entry entry;
        private final ImageRequest request;
        private boolean closed;

        private Use(Entry entry, ImageRequest request) {
            this.entry = entry;
            this.request = request;
        }

        /** Returns a borrowed texture or null after use close, authority loss, or registration invalidation. */
        public TextureHolder texture() {
            return !closed && request.allowed() && entry.registration.live() ? entry.holder : null;
        }

        @Override
        public void close() {
            synchronized (ResidentImages.this) {
                if (closed)
                    return;
                closed = true;
                if (--entry.uses == 0) {
                    entry.registration.release();
                    entry.holder = null;
                }
            }
        }
    }

    public final class Preparation implements AutoCloseable {
        private final ImageIdentity identity;
        private final ImageRequest request;
        private final TraceContext trace;
        private ImageInput source;
        private boolean consumed;

        private Preparation(ImageIdentity identity, ImageRequest request, ImageInput source, TraceContext trace) {
            this.identity = identity;
            this.request = request;
            this.source = source;
            this.trace = trace;
        }

        /**
         * Performs synchronous CPU work once on the designated task; does not register a host texture. Normal return
         * transfers the prepared input to the caller, who must publish or close it. Failure releases this claim;
         * closing Preparation after consumption does not close its result.
         *
         * @throws IllegalStateException if this preparation was already executed or closed
         * @throws IOException if image preparation fails
         */
        public Prepared prepare() throws IOException {
            final ImageInput input;
            synchronized (this) {
                if (consumed)
                    throw new IllegalStateException("Image preparation was already consumed");
                consumed = true;
                input = source;
                source = null;
            }
            PreviewPixels pixels = null;
            try (var ignored = StorageTrace.use(trace)) {
                if (input instanceof PreviewPixels existing) {
                    pixels = existing;
                    TextureTrace.PIXELS_REUSED.report(trace, identity);
                } else if (input instanceof PreviewStore.EncodedPreview existing) {
                    pixels = existing.takePixels();
                    if (pixels == null) {
                        existing.preparePixels(new PreviewPixels.Owner());
                        pixels = existing.takePixels();
                        TextureTrace.CACHE_DECODE.report(trace, identity);
                    } else {
                        TextureTrace.PIXELS_REUSED.report(trace, identity);
                    }
                } else {
                    pixels = decoder.prepare((ImageSource)input);
                    TextureTrace.COLD_DECODE.report(trace, identity);
                }
                return new Prepared(this, request, input, pixels);
            } catch (IOException | RuntimeException | Error failure) {
                if (!(failure instanceof CancellationException))
                    TextureTrace.decodeFailed(trace, identity, failure);
                returned(this);
                try {
                    closeInput(input, pixels);
                } catch (Throwable cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        @Override
        public void close() {
            ImageInput closing;
            synchronized (this) {
                if (consumed)
                    return;
                consumed = true;
                closing = source;
                source = null;
            }
            try {
                closing.close();
            } finally {
                returned(this);
            }
        }
    }

    /**
     * One owning CPU result, used exclusively until publish or close consumes it. Closing an unpublished result
     * releases its input and identity reservation; it does not invalidate another resident entry.
     */
    public final class Prepared implements AutoCloseable {
        private final Preparation preparation;
        private final ImageRequest request;
        private final ImageInput content;
        private PreviewPixels pixels;

        private Prepared(Preparation preparation, ImageRequest request, ImageInput content, PreviewPixels pixels) {
            this.preparation = preparation;
            this.request = request;
            this.content = content;
            this.pixels = Objects.requireNonNull(pixels);
        }

        @Override
        public void close() {
            var closing = pixels;
            pixels = null;
            try {
                if (closing != null)
                    closeInput(content, closing);
            } finally {
                returned(preparation);
            }
        }
    }

    private static void closeInput(ImageInput input, PreviewPixels pixels) {
        try (input) {
            if (pixels != null && pixels != input)
                pixels.close();
        }
    }

    private static final class Entry {
        private final ImageIdentity identity;
        private final CustomTexture texture;
        private TextureHolder holder;
        private CustomTextureManager.Registration registration;
        private int uses;

        private Entry(ImageIdentity identity, CustomTexture texture, TextureHolder holder) {
            this.identity = identity;
            this.texture = texture;
            this.holder = holder;
        }
    }

    @FunctionalInterface
    interface Decoder {
        PreviewPixels prepare(ImageSource source) throws IOException;
    }

    interface Host {
        CustomTexture create(PreviewPixels image, TraceContext trace, ImageIdentity identity);

        TextureHolder register(CustomTexture texture);

        CustomTextureManager.Registration observe(CustomTexture texture, Runnable invalidated);

        void release(CustomTexture texture);
    }
}
