package com.elfmcys.ysm.model.resource.client.preview;

import com.elfmcys.ysm.model.resource.client.ModelTextureLimit;

import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TextureTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.model.storage.PreviewStorage;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.RenderTargetIds;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.ClientModelRenderTargetManager;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelContent;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkFetcher;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.schema.file.ChunkImageSource;
import com.elfmcys.ysm.model.storage.PreviewStore;
import com.elfmcys.ysm.model.storage.PreviewPixels;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.buffer.SharedBuffer;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.natives.image.ImageEncoder;
import com.elfmcys.ysm.natives.image.ImageInput;
import com.elfmcys.ysm.util.ScopeGuard;
import com.elfmcys.ysm.util.Closeable;
import com.mojang.blaze3d.platform.NativeImage;
import java.io.IOException;
import java.net.ProtocolException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Client-tick owner for bounded preview and export operations.
 *
 * <p>
 * Failure: admission after close completes the result with CancellationException; a full submission queue completes it
 * with RejectedExecutionException. Stage failures complete the same result exceptionally.
 *
 * <p>
 * Execution: submitters enqueue work; the client owner drives tick and close. Worker completion publishes stage facts.
 * Tick advances available facts without waiting for unfinished workers. Future callbacks can run inline on the thread
 * that completes or cancels the result, including while the owner monitor is held.
 *
 * <p>
 * Ownership: the operation owns its target lease, retained inputs and intermediate results. The resource owner
 * terminates preparation and rejected target candidates after this operation releases its lease. A successfully
 * delivered image transfers to the consumer, which must close it. Cancellation requests cleanup but does not join
 * workers; the service that owns the executors must drain them during shutdown.
 *
 * <p>
 * Seam: implements [preview operation ownership](docs/architecture/asset-pipeline/overview.md#预览取得与生成).
 */
public final class ClientPreviewGenerator implements Closeable {
    private static final int DEFAULT_MAX_ACTIVE = 16;
    private static final int DEFAULT_PENDING_CAPACITY = 32;
    private static final int DEFAULT_ADMISSIONS_PER_TICK = 4;
    private static final AtomicLong NEXT_OPERATION_ID = new AtomicLong();

    private final TargetSource targetSource;
    private java.util.function.BiFunction<ModelContent, RemoteChunkFetcher, TargetUse> managementTargets;
    private TargetSource exportTargets;
    private final HostRenderer hostRenderer;
    private final Encoder encoder;
    private final Executor hostExecutor;
    private final Executor workers;
    private final PreviewStorage previewStore;
    private final ExportPreparer exportPreparer;
    private final int maxActive;
    private final ArrayBlockingQueue<Submission> submissions = new ArrayBlockingQueue<>(DEFAULT_PENDING_CAPACITY);
    private final Map<Long, Operation> active = new LinkedHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final PreviewPixels.Owner pixelOwner = new PreviewPixels.Owner();

    public ClientPreviewGenerator(ClientModelRenderTargetManager targets, PreviewStorage previewStore,
        HostRenderer renderer, Executor hostExecutor, ClientResourceScheduler scheduler) {
        this(content -> new TargetUse(previewRequest(targets, content), targets.acquirePreview(content)), renderer,
            ClientPreviewGenerator::encode, hostExecutor, scheduler.backgroundExecutor(), previewStore,
            PreviewExport::prepare, DEFAULT_MAX_ACTIVE);
        exportTargets =
            content -> new TargetUse(previewRequest(targets, content), targets.acquireDetachedPreview(content, null));
        managementTargets = (content, fetcher) -> new TargetUse(previewRequest(targets, content),
            targets.acquireDetachedPreview(content, fetcher));
    }

    private static ResourceRequest previewRequest(ClientModelRenderTargetManager targets, ModelContent content) {
        return targets.request(content.modelId(), RenderTargetIds.PLAYER, "", ModelResourcePurpose.GUI, null);
    }

    ClientPreviewGenerator(TargetSource targetSource, HostRenderer hostRenderer, Encoder encoder, Executor hostExecutor,
        Executor workers, PreviewStorage previewStore, ExportPreparer exportPreparer, int maxActive) {
        this.targetSource = Objects.requireNonNull(targetSource, "targetSource");
        this.hostRenderer = Objects.requireNonNull(hostRenderer, "hostRenderer");
        this.encoder = Objects.requireNonNull(encoder, "encoder");
        this.hostExecutor = Objects.requireNonNull(hostExecutor, "hostExecutor");
        this.workers = Objects.requireNonNull(workers, "workers");
        this.previewStore = previewStore;
        this.exportPreparer = Objects.requireNonNull(exportPreparer, "exportPreparer");
        if (maxActive <= 0) {
            throw new IllegalArgumentException("Preview operation limits must be positive");
        }
        this.maxActive = maxActive;
    }

    /**
     * @return an existing preview source or a newly generated preview
     */
    public CompletableFuture<ImageInput> resolveLocal(ModelContent content) {
        Objects.requireNonNull(content, "content");
        var output = new CompletableFuture<ImageInput>();
        return submit(new LocalPreviewSubmission(nextId(), content, output, requestTrace()), output);
    }

    /** An empty result allows transport to fetch the preview. Failed reads of embedded previews stay exceptional. */
    public CompletableFuture<Optional<ImageInput>> probeRemote(ModelContent content) {
        Objects.requireNonNull(content, "content");
        var output = new CompletableFuture<Optional<ImageInput>>();
        return submit(new RemotePreviewSubmission(nextId(), content, output, requestTrace()), output);
    }

    public CompletableFuture<PreviewStore.EncodedPreview> resolveEncoded(ModelContent content,
        RemoteChunkFetcher fetcher) {
        Objects.requireNonNull(content, "content");
        var output = new CompletableFuture<PreviewStore.EncodedPreview>();
        return submit(new EncodedPreviewSubmission(nextId(), content, fetcher, output, requestTrace()), output);
    }

    /** Retains the complete reply. The worker interprets it using the content fixed by the request. */
    public CompletableFuture<ImageInput> resolveRemoteReply(ModelContent content, UniBuffer bytes) {
        var output = new CompletableFuture<ImageInput>();
        return submit(new ReplyPreviewSubmission(nextId(), content, bytes.share(), output, requestTrace()), output);
    }

    public CompletableFuture<Path> export(PreviewExport request, TraceContext trace) {
        Objects.requireNonNull(request, "request");
        var output = new CompletableFuture<Path>();
        var submission = new ExportSubmission(nextId(), request, output, Objects.requireNonNull(trace, "trace"));
        return submit(submission, output);
    }

    private static long nextId() {
        return NEXT_OPERATION_ID.incrementAndGet();
    }

    private static TraceContext requestTrace() {
        var current = StorageTrace.current();
        return current == null ? ClientTrace.context() : current;
    }

    private <T> CompletableFuture<T> submit(Submission submission, CompletableFuture<T> output) {
        if (closed.get()) {
            output.completeExceptionally(new CancellationException("Preview operation owner is closed"));
            return output;
        }
        if (!submissions.offer(submission)) {
            output.completeExceptionally(
                new RejectedExecutionException("Preview operation request capacity is exhausted"));
            return output;
        }
        if (closed.get() && submissions.remove(submission)) {
            output.completeExceptionally(new CancellationException("Preview operation owner is closed"));
        }
        output.whenComplete((value, failure) -> {
            if (output.isCancelled())
                cancelSubmission(submission);
        });
        return output;
    }

    private synchronized void cancelSubmission(Submission submission) {
        submissions.remove(submission);
        var operation = active.get(submission.id());
        if (operation != null) {
            finishFailure(operation, new CancellationException("Preview request ended"));
        }
    }

    /** Polls immutable stage facts and performs all operation admission and release. */
    public synchronized void tick() {
        if (closed.get()) {
            return;
        }
        for (var operation : new ArrayList<>(active.values())) {
            if (operation.output().isCancelled()) {
                operation.closeSlot();
                finishFailure(operation, new CancellationException("Preview operation cancelled"));
                continue;
            }
            if (operation.target != null) {
                advanceTarget(operation);
                continue;
            }
            var fact = operation.poll();
            if (fact != null) {
                apply(operation, fact);
            }
        }
        for (var admitted = 0; admitted < DEFAULT_ADMISSIONS_PER_TICK && active.size() < maxActive; admitted++) {
            var submission = submissions.poll();
            if (submission == null) {
                break;
            }
            if (submission.output().isDone()) {
                continue;
            }
            var operation = new Operation(submission);
            active.put(submission.id(), operation);
            start(operation);
        }
    }

    private void start(Operation operation) {
        if (operation.submission instanceof LocalPreviewSubmission local) {
            startProbe(operation, local.content());
        } else if (operation.submission instanceof RemotePreviewSubmission remote) {
            startProbe(operation, remote.content());
        } else if (operation.submission instanceof EncodedPreviewSubmission encoded) {
            startProbe(operation, encoded.content());
        } else if (operation.submission instanceof ReplyPreviewSubmission reply) {
            var slot = operation.begin();
            dispatchWorker(operation, slot,
                () -> new DecodedFact(decodeReply(reply.content(), reply.bytes(), previewStore, pixelOwner), false,
                    null),
                FailureCleanup.NONE);
        } else if (operation.submission instanceof ExportSubmission export) {
            startExportPreparation(operation, export);
        } else {
            finishFailure(operation, new IllegalStateException("Unsupported preview operation submission"));
        }
    }

    private void startProbe(Operation operation, ModelContent content) {
        var slot = operation.begin();
        var display = !(operation.submission instanceof EncodedPreviewSubmission);
        dispatchWorker(operation, slot, () -> probe(content, display, operation.submission.trace()),
            FailureCleanup.NONE);
    }

    private Fact probe(ModelContent content, boolean display, TraceContext trace) throws IOException {
        var view = content.modelFile();
        var chunk = view.thumbnailChunk();
        if (chunk != null) {
            var readable = content;
            if (content instanceof RemoteModelContent remote) {
                try {
                    readable = remote.cachedImage(chunk).orElse(null);
                } catch (IOException | RuntimeException | Error failure) {
                    if (!(failure instanceof CancellationException))
                        ResourceTrace.error(trace, "preview_chunk_lookup", content.sourcePath(), failure);
                    throw failure;
                }
                if (readable == null)
                    return new ProbeFact(null, false);
            }
            try {
                var source = view.thumbnailSource(readable.chunks());
                if (display) {
                    var pixels = pixelOwner.prepare(source);
                    (content instanceof RemoteModelContent ? TextureTrace.CACHE_DECODE : TextureTrace.COLD_DECODE)
                        .report(trace, content.representation().identity());
                    return new DecodedFact(pixels, false, null);
                }
                return new ProbeFact(PreviewStore.pending(source, chunk.size()), false);
            } catch (IOException | RuntimeException | Error failure) {
                TextureTrace.decodeFailed(trace, content.sourcePath() + " / preview", failure);
                throw failure;
            }
        }
        if (previewStore != null) {
            var store = previewStore.forBinding(content.storageBinding());
            var containerId = content.representation().containerId();
            var version = store.observe(containerId);
            var stored = store.readEncoded(containerId);
            if (stored.isPresent()) {
                var bytes = SharedBuffer.adopt(stored.orElseThrow());
                try {
                    return new ProbeFact(
                        PreviewStore.pending(() -> PreviewStore.probeStandalone(bytes), bytes.size()).version(version),
                        true);
                } catch (IOException | RuntimeException | Error failure) {
                    if (!(failure instanceof CancellationException))
                        ResourceTrace.error(trace, "preview_cache_decode", content.sourcePath(), failure);
                    if (!(failure instanceof AssetLoadException invalid)
                        || invalid.reason() != AssetLoadException.Reason.CONTENT)
                        throw failure;
                }
            }
        }
        return new ProbeFact(null, false);
    }

    private void startExportPreparation(Operation operation, ExportSubmission export) {
        var slot = operation.begin();
        dispatchWorker(operation, slot, () -> {
            try {
                return new ExportPreparedFact(exportPreparer.prepare(export.request()), null);
            } catch (Throwable failure) {
                return new ExportPreparedFact(null, failure);
            }
        }, FailureCleanup.NONE);
    }

    /** Checks and decodes a reassembled preview reply using the original request's immutable model content. */
    public static ImageInput decodeReply(ModelContent content, SharedBuffer bytes, PreviewStorage storage,
        PreviewPixels.Owner pixels) throws IOException {
        var trace = requestTrace();
        var identity = content.representation().identity();
        var chunk = content.modelFile().thumbnailChunk();
        ImageInput decoded;
        try {
            if (chunk != null) {
                decoded = pixels.prepare(() -> {
                    try (var opened = ScopeGuard.create(ChunkImageSource.openNamedReply(chunk, bytes))) {
                        requireNetworkDimensions(opened.get().width(), opened.get().height());
                        return opened.release();
                    }
                });
            } else {
                try (var pending = PreviewStore.pending(
                    () -> Image.probe(bytes.shareNative(), ClientPreviewGenerator::requireNetworkDimensions),
                    bytes.size())) {
                    decoded = pending.verify(pixels, true);
                }
            }
            TextureTrace.COLD_DECODE.report(trace, identity);
        } catch (IOException | RuntimeException | Error failure) {
            TextureTrace.decodeFailed(trace, content.sourcePath() + " / preview", failure);
            throw failure;
        }
        if (storage != null && decoded instanceof PreviewStore.EncodedPreview standalone) {
            try (var preview = ScopeGuard.create(standalone)) {
                storage.forBinding(content.storageBinding()).acceptForDisplay(identity.containerId(), preview.get());
                return preview.release();
            }
        }
        return decoded;
    }

    private static void requireNetworkDimensions(long width, long height) throws ProtocolException {
        if (!PreviewStore.hasSupportedDimensions(width, height))
            throw new ProtocolException("Network preview dimensions exceed their bound: " + width + "x" + height);
    }

    private void startDecode(Operation operation, PreviewStore.PendingPreview input, boolean generated,
        boolean standalone) {
        var prepared = operation.export;
        if (operation.submission instanceof ExportSubmission)
            operation.export = null;
        var slot = operation.begin();
        dispatchWorker(operation, slot, () -> {
            PreviewStore.EncodedPreview preview = null;
            var display = operation.submission instanceof LocalPreviewSubmission
                || operation.submission instanceof RemotePreviewSubmission;
            try (input) {
                var content = prepared == null ? operation.content() : prepared.content();
                var cached = standalone || (!generated && content instanceof RemoteModelContent);
                var identity = content.representation().identity();
                try {
                    preview = input.verify(pixelOwner, display);
                    (cached ? TextureTrace.CACHE_DECODE : TextureTrace.COLD_DECODE).report(operation.submission.trace(),
                        identity);
                } catch (IOException | RuntimeException | Error failure) {
                    if (!standalone)
                        TextureTrace.decodeFailed(operation.submission.trace(), content.sourcePath() + " / preview",
                            failure);
                    else if (!(failure instanceof CancellationException))
                        ResourceTrace.error(operation.submission.trace(), "preview_cache_decode", content.sourcePath(),
                            failure);
                    throw failure;
                }
                if (prepared != null) {
                    try (var owned = preview) {
                        return finishExport(prepared, owned);
                    }
                }
                if (generated && operation.submission instanceof LocalPreviewSubmission && previewStore != null) {
                    previewStore.forBinding(operation.content().storageBinding())
                        .accept(operation.content().representation().containerId(), preview);
                }
                return new DecodedFact(preview, generated, null);
            } catch (Throwable failure) {
                if (preview != null)
                    preview.close();
                if (prepared != null)
                    failure = prepared.closeOwned(failure);
                if (standalone && failure instanceof AssetLoadException invalid
                    && invalid.reason() == AssetLoadException.Reason.CONTENT)
                    return new DecodedFact(null, false, null);
                return new DecodedFact(null, generated, failure);
            }
        }, failure -> {
            input.close();
            return prepared == null ? failure : prepared.closeOwned(failure);
        });
    }

    private void startTarget(Operation operation, ModelContent content) {
        try (var ignored = StorageTrace.use(operation.submission.trace())) {
            if (operation.submission instanceof ExportSubmission export)
                export.request().requireActive();
            if (!ModelTextureLimit.allows(content.modelFile()))
                throw AssetLoadException.access("Preview model exceeds device texture limit");
            operation.closeSlot();
            operation.target =
                operation.submission instanceof EncodedPreviewSubmission encoded && managementTargets != null
                    ? managementTargets.apply(content, encoded.fetcher())
                    : operation.submission instanceof ExportSubmission && exportTargets != null
                        ? exportTargets.plan(content) : targetSource.plan(content);
        } catch (Throwable failure) {
            finishFailure(operation, failure);
            return;
        }
        advanceTarget(operation);
    }

    private void advanceTarget(Operation operation) {
        try {
            var target = operation.target;
            var outcome = target.lease().poll();
            if (outcome instanceof AcquireResult.Pending)
                return;
            if (outcome instanceof AcquireResult.Ready) {
                startHost(operation, target);
            } else if (outcome instanceof AcquireResult.Failed failed) {
                finishFailure(operation, failed.failure().cause());
            } else if (outcome instanceof AcquireResult.Missing) {
                finishFailure(operation, AssetLoadException.access("Preview target is unavailable"));
            } else {
                finishFailure(operation, new CancellationException("Preview target use ended"));
            }
        } catch (Throwable failure) {
            finishFailure(operation, failure);
        }
    }

    private void startHost(Operation operation, TargetUse input) {
        var slot = operation.begin();
        var pending = new AtomicReference<>(input);
        slot.onClose(() -> {
            var owned = pending.getAndSet(null);
            if (owned != null)
                dispose(owned);
        });
        operation.target = null;
        try {
            hostExecutor.execute(() -> {
                var owned = pending.getAndSet(null);
                if (owned != null) {
                    try (var ignored = StorageTrace.use(operation.submission.trace())) {
                        renderPublished(slot, owned);
                    }
                }
            });
        } catch (Throwable failure) {
            finishFailure(operation, failure);
        }
    }

    private void renderPublished(FactSlot slot, TargetUse input) {
        NativeImage pixels = null;
        Throwable failure = null;
        try {
            if (!slot.isClosed()) {
                if (!input.lease().isCurrent(input.request()))
                    throw new CancellationException("Preview target is no longer current");
                pixels = Objects.requireNonNull(hostRenderer.render(input.request(), input.lease()),
                    "Preview host returned null pixels");
                input.lease().recordDelivery();
            }
        } catch (Throwable renderingFailure) {
            failure = renderingFailure;
        }
        try {
            input.lease().close();
        } catch (Throwable closeFailure) {
            failure = append(failure, closeFailure);
        }
        if (failure != null) {
            failure = closePixels(pixels, failure);
            pixels = null;
        }
        slot.publish(new PixelsFact(pixels, failure));
    }

    private void startFinish(Operation operation, NativeImage pixels) {
        var slot = operation.begin();
        dispatchWorker(operation, slot, () -> {
            PreviewStore.PendingPreview encoded = null;
            Throwable failure = null;
            try {
                encoded = Objects.requireNonNull(encoder.encode(pixels), "Preview encoder returned null");
            } catch (Throwable encodingFailure) {
                failure = encodingFailure;
            } finally {
                failure = closePixels(pixels, failure);
            }
            return new EncodedFact(encoded, failure);
        }, failure -> closePixels(pixels, failure));
    }

    private ExportFinishedFact finishExport(PreviewExport.Prepared prepared, PreviewStore.EncodedPreview encoded) {
        Path output = null;
        Throwable failure = null;
        try {
            output = prepared.finish(encoded);
            if (previewStore != null)
                previewStore.forBinding(prepared.content().storageBinding())
                    .accept(prepared.content().representation().containerId(), encoded);
        } catch (Throwable finishFailure) {
            failure = finishFailure;
        } finally {
            failure = prepared.closeOwned(failure);
        }
        return new ExportFinishedFact(output, failure);
    }

    private void dispatchWorker(Operation operation, FactSlot slot, FactSupplier supplier, FailureCleanup cleanup) {
        var request = operation.submission instanceof ExportSubmission export ? export.request() : null;
        if (request != null && !request.beginWorker()) {
            slot.close();
            finishFailure(operation, cleanup.apply(new CancellationException("Export environment ended")));
            return;
        }
        var pending = new AtomicBoolean(true);
        slot.onClose(() -> {
            if (pending.compareAndSet(true, false)) {
                cleanup.apply(new CancellationException("Preview stage was cancelled before execution"));
                if (request != null)
                    request.endWorker();
            }
        });
        try {
            workers.execute(() -> {
                if (!pending.compareAndSet(true, false))
                    return;
                try (var ignored = StorageTrace.use(operation.submission.trace())) {
                    Fact fact;
                    try {
                        fact = Objects.requireNonNull(supplier.get(), "Preview worker returned no fact");
                    } catch (Throwable failure) {
                        fact = new FailureFact(failure);
                    }
                    slot.publish(fact);
                } finally {
                    if (request != null)
                        request.endWorker();
                }
            });
        } catch (Throwable failure) {
            if (pending.compareAndSet(true, false)) {
                if (request != null)
                    request.endWorker();
                failure = cleanup.apply(failure);
            }
            finishFailure(operation, failure);
        }
    }

    private void apply(Operation operation, Fact fact) {
        if (operation.output().isCancelled()) {
            dispose(fact);
            finishFailure(operation, new CancellationException("Preview operation was cancelled"));
            return;
        }
        if (fact.failure() != null) {
            dispose(fact);
            finishFailure(operation, fact.failure());
            return;
        }
        if (fact instanceof ProbeFact probe) {
            if (probe.preview() == null)
                applyProbe(operation, null);
            else
                startDecode(operation, probe.preview(), false, probe.standalone());
        } else if (fact instanceof ExportPreparedFact prepared) {
            applyPreparedExport(operation, prepared.prepared());
        } else if (fact instanceof PixelsFact pixels) {
            if (pixels.pixels() == null) {
                finishFailure(operation, new NullPointerException("Preview host completed without pixels"));
            } else {
                startFinish(operation, pixels.pixels());
            }
        } else if (fact instanceof EncodedFact encoded) {
            startDecode(operation, encoded.pending(), true, false);
        } else if (fact instanceof DecodedFact preview) {
            if (preview.generated() || operation.submission instanceof ReplyPreviewSubmission)
                finishSuccess(operation, preview.preview());
            else
                applyProbe(operation, preview.preview());
        } else if (fact instanceof ExportFinishedFact export) {
            finishSuccess(operation, export.output());
        } else {
            finishFailure(operation, new IllegalStateException("Unsupported preview operation fact"));
        }
    }

    private void applyProbe(Operation operation, ImageInput preview) {
        if (operation.submission instanceof RemotePreviewSubmission) {
            finishSuccess(operation, Optional.ofNullable(preview));
        } else if (preview != null) {
            finishSuccess(operation, preview);
        } else {
            startTarget(operation, operation.content());
        }
    }

    private void applyPreparedExport(Operation operation, PreviewExport.Prepared prepared) {
        if (prepared == null) {
            finishFailure(operation, new NullPointerException("Export preparation completed without a result"));
        } else if (prepared.completed() != null) {
            operation.export = prepared;
            finishSuccess(operation, prepared.completed());
        } else {
            operation.export = prepared;
            startTarget(operation, prepared.content());
        }
    }

    @SuppressWarnings("unchecked")
    private void finishSuccess(Operation operation, Object result) {
        var failure = closePrepared(operation, null);
        active.remove(operation.submission.id());
        operation.closeSlot();
        if (failure != null) {
            closeResult(result);
            operation.output().completeExceptionally(failure);
            return;
        }
        if (!((CompletableFuture<Object>)operation.output()).complete(result))
            closeResult(result);
    }

    private static void closeResult(Object result) {
        if (result instanceof ImageInput image)
            image.close();
        else if (result instanceof Optional<?> optional)
            optional.ifPresent(ClientPreviewGenerator::closeResult);
    }

    private void finishFailure(Operation operation, Throwable failure) {
        failure = unwrap(failure);
        try {
            operation.closeTarget();
        } catch (Throwable closeFailure) {
            failure = append(failure, closeFailure);
        }
        failure = closePrepared(operation, failure);
        active.remove(operation.submission.id());
        operation.closeSlot();
        if (!operation.output().isDone()) {
            operation.output().completeExceptionally(failure);
        }
    }

    private static Throwable closePrepared(Operation operation, Throwable failure) {
        var prepared = operation.export;
        operation.export = null;
        return prepared == null ? failure : prepared.closeOwned(failure);
    }

    /**
     * Seals admission and cancels pending operations. Late facts are disposed by their operation slots. Already
     * delivered results remain the consumer's responsibility. Repeated calls do nothing.
     */
    @Override
    public synchronized void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Submission submission;
        while ((submission = submissions.poll()) != null) {
            submission.output().completeExceptionally(new CancellationException("Preview operation owner is closed"));
        }
        Throwable failure = null;
        for (var operation : new ArrayList<>(active.values())) {
            try {
                operation.closeSlot();
                operation.closeTarget();
            } catch (Throwable closeFailure) {
                failure = append(failure, closeFailure);
            }
            failure = closePrepared(operation, failure);
            operation.output().cancel(false);
        }
        active.clear();
        pixelOwner.close();
        if (failure != null) {
            YesSteveModel.LOGGER.warn("Failed to close every preview operation resource", failure);
        }
    }

    private static void dispose(Fact fact) {
        Throwable failure = null;
        try {
            if (fact instanceof ExportPreparedFact prepared && prepared.prepared() != null) {
                failure = prepared.prepared().closeOwned(null);
            } else if (fact instanceof ProbeFact probe && probe.preview() != null) {
                probe.preview().close();
            } else if (fact instanceof DecodedFact finished && finished.preview() != null) {
                finished.preview().close();
            } else if (fact instanceof EncodedFact encoded && encoded.pending() != null) {
                encoded.pending().close();
            } else if (fact instanceof PixelsFact pixels) {
                failure = closePixels(pixels.pixels(), null);
            }
        } catch (Throwable disposeFailure) {
            failure = disposeFailure;
        }
        if (failure != null) {
            YesSteveModel.LOGGER.warn("Failed to dispose a late preview operation fact", failure);
        }
    }

    private static void dispose(TargetUse target) {
        try {
            target.lease().close();
        } catch (Throwable failure) {
            YesSteveModel.LOGGER.warn("Failed to close a queued preview target use", failure);
        }
    }

    private static Throwable closePixels(NativeImage pixels, Throwable failure) {
        if (pixels == null) {
            return failure;
        }
        try {
            pixels.close();
        } catch (Throwable closeFailure) {
            return append(failure, closeFailure);
        }
        return failure;
    }

    private static Throwable append(Throwable failure, Throwable next) {
        if (failure == null) {
            return next;
        }
        failure.addSuppressed(next);
        return failure;
    }

    private static Throwable unwrap(Throwable failure) {
        var current = failure;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static PreviewStore.PendingPreview encode(NativeImage pixels) throws IOException {
        return PreviewStore.pending(ImageEncoder.encodeLossy(pixels, pixels.getWidth(), pixels.getHeight()));
    }

    record TargetUse(ResourceRequest request, ResourceLease lease) {
        TargetUse {
            Objects.requireNonNull(request, "request");
            Objects.requireNonNull(lease, "lease");
        }
    }

    @FunctionalInterface
    interface TargetSource {
        TargetUse plan(ModelContent content);
    }

    @FunctionalInterface
    public interface HostRenderer {
        NativeImage render(ResourceRequest request, ResourceLease lease) throws Exception;
    }

    @FunctionalInterface
    interface Encoder {
        PreviewStore.PendingPreview encode(NativeImage pixels) throws Exception;
    }

    @FunctionalInterface
    interface ExportPreparer {
        PreviewExport.Prepared prepare(PreviewExport request) throws Exception;
    }

    @FunctionalInterface
    private interface FactSupplier {
        Fact get() throws Exception;
    }

    @FunctionalInterface
    private interface FailureCleanup {
        FailureCleanup NONE = failure -> failure;

        Throwable apply(Throwable failure);
    }

    private sealed interface Submission permits LocalPreviewSubmission, RemotePreviewSubmission, EncodedPreviewSubmission, ReplyPreviewSubmission, ExportSubmission {
        long id();

        CompletableFuture<?> output();

        TraceContext trace();
    }

    private record LocalPreviewSubmission(long id, ModelContent content, CompletableFuture<ImageInput> output,
        TraceContext trace) implements Submission {
    }

    private record RemotePreviewSubmission(long id, ModelContent content,
        CompletableFuture<Optional<ImageInput>> output, TraceContext trace) implements Submission {
    }

    private record EncodedPreviewSubmission(long id, ModelContent content, RemoteChunkFetcher fetcher,
        CompletableFuture<PreviewStore.EncodedPreview> output, TraceContext trace) implements Submission {
    }

    private record ReplyPreviewSubmission(long id, ModelContent content, SharedBuffer bytes,
        CompletableFuture<ImageInput> output, TraceContext trace) implements Submission {
    }

    private record ExportSubmission(long id, PreviewExport request, CompletableFuture<Path> output,
        TraceContext trace) implements Submission {
    }

    private sealed interface Fact permits ProbeFact, ExportPreparedFact, PixelsFact, EncodedFact, DecodedFact, ExportFinishedFact, FailureFact {
        Throwable failure();
    }

    private record ProbeFact(PreviewStore.PendingPreview preview, boolean standalone) implements Fact {
        @Override
        public Throwable failure() {
            return null;
        }
    }

    private record ExportPreparedFact(PreviewExport.Prepared prepared, Throwable failure) implements Fact {
    }

    private record PixelsFact(NativeImage pixels, Throwable failure) implements Fact {
    }

    private record EncodedFact(PreviewStore.PendingPreview pending, Throwable failure) implements Fact {
    }

    private record DecodedFact(ImageInput preview, boolean generated, Throwable failure) implements Fact {
    }

    private record ExportFinishedFact(Path output, Throwable failure) implements Fact {
    }

    private record FailureFact(Throwable failure) implements Fact {
        private FailureFact {
            Objects.requireNonNull(failure, "failure");
        }
    }

    private static final class Operation {
        private final Submission submission;
        private FactSlot slot;
        private TargetUse target;
        private PreviewExport.Prepared export;

        private Operation(Submission submission) {
            this.submission = submission;
        }

        private FactSlot begin() {
            closeSlot();
            slot = new FactSlot();
            return slot;
        }

        private Fact poll() {
            return slot == null ? null : slot.poll();
        }

        private CompletableFuture<?> output() {
            return submission.output();
        }

        private ModelContent content() {
            if (submission instanceof LocalPreviewSubmission local) {
                return local.content();
            }
            if (submission instanceof RemotePreviewSubmission remote) {
                return remote.content();
            }
            if (submission instanceof EncodedPreviewSubmission encoded)
                return encoded.content();
            if (submission instanceof ReplyPreviewSubmission reply)
                return reply.content();
            throw new IllegalStateException("Export content has not been prepared");
        }

        private void closeTarget() {
            var owned = target;
            target = null;
            if (owned != null)
                owned.lease().close();
        }

        private void closeSlot() {
            if (slot != null) {
                slot.close();
                slot = null;
            }
        }
    }

    private static final class FactSlot {
        private static final Object WAITING = new Object();
        private static final Object CONSUMED = new Object();
        private static final Object CLOSED = new Object();
        private final AtomicReference<Object> state = new AtomicReference<>(WAITING);
        private final AtomicReference<Runnable> cancellation = new AtomicReference<>();

        private void onClose(Runnable cleanup) {
            cancellation.set(cleanup);
            if (isClosed())
                releasePendingHost();
        }

        private void releasePendingHost() {
            var cleanup = cancellation.getAndSet(null);
            if (cleanup != null)
                cleanup.run();
        }

        private void publish(Fact fact) {
            Objects.requireNonNull(fact, "fact");
            if (!state.compareAndSet(WAITING, fact)) {
                dispose(fact);
            }
        }

        private Fact poll() {
            var value = state.get();
            if (value instanceof Fact fact && state.compareAndSet(value, CONSUMED)) {
                return fact;
            }
            return null;
        }

        private boolean isClosed() {
            return state.get() == CLOSED;
        }

        private void close() {
            var value = state.getAndSet(CLOSED);
            releasePendingHost();
            if (value instanceof Fact fact) {
                dispose(fact);
            }
        }
    }

}
