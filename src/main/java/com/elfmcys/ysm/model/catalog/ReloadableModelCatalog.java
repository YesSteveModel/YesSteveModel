package com.elfmcys.ysm.model.catalog;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.model.catalog.source.ModelCatalogSources;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.model.catalog.builtin.BuiltinModelCatalog;
import com.elfmcys.ysm.model.catalog.content.CatalogContentBinding;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogCandidate;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexEntry;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexSnapshot;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.catalog.source.CatalogBuildException;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.CatalogRoot;
import com.elfmcys.ysm.model.domain.CatalogRootIdentity;
import com.elfmcys.ysm.model.catalog.source.ModelCatalogSource;
import com.elfmcys.ysm.model.catalog.source.ModelSourceResolver;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelPackDescriptor;
import com.elfmcys.ysm.model.domain.ModelScanError;
import com.elfmcys.ysm.model.domain.ModelScanReport;
import com.elfmcys.ysm.model.domain.ModelScanWarning;
import com.elfmcys.ysm.model.storage.ConvertedSourceIndex;
import com.elfmcys.ysm.model.storage.ConvertedSourceIndexStore;
import com.elfmcys.ysm.model.storage.CacheReadFailure;
import com.elfmcys.ysm.natives.storage.StorageResult;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.storage.ModelStorageInfra;
import com.elfmcys.ysm.util.ThreadScheduling;
import com.elfmcys.ysm.natives.NativeRuntime;
import com.elfmcys.ysm.util.ThreadScheduling.ThreadPolicy;
import com.elfmcys.ysm.util.ThreadScheduling.ThreadRole;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

/**
 * Process catalog authority that publishes complete candidates from one scan coordinator.
 *
 * <p>
 * <b>Invariant:</b> Each candidate contains a matching catalog and index. Separate calls to {@link #current()} and
 * {@link #index()} can observe different publications; use {@link #currentCandidate()} when both views must come from
 * one publication. Metadata admission does not prove that unread payloads or mutable source paths remain readable.
 *
 * <p>
 * <b>Execution:</b> The lifecycle owner serializes {@link #tick()} with owner-side publication. Scanning runs off that
 * owner thread. Reload synchronizes admission and does not wait for a scan. Closing seals admission and waits for the
 * scan coordinator; the owner must not close from that coordinator.
 *
 * <p>
 * <b>Seam:</b> [catalog publication](docs/architecture/model-management/catalog/overview.md#seam-contract).
 */
public final class ReloadableModelCatalog implements AutoCloseable {
    private static final int MAX_INPUTS = 100_000;
    private static final long BATCH_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(600);

    private final CatalogReconciler reconciler;
    private final List<CatalogRootIdentity> sourceRoots;
    private final ModelStorageInfra storage;
    private final ThreadFactory coordinatorThreads;
    private final BiFunction<Long, ThreadPolicy, ExecutorService> workerExecutors;
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();

    private volatile CatalogCandidate current;
    private ActiveScan active;
    private boolean activated;
    private boolean initialScanPending = true;
    private boolean closed;
    private long scanSequence;

    public ReloadableModelCatalog(ModelStorageInfra storage, List<ModelCatalogSource> roots,
        BuiltinModelCatalog builtins) {
        this.storage = Objects.requireNonNull(storage, "storage");
        Objects.requireNonNull(builtins, "builtins");
        reconciler = new CatalogReconciler(List.copyOf(roots),
            new ModelSourceResolver(new RawModelImporter(builtins.contract()), storage), builtins.contract(),
            builtins.defaultContent());
        sourceRoots = reconciler.sourceRoots();
        try {
            current = reconciler.materializeBuiltins();
        } catch (CatalogBuildException failure) {
            throw new UncheckedIOException("Failed to materialize the builtin catalog", failure);
        }
        coordinatorThreads = Thread::new;
        workerExecutors = ReloadableModelCatalog::newWorkerExecutor;
    }

    ReloadableModelCatalog(CatalogReconciler reconciler, CatalogCandidate initial) {
        this(reconciler, initial, Thread::new);
    }

    ReloadableModelCatalog(CatalogReconciler reconciler, CatalogCandidate initial, ThreadFactory coordinatorThreads) {
        this(reconciler, initial, coordinatorThreads, ReloadableModelCatalog::newWorkerExecutor);
    }

    ReloadableModelCatalog(CatalogReconciler reconciler, CatalogCandidate initial, ThreadFactory coordinatorThreads,
        BiFunction<Long, ThreadPolicy, ExecutorService> workerExecutors) {
        this.storage = null;
        this.reconciler = Objects.requireNonNull(reconciler, "reconciler");
        sourceRoots = reconciler.sourceRoots();
        current = Objects.requireNonNull(initial, "initial");
        this.coordinatorThreads = Objects.requireNonNull(coordinatorThreads, "coordinatorThreads");
        this.workerExecutors = Objects.requireNonNull(workerExecutors, "workerExecutors");
    }

    public CatalogSnapshot current() {
        return current.snapshot();
    }

    public CatalogIndexSnapshot index() {
        return current.index();
    }

    public CatalogCandidate currentCandidate() {
        return current;
    }

    public void activate() {
        activate(StorageTrace.current());
    }

    public void activate(TraceContext trace) {
        final Admission admission;
        synchronized (this) {
            if (closed || activated) {
                return;
            }
            activated = true;
            admission = admit(trace);
        }
        completeStartFailure(admission);
    }

    /**
     * Requests one scan without replacing the last published candidate at admission.
     *
     * @return a non-null future completed by owner ticks after the scan terminates; BUSY admits no scan, and a closed
     *         or inactive owner returns FAILED
     */
    public CompletableFuture<ReloadResult> reload() {
        return reload(StorageTrace.current());
    }

    public CompletableFuture<ReloadResult> reload(TraceContext trace) {
        final Admission admission;
        synchronized (this) {
            if (closed) {
                return completedFailure("Catalog owner is closed");
            }
            if (!activated) {
                return completedFailure("Catalog scanning has not been activated");
            }
            if (active != null) {
                return CompletableFuture
                    .completedFuture(result(ReloadStatus.BUSY, "Catalog scan is already in progress"));
            }
            admission = admit(trace);
        }
        completeStartFailure(admission);
        return admission.scan.completion;
    }

    private Admission admit(TraceContext trace) {
        var plan = new ScanPlan(initialScanPending, initialScanPending ? ThreadPolicy.BELOW_NORMAL : ThreadPolicy.LOW);
        var scan = new ActiveScan(++scanSequence, current, plan, trace);
        active = scan;
        try {
            scan.start();
            return new Admission(scan, null);
        } catch (Throwable failure) {
            active = null;
            return new Admission(scan, failure);
        }
    }

    private void completeStartFailure(Admission admission) {
        if (admission.failure != null) {
            diagnose("COORDINATOR_START", admission.failure);
            admission.scan.report("start_failed");
            admission.scan.completion.complete(result(ReloadStatus.FAILED, message(admission.failure)));
        }
    }

    /**
     * Registers an observer and immediately offers the current candidate.
     *
     * <p>
     * <b>Execution:</b> The initial callback runs on the caller. Later callbacks run on the publishing tick, outside
     * the catalog monitor. A callback already selected for delivery may run after subscription close. Observers only
     * hand off publication facts to their owner; adoption and upper-layer queries belong in that owner's write window.
     * The catalog reports observer failure without rolling back publication.
     *
     * @param listener a non-null observer that must not block publication
     * @return an independent subscription whose close removes only this observer
     */
    public Subscription subscribe(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        synchronized (this) {
            if (closed) {
                throw new IllegalStateException("Catalog owner is closed");
            }
            listeners.add(listener);
        }
        notifyObserver(listener);
        return new Subscription(listener);
    }

    public void tick() {
        final ActiveScan scan;
        synchronized (this) {
            scan = active;
        }
        if (scan != null) {
            scan.tick();
        }
    }

    /** Accepted scans invalidate independent image observations even without a catalog transition. */
    public synchronized long reloadGeneration() {
        return scanSequence;
    }

    public synchronized boolean busy() {
        return !closed && active != null;
    }

    public synchronized CatalogScanProgress scanProgress() {
        return active == null ? null : active.progress;
    }

    private void publish(ActiveScan scan, CatalogCandidate candidate) {
        synchronized (this) {
            if (closed || active != scan || current == candidate) {
                return;
            }
            current = candidate;
        }
        listeners.forEach(ReloadableModelCatalog::notifyObserver);
    }

    private void finish(ActiveScan scan, ReloadStatus status, String message) {
        final ReloadResult outcome;
        synchronized (this) {
            if (closed || active != scan) {
                return;
            }
            active = null;
            outcome = result(status, message);
        }
        scan.completion.complete(outcome);
    }

    private CompletableFuture<ReloadResult> completedFailure(String message) {
        return CompletableFuture.completedFuture(result(ReloadStatus.FAILED, message));
    }

    private ReloadResult result(ReloadStatus status, String message) {
        var snapshot = current.snapshot();
        return new ReloadResult(status, snapshot.byModelId().size(), snapshot.report().errorCount(), message,
            snapshot.report().warnings());
    }

    @Override
    public void close() {
        final ActiveScan scan;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            scan = active;
            if (scan != null) {
                scan.cancelled.set(true);
                scan.finalizeProgress();
            }
            listeners.clear();
        }
        if (scan != null) {
            scan.cancel();
            scan.awaitCoordinator();
        }
        synchronized (this) {
            active = null;
            current = CatalogCandidate.empty();
        }
        if (scan != null) {
            scan.completion.complete(new ReloadResult(ReloadStatus.FAILED, 0, 0, "Catalog owner is closed"));
        }
    }

    private static void notifyObserver(Runnable observer) {
        try {
            observer.run();
        } catch (Throwable failure) {
            diagnose("OBSERVER_NOTIFICATION", failure);
        }
    }

    private static void diagnose(String phase, Throwable failure) {
        try {
            YesSteveModel.LOGGER.error("Catalog work failed phase={}", phase, failure);
        } catch (Throwable ignored) {
            // Diagnostics cannot revoke a publication or strand an accepted request.
        }
    }

    private static ExecutorService newWorkerExecutor(long sequence, ThreadPolicy policy) {
        var workerCount = (int)Math.max(2, Math.min(8, NativeRuntime.availableProcessors() * 3L / 4));
        return Executors.newFixedThreadPool(workerCount, runnable -> {
            var thread = new Thread(ThreadScheduling.entry(ThreadRole.CATALOG_WORKER, policy, runnable),
                "YSM Catalog Scan " + sequence);
            thread.setDaemon(true);
            return thread;
        });
    }

    private final class ActiveScan {
        private final CatalogCandidate previous;
        private final ScanPlan plan;
        private final StorageTrace.Origin trace;
        private final CompletableFuture<ReloadResult> completion = new CompletableFuture<>();
        private ExecutorService executor;
        private Thread coordinator;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicReference<Handoff> latest = new AtomicReference<>();
        private final List<ConvertedSourceIndex> convertedIndexes = new ArrayList<>();
        private final Map<ConvertedSourceIndexStore, List<ConvertedSourceIndex>> publications = new LinkedHashMap<>();
        private final Set<ConvertedSourceIndexStore> failedPublications = new HashSet<>();
        private final LinkedBlockingQueue<Object> outcomes = new LinkedBlockingQueue<>();
        private final Map<CatalogLocation, CatalogRecord> effectiveRecords = new LinkedHashMap<>();
        private final Map<CatalogLocation, CatalogIndexEntry> effectiveIndex = new LinkedHashMap<>();
        private final Map<String, ModelPackDescriptor> effectivePacks = new LinkedHashMap<>();
        private final List<ModelScanError> errors = new ArrayList<>();
        private final List<ModelScanWarning> warnings = new ArrayList<>();
        private final List<CatalogLocation> acceptedOrder = new ArrayList<>();
        private final Set<CatalogLocation> acceptedLocations = new HashSet<>();
        private final Set<ModelId> acceptedModelIds = new HashSet<>();
        private final Set<CatalogRootIdentity> observedRoots;

        private CatalogCandidate lastBuilt;
        private long lastBuildNanos;
        private boolean built;
        private boolean dirty;
        private final long sequence;
        private volatile CatalogScanProgress progress;

        private ActiveScan(long sequence, CatalogCandidate previous, ScanPlan plan, TraceContext trace) {
            this.previous = previous;
            this.plan = plan;
            this.sequence = sequence;
            this.trace = trace == null ? null : new StorageTrace.Origin(trace, true);
            progress = new CatalogScanProgress(sequence, CatalogScanProgress.Phase.DISCOVERING, 0, -1);
            lastBuilt = previous;
            observedRoots = new HashSet<>(previous.observedRoots());
        }

        private void start() {
            coordinator = coordinatorThreads.newThread(
                ThreadScheduling.entry(ThreadRole.CATALOG_COORDINATOR, ThreadPolicy.BELOW_NORMAL, this::run));
            coordinator.setName("YSM Catalog Reload " + sequence);
            coordinator.setDaemon(true);
            coordinator.start();
        }

        private void run() {
            try (var ignored = StorageTrace.bind(trace)) {
                scan();
            }
        }

        private void scan() {
            var startedAt = Instant.now();
            var status = ReloadStatus.COMMITTED;
            var detail = "";
            var phase = "CONVERTED_REGISTRATION";
            try {
                synchronized (ReloadableModelCatalog.this) {
                    checkEligible();
                }
                previous.snapshot().byModelId().values()
                    .forEach(record -> effectiveRecords.put(record.location(), record));
                previous.index().entries().forEach(entry -> effectiveIndex.put(entry.location(), entry));
                previous.snapshot().packs().forEach(pack -> effectivePacks.put(pack.hierarchy(), pack));
                if (storage != null)
                    storage.registerCaches();
                synchronized (ReloadableModelCatalog.this) {
                    checkEligible();
                    initialScanPending = false;
                }
                phase = "SCAN_EXECUTION";
                executor = workerExecutors.apply(sequence, plan.workerPolicy);
                checkCancelled();
                var value = reconciler.discoverIncremental();
                startedAt = value.startedAt();
                var count = Math.addExact(value.sources().size(), value.packs().size());
                if (count > MAX_INPUTS) {
                    throw new IllegalStateException("Catalog scan input capacity exceeded");
                }
                applyDiscovery(value);
                updateProgress(count == 0 ? CatalogScanProgress.Phase.FINALIZING : CatalogScanProgress.Phase.PROCESSING,
                    0, count);
                for (int start = 0; start < value.sources().size();) {
                    var root = value.sources().get(start).key().root();
                    int end = start + 1;
                    while (end < value.sources().size() && end - start < StorageResult.MAXIMUM_ROWS
                        && root.equals(value.sources().get(end).key().root()))
                        end++;
                    var page = value.sources().subList(start, end);
                    var batch = reconciler.scanBatch(page);
                    for (var source : page) {
                        checkCancelled();
                        var location = source.key().root().location(source.key().relativePath());
                        var old = effectiveRecords.get(location);
                        var reusable =
                            old != null && old.binding().content() instanceof ManagedContainer content ? content : null;
                        executor.execute(() -> resolve(() -> reconciler.resolveIncremental(source, reusable, batch)));
                    }
                    start = end;
                }
                for (var pack : value.packs()) {
                    checkCancelled();
                    executor.execute(() -> resolve(() -> reconciler.resolveIncremental(pack)));
                }
                executor.shutdown();
                var received = 0;
                while (received < count) {
                    checkCancelled();
                    buildIfDue(startedAt);
                    var wait = dirty ? remainingNanos() : Long.MAX_VALUE;
                    var outcome = outcomes.poll(wait, TimeUnit.NANOSECONDS);
                    if (outcome != null) {
                        do {
                            applyOutcome(outcome);
                            received++;
                            updateProgress(received == count ? CatalogScanProgress.Phase.FINALIZING
                                : CatalogScanProgress.Phase.PROCESSING, received, count);
                        } while ((outcome = outcomes.poll()) != null);
                    }
                }
                flushConversions();
                buildIfDue(startedAt);
                awaitWorkers(false);
                checkCancelled();
                var groups = storage == null ? List.of(sourceRoots)
                    : sourceRoots.stream().collect(Collectors.groupingBy(root -> storage.scope(root).region(),
                        LinkedHashMap::new, Collectors.toList())).values();
                var finalized = new ArrayList<CatalogRootIdentity>();
                var observedLocations =
                    value.sources().stream().map(source -> source.key().root().location(source.key().relativePath()))
                        .collect(Collectors.toUnmodifiableSet());
                var selected = selectRecords(effectiveRecords, acceptedOrder, acceptedLocations);
                var retainedIndex =
                    effectiveIndex.values().stream().filter(entry -> observedLocations.contains(entry.location()))
                        .filter(entry -> selected.containsKey(entry.modelId())
                            && selected.get(entry.modelId()).location().equals(entry.location()))
                        .toList();
                for (var group : groups) {
                    checkCancelled();
                    try {
                        reconciler.verifyDiscovery(value, group);
                        reconciler.replaceIncrementalIndex(group, convertedIndexes, retainedIndex);
                        finalized.addAll(group);
                    } catch (Throwable failure) {
                        addFailure("CATALOG_FINALIZATION_FAILED", failure);
                        diagnose("SCAN_FINALIZATION", failure);
                        status = ReloadStatus.FAILED;
                        detail = message(failure);
                    }
                }
                dirty |= applyConfirmedDeletions(value, finalized);
                for (var root : finalized) {
                    if (root.rootKind() != CatalogRootKind.BUILTIN) {
                        dirty |= observedRoots.add(root);
                    }
                }
                checkCancelled();
                if (plan.initial && storage != null) {
                    // Discovery can confirm deletions even when the reference index cannot authorize pruning.
                    var indexed = finalized.stream()
                        .filter(root -> !failedPublications.contains(storage.scope(root).indexes())).toList();
                    storage.finishStartupScan(ModelCatalogSources.sources(storage.paths()).stream()
                        .map(ModelCatalogSource::identity).toList(), indexed);
                }
            } catch (Throwable failure) {
                status = ReloadStatus.FAILED;
                detail = message(failure);
                if (!cancelled.get()) {
                    addFailure(phase, failure);
                    diagnose(phase, failure);
                }
            } finally {
                finalizeProgress();
                awaitWorkers(true);
                disposePendingOutcomes();
            }
            if (!cancelled.get()) {
                try {
                    dirty |= !warnings.equals(lastBuilt.snapshot().report().warnings());
                    if (!built) {
                        dirty |= !errors.equals(previous.snapshot().report().errors());
                    }
                    if (dirty) {
                        TimeUnit.NANOSECONDS.sleep(remainingNanos());
                        checkCancelled();
                        buildProjection(startedAt);
                    }
                } catch (Throwable failure) {
                    status = ReloadStatus.FAILED;
                    detail = message(failure);
                    if (!cancelled.get()) {
                        diagnose("FINAL_HANDOFF", failure);
                    }
                }
                report(cancelled.get() ? "cancelled" : status == ReloadStatus.COMMITTED ? "completed" : "failed");
                latest.set(new Handoff(lastBuilt, status, detail));
            } else {
                report("cancelled");
            }
        }

        private void report(String outcome) {
            if (trace != null && trace.enabled())
                trace.direct("catalog_scan sequence=" + sequence + " outcome=" + outcome + " processed="
                    + progress.processed() + " total=" + progress.total() + " accepted=" + acceptedLocations.size()
                    + " errors=" + errors.size() + " warnings=" + warnings.size());
        }

        private void updateProgress(CatalogScanProgress.Phase phase, int processed, int total) {
            synchronized (this) {
                progress = new CatalogScanProgress(sequence,
                    cancelled.get() ? CatalogScanProgress.Phase.FINALIZING : phase, processed, total);
            }
        }

        private synchronized void finalizeProgress() {
            var value = progress;
            progress = new CatalogScanProgress(sequence, CatalogScanProgress.Phase.FINALIZING, value.processed(),
                value.total());
        }

        private void checkEligible() throws InterruptedException {
            checkCancelled();
            if (closed || active != this) {
                throw new InterruptedException("Catalog scan is no longer current");
            }
        }

        private void checkCancelled() throws InterruptedException {
            if (cancelled.get() || Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("Catalog scan cancelled");
            }
        }

        private void resolve(Supplier<Object> operation) {
            Object outcome;
            try (var ignored = StorageTrace.bind(trace)) {
                outcome = operation.get();
            } catch (Throwable failure) {
                outcome = failure;
            }
            outcomes.add(outcome);
        }

        private void applyOutcome(Object outcome) throws Throwable {
            if (outcome instanceof CatalogReconciler.ResolvedSource source) {
                try {
                    applySource(source);
                } finally {
                    if (source.content() != null) {
                        source.content().close();
                    }
                }
            } else if (outcome instanceof CatalogReconciler.ResolvedPack pack) {
                applyPack(pack);
            } else if (outcome instanceof Throwable failure) {
                throw failure;
            } else {
                throw new IllegalStateException("Catalog worker returned an unsupported outcome");
            }
        }

        private long remainingNanos() {
            return built ? Math.max(0, BATCH_INTERVAL_NANOS - (System.nanoTime() - lastBuildNanos)) : 0;
        }

        private void buildIfDue(Instant startedAt) throws IOException {
            if (dirty && remainingNanos() == 0) {
                buildProjection(startedAt);
                latest.set(new Handoff(lastBuilt, null, ""));
            }
        }

        private void addFailure(String code, Throwable failure) {
            errors.add(ModelScanError.infrastructure(CatalogRootKind.MODELS, "Catalog infrastructure", code,
                failure instanceof IOException io ? io : new IOException(failure)));
            dirty = true;
        }

        private void tick() {
            var handoff = latest.get();
            if (handoff == null || handoff.status != null && coordinator.isAlive()
                || !latest.compareAndSet(handoff, null)) {
                return;
            }
            publish(this, handoff.candidate);
            if (handoff.status != null) {
                finish(this, handoff.status, handoff.message);
            }
        }

        private void applyDiscovery(CatalogReconciler.ScanDiscovery value) {
            errors.addAll(value.errors());
            dirty = !errors.isEmpty();
        }

        private void applySource(CatalogReconciler.ResolvedSource outcome) throws IOException {
            if (outcome.error() != null) {
                errors.add(outcome.error());
                dirty = true;
                return;
            }
            if (outcome.pendingPublication() != null) {
                var owner = outcome.pendingPublication();
                var batch = publications.computeIfAbsent(owner, ignored -> new ArrayList<>());
                batch.add(outcome.convertedIndex().orElseThrow());
                if (batch.size() == StorageResult.MAXIMUM_ROWS)
                    publishConversions(owner, batch);
            }
            var entry = outcome.entry();
            var location = entry.location();
            var path = location.value();
            if (acceptedModelIds.contains(entry.modelId()) || reconciler.conflictsWithBuiltin(entry)) {
                errors.add(ModelScanError.conflict(location.rootKind(), path));
                dirty = true;
                return;
            }
            var previousRecord = previous.snapshot().byModelId().get(entry.modelId());
            if (previousRecord != null && previousRecord.binding().content() instanceof ManagedContainer reusable) {
                outcome.content().reuse(reusable);
            }
            var oldEntry = effectiveIndex.get(location);
            if (!entry.equals(oldEntry)) {
                effectiveIndex.put(location, entry);
                dirty = true;
            }
            outcome.convertedIndex().ifPresent(convertedIndexes::add);
            warnings.addAll(outcome.warnings());
            acceptedModelIds.add(entry.modelId());
            acceptedLocations.add(location);
            var record = new CatalogRecord(location,
                new CatalogContentBinding(entry.modelId(), outcome.content().content()), entry.source());
            var oldRecord = effectiveRecords.get(location);
            if (!record.equals(oldRecord)) {
                effectiveRecords.put(location, record);
                dirty = true;
            }
            outcome.content().adopt();
            acceptedOrder.add(location);
        }

        private void applyPack(CatalogReconciler.ResolvedPack outcome) {
            if (outcome.error() != null) {
                errors.add(outcome.error());
                dirty = true;
                return;
            }
            outcome.pack().ifPresent(pack -> {
                var key = pack.hierarchy();
                if (!pack.equals(effectivePacks.get(key))) {
                    effectivePacks.put(key, pack);
                    dirty = true;
                }
            });
        }

        private void publishConversions(ConvertedSourceIndexStore owner, List<ConvertedSourceIndex> batch)
            throws IOException {
            try {
                owner.publishAll(batch);
            } catch (IOException failure) {
                CacheReadFailure.miss(owner.root(), failure);
                failedPublications.add(owner);
                YesSteveModel.LOGGER.warn("Converted index publication failed for {}",
                    batch.stream().map(ConvertedSourceIndex::rawRelativePath).toList(), failure);
            } finally {
                // A delivery failure does not permit replay during final handoff.
                batch.clear();
            }
        }

        private void flushConversions() throws IOException {
            for (var group : publications.entrySet())
                if (!group.getValue().isEmpty())
                    publishConversions(group.getKey(), group.getValue());
        }

        private void buildProjection(Instant startedAt) throws IOException {
            // Staging already pinned the files. Settle their indexes before a consumer could report corruption.
            flushConversions();
            var selected = selectRecords(effectiveRecords, acceptedOrder, acceptedLocations);
            var packs = effectivePacks.values().stream().sorted().toList();
            var report = new ModelScanReport(startedAt, Instant.now(), errors, warnings);
            var selectedIdentities =
                selected.values().stream().collect(Collectors.toUnmodifiableMap(CatalogRecord::location,
                    record -> record.binding().content().representation().identity()));
            var indexEntries = effectiveIndex.values().stream()
                .filter(entry -> entry.identity().equals(selectedIdentities.get(entry.location())))
                .sorted(Comparator.comparing(CatalogIndexEntry::location)).toList();
            var confirmsAbsence = sourceRoots.stream()
                .allMatch(root -> root.rootKind() == CatalogRootKind.BUILTIN || observedRoots.contains(root));
            var candidate = new CatalogCandidate(new CatalogIndexSnapshot(indexEntries, packs, report),
                new CatalogSnapshot(selected, reconciler.intrinsicDefault(), packs, report, confirmsAbsence),
                observedRoots);
            lastBuilt = candidate;
            lastBuildNanos = System.nanoTime();
            built = true;
            dirty = false;
        }

        private boolean applyConfirmedDeletions(CatalogReconciler.ScanDiscovery value,
            Collection<CatalogRootIdentity> finalized) {
            var observed =
                value.sources().stream().map(source -> source.key().root().location(source.key().relativePath()))
                    .collect(Collectors.toUnmodifiableSet());
            var observedPacks = value.packs().stream().map(pack -> pack.key().location().value())
                .collect(Collectors.toUnmodifiableSet());
            var completeRoots =
                finalized.stream().map(CatalogRootIdentity::publicRoot).collect(Collectors.toUnmodifiableSet());
            var changed = effectiveRecords.entrySet()
                .removeIf(entry -> completeRoots.contains(entry.getKey().root()) && !observed.contains(entry.getKey()));
            changed |= effectiveIndex.entrySet()
                .removeIf(entry -> completeRoots.contains(entry.getKey().root()) && !observed.contains(entry.getKey()));
            changed |= effectivePacks.entrySet()
                .removeIf(entry -> completeRoots
                    .contains(com.elfmcys.ysm.model.domain.CatalogLocation.directory(entry.getKey()).root())
                    && !observedPacks.contains(entry.getKey()));
            return changed;
        }

        private void cancel() {
            cancelled.set(true);
            coordinator.interrupt();
        }

        private void awaitCoordinator() {
            var interrupted = false;
            while (coordinator.isAlive()) {
                try {
                    coordinator.join();
                } catch (InterruptedException ignored) {
                    interrupted = true;
                    coordinator.interrupt();
                }
            }
            latest.set(null);
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        private void awaitWorkers(boolean cancel) {
            if (executor == null) {
                return;
            }
            if (cancel) {
                executor.shutdownNow();
            }
            var interrupted = false;
            while (!executor.isTerminated()) {
                try {
                    executor.awaitTermination(1, TimeUnit.DAYS);
                } catch (InterruptedException ignored) {
                    interrupted = true;
                    executor.shutdownNow();
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        private void disposePendingOutcomes() {
            for (Object outcome; (outcome = outcomes.poll()) != null;) {
                if (outcome instanceof CatalogReconciler.ResolvedSource source && source.error() == null) {
                    try {
                        source.content().close();
                    } catch (Throwable failure) {
                        diagnose("UNPUBLISHED_CONTENT_DISPOSAL", failure);
                    }
                }
            }
        }
    }

    private static Map<ModelId, CatalogRecord> selectRecords(Map<CatalogLocation, CatalogRecord> source,
        List<CatalogLocation> acceptedOrder, Set<CatalogLocation> acceptedLocations) {
        var baseline = new ArrayList<>(source.values());
        baseline.sort(Comparator.comparing(CatalogRecord::location));
        var ordered = new ArrayList<CatalogRecord>(baseline.size());
        baseline.stream().filter(record -> record.location().rootKind() == CatalogRootKind.BUILTIN)
            .forEach(ordered::add);
        acceptedOrder.stream().map(source::get).filter(Objects::nonNull)
            .filter(record -> record.location().rootKind() != CatalogRootKind.BUILTIN).forEach(ordered::add);
        baseline.stream().filter(record -> record.location().rootKind() != CatalogRootKind.BUILTIN
            && !acceptedLocations.contains(record.location())).forEach(ordered::add);
        var records = new LinkedHashMap<ModelId, CatalogRecord>();
        for (var record : ordered)
            records.putIfAbsent(record.binding().modelId(), record);
        return records;
    }

    private static String message(Throwable failure) {
        return com.elfmcys.ysm.model.domain.PublicFailure.summary(failure);
    }

    private record Handoff(CatalogCandidate candidate, ReloadStatus status, String message) {
    }

    private record ScanPlan(boolean initial, ThreadPolicy workerPolicy) {
    }

    private record Admission(ActiveScan scan, Throwable failure) {
    }

    public final class Subscription implements AutoCloseable {
        private final Runnable listener;
        private boolean subscriptionClosed;

        private Subscription(Runnable listener) {
            this.listener = listener;
        }

        @Override
        public void close() {
            synchronized (ReloadableModelCatalog.this) {
                if (!subscriptionClosed) {
                    subscriptionClosed = true;
                    listeners.remove(listener);
                }
            }
        }
    }
}
