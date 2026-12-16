package com.elfmcys.ysm.model.resource.client.asset;

import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TextureTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.buffer.SharedBuffer;

import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.storage.PreviewStorage;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.format.schema.file.AssetFileConstant;
import com.elfmcys.ysm.format.schema.file.ChunkDataSource;
import com.elfmcys.ysm.format.schema.file.FileImageSource;
import com.elfmcys.ysm.format.schema.model.ModelFileConstant;
import com.elfmcys.ysm.model.session.client.ClientCatalogProjection;
import com.elfmcys.ysm.model.session.client.ClientCatalogSnapshot;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.catalog.source.ModelCatalogSources;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelPackDescriptor;
import com.elfmcys.ysm.model.domain.ModelRepresentation;
import com.elfmcys.ysm.model.resource.RuntimeContentStore;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelContent;
import com.elfmcys.ysm.model.resource.client.remote.RemotePresentationFetcher;
import com.elfmcys.ysm.model.storage.ModelHashing;
import com.elfmcys.ysm.model.storage.PreviewStore;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.natives.image.ImageSource;
import com.elfmcys.ysm.natives.image.ImageInput;
import com.elfmcys.ysm.model.storage.PreviewPixels;
import com.elfmcys.ysm.model.resource.client.preview.ClientPreviewGenerator;

import com.elfmcys.ysm.proto.mixel.common.ImageProto;

import java.io.IOException;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/** Catalog-bound image access for local and active remote sessions. */
public final class ClientAssetRepository {
    private final ClientCatalogProjection catalogs;
    private final ResidentImages images = new ResidentImages();
    private final Supplier<RemotePresentationFetcher> presentations;
    private final Function<ModelContent, ModelContent> exactContent;
    private final PreviewStorage previewStore;
    private final Executor workers;
    private final Function<ModelContent, CompletableFuture<ImageInput>> localPreview;
    private final Function<ModelContent, CompletableFuture<Optional<ImageInput>>> remotePreview;
    private final Supplier<ClientModelSession> sessions;
    private final BiFunction<ModelContent, UniBuffer, CompletableFuture<ImageInput>> remoteReply;

    public ClientAssetRepository(ClientCatalogProjection catalogs) {
        this(catalogs, () -> null, Function.identity(), null, Runnable::run, ClientAssetRepository::missingLocalPreview,
            ClientAssetRepository::missingRemotePreview);
    }

    public ClientAssetRepository(ClientCatalogProjection catalogs, RuntimeContentStore contentStore) {
        this(catalogs, () -> null, Objects.requireNonNull(contentStore, "contentStore")::exact, null, Runnable::run,
            ClientAssetRepository::missingLocalPreview, ClientAssetRepository::missingRemotePreview);
    }

    public ClientAssetRepository(ClientCatalogProjection catalogs, RuntimeContentStore contentStore,
        PreviewStorage previewStore, Executor workers) {
        this(catalogs, () -> null, Objects.requireNonNull(contentStore, "contentStore")::exact,
            Objects.requireNonNull(previewStore, "previewStore"), Objects.requireNonNull(workers, "workers"),
            ClientAssetRepository::missingLocalPreview, ClientAssetRepository::missingRemotePreview);
    }

    public ClientAssetRepository(ClientCatalogProjection catalogs, RuntimeContentStore contentStore,
        PreviewStorage previewStore, Executor workers,
        Function<ModelContent, CompletableFuture<ImageInput>> localPreview,
        Function<ModelContent, CompletableFuture<Optional<ImageInput>>> remotePreview) {
        this(catalogs, () -> null, Objects.requireNonNull(contentStore, "contentStore")::exact,
            Objects.requireNonNull(previewStore, "previewStore"), Objects.requireNonNull(workers, "workers"),
            Objects.requireNonNull(localPreview, "localPreview"),
            Objects.requireNonNull(remotePreview, "remotePreview"));
    }

    public ClientAssetRepository(ClientCatalogProjection catalogs, RuntimeContentStore contentStore,
        PreviewStorage previewStore, Executor workers,
        Function<ModelContent, CompletableFuture<ImageInput>> localPreview,
        Function<ModelContent, CompletableFuture<Optional<ImageInput>>> remotePreview,
        BiFunction<ModelContent, UniBuffer, CompletableFuture<ImageInput>> remoteReply) {
        this(catalogs, () -> null, Objects.requireNonNull(contentStore, "contentStore")::exact, previewStore, workers,
            localPreview, remotePreview, () -> null, Objects.requireNonNull(remoteReply, "remoteReply"));
    }

    private static void release(ImageInput image) {
        if (image != null)
            image.close();
    }

    private static void release(PreviewResult outcome) {
        if (outcome instanceof PreviewResult.Data data)
            release(data.image());
    }

    ClientAssetRepository(ClientCatalogProjection catalogs, RemotePresentationFetcher presentations) {
        this(catalogs, () -> presentations, Function.identity(), null, Runnable::run,
            ClientAssetRepository::missingLocalPreview, ClientAssetRepository::missingRemotePreview);
    }

    ClientAssetRepository(ClientCatalogProjection catalogs, RemotePresentationFetcher presentations,
        Function<ModelContent, ModelContent> exactContent) {
        this(catalogs, () -> presentations, exactContent, null, Runnable::run,
            ClientAssetRepository::missingLocalPreview, ClientAssetRepository::missingRemotePreview);
    }

    ClientAssetRepository(ClientCatalogProjection catalogs, RemotePresentationFetcher presentations,
        Function<ModelContent, ModelContent> exactContent, PreviewStorage previewStore, Executor workers) {
        this(catalogs, () -> presentations, exactContent, previewStore, workers,
            ClientAssetRepository::missingLocalPreview, ClientAssetRepository::missingRemotePreview);
    }

    ClientAssetRepository(ClientCatalogProjection catalogs, Supplier<RemotePresentationFetcher> presentations,
        Function<ModelContent, ModelContent> exactContent, PreviewStorage previewStore, Executor workers,
        Function<ModelContent, CompletableFuture<ImageInput>> localPreview,
        Function<ModelContent, CompletableFuture<Optional<ImageInput>>> remotePreview) {
        this(catalogs, presentations, exactContent, previewStore, workers, localPreview, remotePreview, () -> null);
    }

    ClientAssetRepository(ClientCatalogProjection catalogs, Supplier<RemotePresentationFetcher> presentations,
        Function<ModelContent, ModelContent> exactContent, PreviewStorage previewStore, Executor workers,
        Function<ModelContent, CompletableFuture<ImageInput>> localPreview,
        Function<ModelContent, CompletableFuture<Optional<ImageInput>>> remotePreview,
        Supplier<ClientModelSession> sessions) {
        this(catalogs, presentations, exactContent, previewStore, workers, localPreview, remotePreview, sessions, null);
    }

    ClientAssetRepository(ClientCatalogProjection catalogs, Supplier<RemotePresentationFetcher> presentations,
        Function<ModelContent, ModelContent> exactContent, PreviewStorage previewStore, Executor workers,
        Function<ModelContent, CompletableFuture<ImageInput>> localPreview,
        Function<ModelContent, CompletableFuture<Optional<ImageInput>>> remotePreview,
        Supplier<ClientModelSession> sessions,
        BiFunction<ModelContent, UniBuffer, CompletableFuture<ImageInput>> remoteReply) {
        this.remoteReply = remoteReply;
        this.catalogs = Objects.requireNonNull(catalogs, "catalogs");
        this.presentations = Objects.requireNonNull(presentations, "presentations");
        this.exactContent = Objects.requireNonNull(exactContent, "exactContent");
        this.previewStore = previewStore;
        this.workers = Objects.requireNonNull(workers, "workers");
        this.localPreview = Objects.requireNonNull(localPreview, "localPreview");
        this.remotePreview = Objects.requireNonNull(remotePreview, "remotePreview");
        this.sessions = Objects.requireNonNull(sessions, "sessions");
    }

    public Batch openBatch() {
        var session = sessions.get();
        return openBatch(session, presentations.get(), () -> sessions.get() == session);
    }

    public Batch openBatch(ClientModelSession session, RemotePresentationFetcher fetcher,
        java.util.function.BooleanSupplier currentSession) {
        return new Batch(catalogs.snapshot(), session, fetcher, currentSession);
    }

    private static CompletableFuture<ImageInput> missingLocalPreview(ModelContent ignored) {
        return CompletableFuture.failedFuture(new IOException("Client preview generator is unavailable"));
    }

    private static CompletableFuture<Optional<ImageInput>> missingRemotePreview(ModelContent ignored) {
        return CompletableFuture.completedFuture(Optional.empty());
    }

    private static CompletableFuture<ImageSource> contentPresentation(BooleanSupplier cancelled, ModelContent content,
        ModelAssetSelector selector) {
        try {
            return CompletableFuture
                .completedFuture(imageSource(cancelled, content.representation(), content.chunks(), selector));
        } catch (AssetLoadException failure) {
            TextureTrace.decodeFailed(ResourceTrace.current(), ImageIdentity.describe(content.sourcePath(), selector),
                failure);
            return CompletableFuture.failedFuture(failure);
        } catch (IOException | RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    private static ImageSource imageSource(BooleanSupplier cancelled, ModelRepresentation representation,
        ChunkDataSource chunks, ModelAssetSelector selector) throws IOException {
        var view = representation.view();
        if (selector instanceof ModelAssetSelector.ModelPreview) {
            var source = view.thumbnailSource(cancelled, chunks);
            if (source == null) {
                throw new IOException("Model contains no preview image");
            }
            return source;
        }
        if (!(selector instanceof ModelAssetSelector.ModelPresentation presentation)) {
            throw new IOException("Selector does not identify a model image");
        }
        var info = view.getManifest().info();
        return switch (presentation.asset()) {
            case MODEL_ICON -> {
                var source = view.iconSource(cancelled, chunks);
                if (source == null) {
                    throw new IOException("Model contains no icon");
                }
                yield source;
            }
            case AUTHOR_AVATAR -> {
                var metadata = info.metadataUnsafe();
                if (metadata == null || metadata.authors().isEmpty()
                    || presentation.index() >= metadata.authors().size()
                    || !metadata.authors().get(presentation.index()).hasAvatar()) {
                    throw new IOException("Model contains no requested author avatar");
                }
                yield view.getFileView().imageBlobSource(cancelled, chunks,
                    metadata.authors().get(presentation.index()).avatarUnsafe());
            }
            case GUI_FOREGROUND -> {
                var settings = info.settings();
                if (!settings.hasGuiForeground()) {
                    throw new IOException("Model contains no GUI foreground");
                }
                yield view.getFileView().imageBlobSource(cancelled, chunks, settings.guiForegroundUnsafe());
            }
            case GUI_BACKGROUND -> {
                var settings = info.settings();
                if (!settings.hasGuiBackground()) {
                    throw new IOException("Model contains no GUI background");
                }
                yield view.getFileView().imageBlobSource(cancelled, chunks, settings.guiBackgroundUnsafe());
            }
        };
    }

    private static CompletableFuture<ImageSource> localPackCover(ModelPackDescriptor pack) {
        try {
            var location = com.elfmcys.ysm.model.domain.CatalogLocation.directory(pack.hierarchy());
            var root = ModelCatalogSources.sources().stream().filter(value -> value.publicRoot() == location.root())
                .findFirst().orElseThrow(() -> new IOException("Pack root is unavailable"));
            var rootPath = root.path().toAbsolutePath().normalize();
            var file = rootPath.resolve(location.entry()).resolve("ysm-pack.png").normalize();
            if (!file.startsWith(rootPath)) {
                throw new IOException("Pack cover is unavailable");
            }
            return CompletableFuture
                .completedFuture(new FileImageSource(file, pack.coverSize(), pack.coverHash(), pack.coverFormat()));
        } catch (IOException | RuntimeException failure) {
            return CompletableFuture.failedFuture(failure);
        }
    }

    // rootKind is endpoint-local provenance and may differ for identical published content.
    static boolean samePackCoverContent(ModelPackDescriptor candidate, ModelPackDescriptor requested) {
        return candidate.hierarchy().equals(requested.hierarchy())
            && Objects.equals(candidate.coverHash(), requested.coverHash())
            && candidate.coverSize() == requested.coverSize()
            && candidate.coverFormat().equalsIgnoreCase(requested.coverFormat());
    }

    public final class Batch implements AutoCloseable {
        private final ClientCatalogSnapshot snapshot;
        private final java.util.Map<ModelId, ClientModelSession.MemberIncarnation> imageMembers;
        private final RemotePresentationFetcher fetcher;
        private final ClientModelSession session;
        private final TraceContext trace;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final ArrayList<PendingAsset> assets = new ArrayList<>();
        private CompletableFuture<Void> transfer;
        private boolean submitted;
        private int probes;
        private final java.util.concurrent.ConcurrentLinkedQueue<Runnable> completions =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

        private final java.util.function.BooleanSupplier currentSession;

        private Batch(ClientCatalogSnapshot snapshot, ClientModelSession session, RemotePresentationFetcher fetcher,
            java.util.function.BooleanSupplier currentSession) {
            this(snapshot, session, fetcher, currentSession, new java.util.HashMap<>(), ClientTrace.context());
            snapshot.catalog().byModelId().keySet().forEach(id -> imageMembers.put(id, catalogs.member(id)));
        }

        private Batch(ClientCatalogSnapshot snapshot, ClientModelSession session, RemotePresentationFetcher fetcher,
            BooleanSupplier currentSession, java.util.Map<ModelId, ClientModelSession.MemberIncarnation> imageMembers,
            TraceContext trace) {
            this.imageMembers = imageMembers;
            this.currentSession = currentSession;
            this.session = session;
            this.fetcher = fetcher;
            this.snapshot = snapshot;
            this.trace = trace;
        }

        Batch next() {
            if (closed.get())
                throw new IllegalStateException("Page batch is closed");
            return new Batch(snapshot, session, fetcher, currentSession, imageMembers, trace);
        }

        public ResidentImages images() {
            return images;
        }

        public ImageRequest imageRequest(ModelId modelId, ModelAssetSelector selector) {
            var entry =
                snapshot.find(modelId).orElseThrow(() -> new IllegalArgumentException("Unknown model id: " + modelId));
            var content = entry.content();
            var modelPath = entry.displayPath();
            var member = imageMembers.get(modelId);
            Runnable onDisplay = content instanceof RemoteModelContent remote ? remote::recordDelivery : () -> {
            };
            BooleanSupplier allowed = modelUse(content);
            var preview = selector instanceof ModelAssetSelector.ModelPreview;
            Supplier<ImageRequest.Load> acquire = () -> {
                checkRegistrationOpen();
                return registerModel(content, selector, preview);
            };
            try (var binding = StorageTrace.use(trace)) {
                var chunk = presentationChunk(content, selector);
                if (chunk != null) {
                    Object proof = chunk.hash() == null ? content.representation().identity()
                        : java.util.HexFormat.of().formatHex(chunk.hash());
                    var image = presentationImage(content, selector);
                    var interpretation =
                        image == null ? List.of() : List.of(image.format(), image.width(), image.height());
                    var identity = ImageIdentity.model(modelPath, modelId, selector, proof, interpretation,
                        chunk.encoding(), chunk.size(), chunk.decodeSize(), chunk.flags());
                    return new ImageRequest(ignored -> identity, allowed, ignored -> true, acquire, onDisplay);
                }
                if (!preview) {
                    var identity = ImageIdentity.model(modelPath, member, selector);
                    return new ImageRequest(ignored -> identity, allowed, ignored -> true, acquire, onDisplay);
                }
                var store = previewStore == null ? null : previewStore.forBinding(content.storageBinding());
                var container = content.representation().containerId();
                Object version = store == null ? member : store.observe(container);
                var reload = catalogs.previewReload();
                Function<ImageInput, Object> imageVersion =
                    source -> source instanceof PreviewStore.EncodedPreview data && data.version() != null
                        ? data.version() : version;
                Function<ImageInput, ImageIdentity> identity = source -> ImageIdentity.model(modelPath, modelId,
                    selector, container, imageVersion.apply(source), reload);
                return new ImageRequest(identity, allowed, source -> catalogs.previewReload() == reload
                    && (store == null || store.current(container, (PreviewStore.Version)imageVersion.apply(source))),
                    acquire, onDisplay);
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
        }

        private BooleanSupplier modelUse(ModelContent content) {
            var id = content.modelId();
            var incarnation = imageMembers.get(id);
            return () -> !closed.get() && currentSession.getAsBoolean() && incarnation != null && incarnation.current()
                && catalogs.snapshot().find(id).map(entry -> entry.content() == content).orElse(false);
        }

        public ImageRequest coverRequest(ModelPackDescriptor pack) {
            var identity = new ImageIdentity(pack.hierarchy(), pack.coverHash() == null ? pack : pack.coverHash(),
                pack.coverFormat().toUpperCase(java.util.Locale.ROOT), pack.coverSize());
            return new ImageRequest(ignored -> identity,
                () -> !closed.get() && currentSession.getAsBoolean()
                    && catalogs.snapshot().packs().stream().anyMatch(value -> samePackCoverContent(value, pack)),
                ignored -> true, () -> cover(pack));
        }

        private ImageRequest.Load cover(ModelPackDescriptor pack) {
            checkRegistrationOpen();
            if (pack.coverHash() == null)
                return registerEager(
                    () -> CompletableFuture.failedFuture(new IOException("Model pack contains no cover")));
            var local = catalogs.localState().packs().stream().filter(value -> samePackCoverContent(value, pack))
                .findFirst().orElse(null);
            if (local != null)
                return registerEager(() -> localPackCover(local));
            var slot = assets.size();
            var member = new RemotePresentationFetcher.PackCover(slot, pack);
            return register(member, null, null);
        }

        public synchronized void submit() {
            checkRegistrationOpen();
            submitted = true;
            if (probes == 0)
                beginTransfer();
        }

        /** Consumes leaf completions on the page owner, before the next frame is forked. */
        public void advance() {
            advance(32);
        }

        int advance(int budget) {
            for (int count = 0; count < budget; count++) {
                var completion = completions.poll();
                if (completion == null)
                    return count;
                completion.run();
            }
            return budget;
        }

        private <T> void watch(CompletableFuture<T> leaf, java.util.function.BiConsumer<T, Throwable> adopt,
            java.util.function.Consumer<T> discard) {
            leaf.whenComplete((value, failure) -> {
                if (closed.get()) {
                    discard.accept(value);
                    return;
                }
                Runnable completion = () -> {
                    if (closed.get())
                        discard.accept(value);
                    else
                        adopt.accept(value, failure);
                };
                completions.add(completion);
                // Close may have drained the queue before the producer published its leaf.
                if (closed.get() && completions.remove(completion))
                    discard.accept(value);
            });
        }

        private int dispatchCursor;
        private final ArrayList<RemotePresentationFetcher.Member> remoteMembers = new ArrayList<>();
        private final IdentityHashMap<RemotePresentationFetcher.Member, PendingAsset> dispatched =
            new IdentityHashMap<>();

        private void beginTransfer() {
            if (!closed.get() && !assets.isEmpty())
                completions.add(this::collectForTransfer);
        }

        private void collectForTransfer() {
            if (closed.get())
                return;
            var asset = assets.get(dispatchCursor++);
            if (!asset.started && asset.member != null) {
                if (asset.current.getAsBoolean()) {
                    if (asset.previewPayload == null || preparePreviewRequest(asset)) {
                        remoteMembers.add(asset.member);
                        dispatched.put(asset.member, asset);
                    }
                } else {
                    asset.started = true;
                    asset.finish(PreviewResult.Discarded.INSTANCE, null);
                }
            }
            if (dispatchCursor < assets.size()) {
                completions.add(this::collectForTransfer);
            } else if (!remoteMembers.isEmpty()) {
                try {
                    transfer = Objects.requireNonNull(fetcher.fetch(List.copyOf(remoteMembers), this::receive),
                        "Presentation fetch returned no terminal owner");
                    watch(transfer, (ignored, failure) -> finishTransfer(failure), ignored -> {
                    });
                } catch (RuntimeException failure) {
                    finishTransfer(failure);
                }
            }
        }

        private boolean preparePreviewRequest(PendingAsset asset) {
            var payload = asset.previewPayload;
            var revision = session == null ? null : session.observePreview(payload.identity).orElse(null);
            if (revision == null) {
                asset.started = true;
                asset.finish(PreviewResult.Discarded.INSTANCE, null);
                return false;
            }
            asset.previewRevision = revision;
            if (!payload.embedded && session.previewAbsent(payload.identity)) {
                asset.started = true;
                publishAbsent(asset, false);
                return false;
            }
            return true;
        }

        private void receive(RemotePresentationFetcher.Member member, RemotePresentationFetcher.Outcome outcome)
            throws IOException {
            if (closed.get())
                return;
            var asset = dispatched.get(member);
            if (asset == null || asset.received != null)
                throw new IOException("Unknown or duplicate presentation member");
            if (outcome == RemotePresentationFetcher.Absent.INSTANCE
                && (asset.previewPayload == null || asset.previewPayload.embedded))
                throw AssetLoadException.content("Only standalone previews can be absent");
            asset.received = Objects.requireNonNull(outcome);
        }

        private void checkRegistrationOpen() {
            if (submitted || closed.get()) {
                throw new IllegalStateException("Asset batch is already submitted or cancelled");
            }
        }

        private boolean cancelled() {
            return closed.get();
        }

        private ImageRequest.Load registerModel(ModelContent content, ModelAssetSelector selector, boolean preview) {
            var use = modelUse(content);
            if (!use.getAsBoolean())
                return () -> PreviewResult.Discarded.INSTANCE;
            ImageRequest.Load result;
            try (var ignored = StorageTrace.use(trace)) {
                result = registerContent(content, selector, preview);
            }
            assets.get(assets.size() - 1).current = use;
            return result;
        }

        private ImageRequest.Load registerContent(ModelContent content, ModelAssetSelector selector, boolean preview) {
            var readable = exactContent.apply(content);
            if (preview) {
                if (content instanceof RemoteModelContent) {
                    return registerRemotePreview(content, readable);
                }
                return registerEager(() -> resolveLocalPreview(readable));
            }
            if (!(content instanceof RemoteModelContent remote)) {
                return registerEager(() -> contentPresentation(this::cancelled, readable, selector));
            }
            try {
                var chunk = presentationChunk(content, selector);
                if (chunk == null)
                    return registerEager(() -> CompletableFuture
                        .failedFuture(new IOException("Model contains no requested presentation")));
                var member =
                    new RemotePresentationFetcher.Icon(assets.size(), remote.representation().identity(), chunk);
                var pending = register(member, new RemoteBacking(remote, chunk, selector), null);
                probes++;
                var leaf = readImage(() -> {
                    try {
                        var cached = remote.cachedImage(chunk).orElse(null);
                        return cached == null ? null
                            : imageSource(this::cancelled, cached.representation(), cached.chunks(), selector);
                    } catch (IOException | RuntimeException | Error failure) {
                        TextureTrace.decodeFailed(trace, ImageIdentity.describe(readable.sourcePath(), selector),
                            failure);
                        throw failure;
                    }
                });
                pending.preparation = leaf;
                watch(leaf, (source, failure) -> finishProbe(pending, source, failure), ClientAssetRepository::release);
                return pending;
            } catch (IOException | RuntimeException failure) {
                return registerEager(() -> CompletableFuture.failedFuture(failure));
            }
        }

        private CompletableFuture<ImageInput> resolveLocalPreview(ModelContent content) {
            try {
                return Objects.requireNonNull(localPreview.apply(content),
                    "Local preview resolver returned no operation");
            } catch (RuntimeException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }

        private CompletableFuture<Optional<ImageInput>> probeRemotePreview(ModelContent content) {
            try {
                return Objects.requireNonNull(remotePreview.apply(content),
                    "Remote preview probe returned no operation");
            } catch (RuntimeException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }

        private ImageRequest.Load registerRemotePreview(ModelContent requested, ModelContent readable) {
            var identity = requested.representation().identity();
            var embedded = requested.modelFile().thumbnailChunk() != null;
            var payload = new PreviewPayload(identity, embedded, requested);
            var member = new RemotePresentationFetcher.Preview(assets.size(), identity);
            var pending = register(member, null, payload);
            var probe = probeRemotePreview(readable);
            pending.preparation = probe;
            probes++;
            watch(probe,
                (source, failure) -> finishProbe(pending, source == null ? null : source.orElse(null), failure),
                source -> {
                    if (source != null)
                        source.ifPresent(ClientAssetRepository::release);
                });
            return pending;
        }

        private void finishProbe(PendingAsset pending, ImageInput source, Throwable failure) {
            probes--;
            if (failure != null || source != null) {
                pending.started = true;
                publish(pending, new Resolved(source == null ? null : new PreviewResult.Data(source), failure));
            }
            if (submitted && probes == 0)
                beginTransfer();
        }

        private void publishAbsent(PendingAsset asset, boolean observed) {
            var revision = asset.previewRevision;
            BooleanSupplier current = revision::current;
            if (observed)
                session.submitPreviewAbsent(revision);
            publish(asset, new Resolved(new PreviewResult.Absent(current), null, current));
        }

        private void decodeRemotePreview(PendingAsset asset, SharedBuffer bytes) {
            var payload = asset.previewPayload;
            CompletableFuture<ImageInput> decoded;
            try (var ignored = StorageTrace.use(trace)) {
                if (remoteReply != null) {
                    decoded = remoteReply.apply(payload.content, bytes);
                } else {
                    decoded = readImage(() -> ClientPreviewGenerator.decodeReply(payload.content, bytes, previewStore,
                        new PreviewPixels.Owner()));
                }
            } catch (Throwable failure) {
                asset.finish(null, failure);
                return;
            }
            asset.preparation = decoded;
            watch(decoded, (image, error) -> {
                var failure = error instanceof CompletionException ? error.getCause() : error;
                if (!payload.embedded && failure instanceof AssetLoadException invalid
                    && invalid.getCause() instanceof Image.MediaRejection) {
                    publishAbsent(asset, true);
                } else {
                    publish(asset, new Resolved(image == null ? null : new PreviewResult.Data(image), failure,
                        asset.previewRevision.member()::current));
                }
            }, ClientAssetRepository::release);
        }

        private ImageRequest.Load registerEager(Supplier<CompletableFuture<? extends ImageInput>> loader) {
            var asset = register(null, null, null);
            asset.started = true;
            try {
                var leaf = loader.get();
                asset.preparation = leaf;
                watch(leaf,
                    (source,
                        failure) -> publish(asset, new Resolved(
                            source == null ? PreviewResult.Absent.INSTANCE : new PreviewResult.Data(source), failure)),
                    ClientAssetRepository::release);
            } catch (RuntimeException failure) {
                asset.finish(null, failure);
            }
            return asset;
        }

        private PendingAsset register(RemotePresentationFetcher.Member member, RemoteBacking backing,
            PreviewPayload payload) {
            var pending = new PendingAsset(member, backing, payload);
            assets.add(pending);
            return pending;
        }

        private int publishCursor;
        private Throwable transferFailure;

        private void publish() {
            if (publishCursor < assets.size())
                completions.add(this::publishNext);
        }

        private void publishNext() {
            if (closed.get())
                return;
            var asset = assets.get(publishCursor++);
            if (!asset.started) {
                asset.started = true;
                var received = asset.received;
                asset.received = null;
                if (transferFailure != null) {
                    asset.finish(null, transferFailure);
                } else if (!asset.current.getAsBoolean()) {
                    asset.finish(PreviewResult.Discarded.INSTANCE, null);
                } else if (received == RemotePresentationFetcher.Absent.INSTANCE) {
                    publishAbsent(asset, true);
                } else if (received instanceof RemotePresentationFetcher.Data data) {
                    if (asset.previewPayload != null) {
                        decodeRemotePreview(asset, data.bytes());
                    } else {
                        var leaf = readImage(() -> {
                            var backing = asset.backing;
                            try {
                                if (backing == null)
                                    return remotePackCover(((RemotePresentationFetcher.PackCover)asset.member).pack(),
                                        data.bytes());
                                var chunks = backing.content.acceptImage(backing.chunk, data.bytes());
                                return imageSource(this::cancelled, backing.content.representation(), chunks,
                                    backing.selector);
                            } catch (IOException | RuntimeException | Error failure) {
                                var identity = backing == null
                                    ? ((RemotePresentationFetcher.PackCover)asset.member).pack().hierarchy()
                                    : ImageIdentity.describe(backing.content.sourcePath(), backing.selector);
                                TextureTrace.decodeFailed(trace, identity, failure);
                                throw failure;
                            }
                        });
                        asset.preparation = leaf;
                        watch(leaf,
                            (image, failure) -> publish(asset,
                                new Resolved(image == null ? null : new PreviewResult.Data(image), failure)),
                            ClientAssetRepository::release);
                    }
                } else {
                    asset.finish(null, new IOException("Remote presentation resource is unavailable"));
                }
            }
            publish();
        }

        private void publish(PendingAsset asset, Resolved resolved) {
            if (closed.get() || !currentSession.getAsBoolean() || !asset.current.getAsBoolean()
                || !resolved.current.getAsBoolean()) {
                release(resolved.outcome);
                asset.finish(PreviewResult.Discarded.INSTANCE, null);
            } else if (resolved.failure == null) {
                if (!asset.finish(resolved.outcome, null))
                    release(resolved.outcome);
            } else {
                asset.finish(null, resolved.failure);
            }
        }

        private void finishTransfer(Throwable failure) {
            transferFailure = failure;
            publish();
        }

        private <T extends ImageInput> CompletableFuture<T> readImage(java.util.concurrent.Callable<T> reader) {
            var leaf = new CompletableFuture<T>();
            try {
                workers.execute(() -> {
                    if (leaf.isCancelled())
                        return;
                    try (var ignored = StorageTrace.use(trace)) {
                        var image = reader.call();
                        if (!leaf.complete(image))
                            release(image);
                    } catch (Throwable failure) {
                        leaf.completeExceptionally(failure);
                    }
                });
            } catch (RuntimeException failure) {
                leaf.completeExceptionally(failure);
            }
            return leaf;
        }

        @Override
        public synchronized void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            Throwable failure = null;
            if (transfer != null)
                failure = cleanup(failure, () -> transfer.cancel(false));
            for (var asset : assets) {
                if (asset.preparation != null)
                    failure = cleanup(failure, () -> asset.preparation.cancel(false));
                failure = cleanup(failure, () -> release(asset.outcome));
                asset.received = null;
                asset.outcome = PreviewResult.Discarded.INSTANCE;
                asset.failure = null;
            }
            assets.clear();
            for (Runnable completion; (completion = completions.poll()) != null;)
                failure = cleanup(failure, completion);
            if (failure instanceof Error error)
                throw error;
            if (failure instanceof RuntimeException error)
                throw error;
        }

        private final class PendingAsset implements ImageRequest.Load {
            private final RemotePresentationFetcher.Member member;
            private final RemoteBacking backing;
            private final PreviewPayload previewPayload;
            private ClientModelSession.PreviewRevision previewRevision;
            private PreviewResult outcome;
            private Throwable failure;

            @Override
            public PreviewResult poll() {
                if (failure != null)
                    throw new CompletionException(failure);
                return outcome;
            }

            private boolean finished() {
                return outcome != null || failure != null;
            }

            private boolean finish(PreviewResult outcome, Throwable failure) {
                if (finished())
                    return false;
                this.outcome = outcome;
                this.failure = failure;
                return true;
            }

            private CompletableFuture<?> preparation;
            private volatile RemotePresentationFetcher.Outcome received;
            private boolean started;
            private BooleanSupplier current = () -> true;

            private PendingAsset(RemotePresentationFetcher.Member member, RemoteBacking backing,
                PreviewPayload previewPayload) {
                this.member = member;
                this.backing = backing;
                this.previewPayload = previewPayload;
            }
        }
    }

    private record PreviewPayload(ModelFileIdentity identity, boolean embedded, ModelContent content) {
    }

    private static Throwable cleanup(Throwable primary, Runnable action) {
        try {
            action.run();
        } catch (Throwable failure) {
            if (primary == null)
                return failure;
            if (primary != failure)
                primary.addSuppressed(failure);
        }
        return primary;
    }

    private static AssetContainerView.ChunkInfo presentationChunk(ModelContent content, ModelAssetSelector selector)
        throws IOException {
        var view = content.representation().view();
        if (selector instanceof ModelAssetSelector.ModelPreview) {
            return view.thumbnailChunk();
        }
        var presentation = (ModelAssetSelector.ModelPresentation)selector;
        if (presentation.asset() == ModelAssetSelector.PresentationAsset.MODEL_ICON) {
            return view.getFileView().getAssetView().getChunkInfo(ModelFileConstant.THUMB_ICON_CHUNK_NAME);
        }
        var image = presentationImage(content, selector);
        return image == null ? null
            : view.getFileView().getAssetView().getChunkInfo(AssetFileConstant.BLOB_CHUNK_PREFIX + image.blobId());
    }

    private static ImageProto presentationImage(ModelContent content, ModelAssetSelector selector) {
        if (!(selector instanceof ModelAssetSelector.ModelPresentation presentation)
            || presentation.asset() == ModelAssetSelector.PresentationAsset.MODEL_ICON)
            return null;
        var info = content.representation().view().getManifest().info();
        ImageProto image;
        if (presentation.asset() == ModelAssetSelector.PresentationAsset.AUTHOR_AVATAR) {
            var metadata = info.metadataUnsafe();
            if (metadata == null || metadata.authors().isEmpty() || presentation.index() >= metadata.authors().size()
                || !metadata.authors().get(presentation.index()).hasAvatar()) {
                return null;
            }
            image = metadata.authors().get(presentation.index()).avatarUnsafe();
        } else if (presentation.asset() == ModelAssetSelector.PresentationAsset.GUI_FOREGROUND) {
            var settings = info.settings();
            if (!settings.hasGuiForeground())
                return null;
            image = settings.guiForegroundUnsafe();
        } else {
            var settings = info.settings();
            if (!settings.hasGuiBackground())
                return null;
            image = settings.guiBackgroundUnsafe();
        }
        return image;
    }

    private static ImageSource remotePackCover(ModelPackDescriptor pack, UniBuffer bytes) throws IOException {
        if (bytes.size() != pack.coverSize())
            throw new IOException("Remote pack cover size mismatch");
        var stored = bytes.shareNative();
        if (!ModelHashing.blake3(stored).equals(pack.coverHash()))
            throw new IOException("Remote pack cover content mismatch");
        try (var image = Image.probe(stored)) {
            if (!image.format().name().equalsIgnoreCase(pack.coverFormat())) {
                throw new IOException("Remote pack cover format mismatch");
            }
        }
        return () -> Image.probe(stored);
    }

    private record RemoteBacking(RemoteModelContent content, AssetContainerView.ChunkInfo chunk,
        ModelAssetSelector selector) {
    }

    private record Resolved(PreviewResult outcome, Throwable failure, BooleanSupplier current) {
        private Resolved(PreviewResult outcome, Throwable failure) {
            this(outcome, failure, () -> true);
        }
    }
}
