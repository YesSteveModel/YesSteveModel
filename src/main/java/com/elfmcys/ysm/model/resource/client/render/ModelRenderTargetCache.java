package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.client.ClientRenderContext;
import com.elfmcys.ysm.client.renderer.effects.EffectResources;
import com.elfmcys.ysm.model.resource.client.ModelTextureLimit;

import com.elfmcys.ysm.model.storage.CacheRegion;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ResourceFailure;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.util.CleanerUtil;
import com.elfmcys.ysm.util.Closeable;
import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.diagnostics.TraceCounter;
import java.lang.ref.Cleaner;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelContent;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntSupplier;
import java.util.List;
import org.jetbrains.annotations.Nullable;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.format.AssetLoadException;
import java.io.IOException;

/**
 * Shares exact preparation Flights and retains host-published Ready targets.
 *
 * <p>
 * <b>Invariant:</b> A Ready result follows complete candidate adoption by the texture publisher. Workers hand exclusive
 * candidates to the host for publication. Each acquisition has a separate lease, including consumers that share one
 * Flight. Cache eviction drops cache references, not live consumer interests.
 *
 * <p>
 * <b>Execution:</b> Internal maps use the cache monitor. The host owner drives tick and publication; loaders return
 * asynchronous outcomes without waiting for that owner. CurrentLookup can run under the cache monitor. Lease users must
 * serialize each handle's queries with its close.
 *
 * <p>
 * <b>Ownership:</b> The cache disposes each accepted candidate once: publish it or reject it through the supplied
 * closer. Stale and cancelled work cannot publish into a replacement Flight.
 *
 * <p>
 * <b>Seam:</b> [Ready publication and resource
 * ownership](docs/architecture/model-management/client-resources/overview.md#seam-contract).
 */
public final class ModelRenderTargetCache implements AutoCloseable {
    private static final TraceCounter READY_REUSE = TraceCounter.info(TraceCategory.RESOURCE, 192, "target-reuse");
    private static final TraceCounter FLIGHT_REUSE = TraceCounter.info(TraceCategory.RESOURCE, 193, "flight-reuse");
    private static final TraceCounter READY_EVICT = TraceCounter.info(TraceCategory.RESOURCE, 194, "target-evict");
    static final int MAX_IN_FLIGHT = 256;
    static final int MAX_BACKGROUND_IN_FLIGHT = MAX_IN_FLIGHT - 2;
    private static final int MAX_RELEASES_PER_TICK = 1_024;
    private static final AcquireResult.Pending PENDING = new AcquireResult.Pending();

    private final Object lock = new Object();
    private final ClientResourceScheduler scheduler;
    private final Map<ReadyKey, ReadyEntry> ready = new HashMap<>();
    private final LinkedHashMap<ReadyKey, ReadyEntry> unused = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<FlightKey, Flight> pending = new HashMap<>();
    private final ArrayDeque<Completion> localCompletions = new ArrayDeque<>();
    private final ArrayDeque<Completion> backgroundCompletions = new ArrayDeque<>();
    private final ConcurrentLinkedQueue<LeaseState> releases = new ConcurrentLinkedQueue<>();
    private final Consumer<ModelRenderTarget> rejectedTargetCloser;
    private final Consumer<Throwable> contractViolationReporter;
    private final HostTexturePublisher texturePublisher;
    private final IntSupplier dispositionLimit;
    private final IntSupplier retentionCount;
    private int backgroundInFlight;
    private boolean lastDispositionBackground;
    private boolean closed;

    public ModelRenderTargetCache(ClientResourceScheduler scheduler) {
        this(scheduler, ModelRenderTarget::close, ModelRenderTargetCache::reportContractViolation);
    }

    ModelRenderTargetCache(ClientResourceScheduler scheduler, Consumer<ModelRenderTarget> rejectedTargetCloser,
        Consumer<Throwable> contractViolationReporter) {
        this(scheduler, rejectedTargetCloser, contractViolationReporter, HostTexturePublisher.production(),
            () -> YesSteveModel.isMobilePlatform() ? 2 : 4, () -> ClientConfig.MODEL_RETENTION_COUNT.get());
    }

    ModelRenderTargetCache(ClientResourceScheduler scheduler, Consumer<ModelRenderTarget> rejectedTargetCloser,
        Consumer<Throwable> contractViolationReporter, HostTexturePublisher texturePublisher,
        IntSupplier dispositionLimit, IntSupplier retentionCount) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.rejectedTargetCloser = Objects.requireNonNull(rejectedTargetCloser, "rejectedTargetCloser");
        this.contractViolationReporter = Objects.requireNonNull(contractViolationReporter, "contractViolationReporter");
        this.texturePublisher = Objects.requireNonNull(texturePublisher, "texturePublisher");
        this.dispositionLimit = Objects.requireNonNull(dispositionLimit, "dispositionLimit");
        this.retentionCount = Objects.requireNonNull(retentionCount, "retentionCount");
    }

    public ResourceLease getOrStart(ResourceRequest request, ModelContent content, RenderTargetKey key, Loader loader,
        CurrentLookup currentLookup, Object workOwner, WorkPriority priority) {
        return acquire(request, content, key, loader, currentLookup, false, false, null, workOwner, priority, false);
    }

    public Optional<ResourceLease> findReady(ResourceRequest request, ModelContent content, RenderTargetKey key,
        CurrentLookup currentLookup) {
        return findReady(request, content, key, currentLookup, ResourceTrace.current());
    }

    public Optional<ResourceLease> findReady(ResourceRequest request, ModelContent content, RenderTargetKey key,
        CurrentLookup currentLookup, TraceContext trace) {
        Objects.requireNonNull(currentLookup, "currentLookup");
        var resourceKey = readyKey(request, content, key, null);
        synchronized (lock) {
            requireOpen();
            var cached = currentReady(resourceKey, request, currentLookup);
            if (cached == null) {
                return Optional.empty();
            }
            var lease = new ResourceLeaseImpl(this, cached, request, currentLookup, content);
            cached.consumers++;
            unused.remove(resourceKey);
            reportReuse(trace, READY_REUSE, resourceKey);
            return Optional.of(lease);
        }
    }

    public boolean hasReady(ResourceRequest request, ModelContent content, RenderTargetKey key,
        CurrentLookup currentLookup) {
        Objects.requireNonNull(currentLookup, "currentLookup");
        var resourceKey = readyKey(request, content, key, null);
        synchronized (lock) {
            requireOpen();
            return currentReady(resourceKey, request, currentLookup) != null;
        }
    }

    private ReadyEntry currentReady(ReadyKey key, ResourceRequest request, CurrentLookup currentLookup) {
        var cached = ready.get(key);
        return cached != null && currentLookup.isCurrent(key.identity, key.key, request) ? cached : null;
    }

    private static ReadyKey readyKey(ResourceRequest request, ModelContent content, RenderTargetKey key,
        Object detached) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(content, "content");
        Objects.requireNonNull(key, "key");
        if (request.modelId().role() != key.role())
            throw new IllegalArgumentException("Resource request and target roles differ");
        if (request.modelId() instanceof PublishedModelId.Model model && !model.hash().equals(content.modelId()))
            throw new IllegalArgumentException("Resource request and content identity differ");
        var storage = content.storageBinding();
        return new ReadyKey(content.representation().identity(), key, storage == null ? null : storage.region(),
            detached);
    }

    public ResourceLease getOrStartRequiredAsync(ResourceRequest request, ModelContent content, RenderTargetKey key,
        Loader loader, CurrentLookup currentLookup, Object workOwner, Executor terminalOwner) {
        return acquire(request, content, key, loader, currentLookup, false, true, Objects.requireNonNull(terminalOwner),
            workOwner, WorkPriority.LOCAL_PLAYER, false);
    }

    public ResourceLease getOrStartOffline(ResourceRequest request, ModelContent content, RenderTargetKey key,
        Loader loader, CurrentLookup currentLookup, Object workOwner, WorkPriority priority) {
        return acquire(request, content, key, loader, currentLookup, true, false, null, workOwner, priority, false);
    }

    /** Fixed content stays outside Catalog publication and never enters unused retention. */
    public ResourceLease getOrStartDetached(ResourceRequest request, ModelContent content, RenderTargetKey key,
        Loader loader, Object workOwner, WorkPriority priority) {
        return acquire(request, content, key, loader,
            (identity, target, candidate) -> request.equals(candidate) && ModelTextureLimit.allows(content.modelFile()),
            false, false, null, workOwner, priority, true);
    }

    private ResourceLease acquire(ResourceRequest request, ModelContent content, RenderTargetKey key, Loader loader,
        CurrentLookup currentLookup, boolean offline, boolean requiredBootstrap, Executor terminalOwner,
        Object workOwner, WorkPriority priority, boolean detached) {
        Objects.requireNonNull(loader, "loader");
        Objects.requireNonNull(currentLookup, "currentLookup");
        Objects.requireNonNull(workOwner, "workOwner");
        Objects.requireNonNull(priority, "priority");
        var resourceKey = readyKey(request, content, key, detached ? content : null);
        var flightKey = new FlightKey(resourceKey, workOwner);
        var trace = ResourceTrace.current();
        Flight overflow = null;
        final Flight flight;
        final ResourceLeaseImpl lease;
        final boolean start;
        synchronized (lock) {
            requireOpen();
            var cached = currentReady(resourceKey, request, currentLookup);
            if (cached != null) {
                var result = new ResourceLeaseImpl(this, cached, request, currentLookup, content);
                cached.consumers++;
                unused.remove(resourceKey);
                reportReuse(trace, READY_REUSE, resourceKey);
                return result;
            }
            var existing = pending.get(flightKey);
            if (!offline && existing != null && (existing.missingConfirmed || existing.offlineCorruption != null)) {
                // Once probing has decided an offline terminal outcome, promotion needs a new producer.
                var corruption = existing.offlineCorruption;
                removeFlight(existing);
                removeCompletion(existing);
                existing.finish(corruption == null ? new AcquireResult.Missing()
                    : new AcquireResult.Failed(offlineFailure(ModelRenderTargetLoader.failure(corruption).failure())));
                existing = null;
            }
            start = existing == null;
            if (start) {
                existing = new Flight(lock, flightKey, request, currentLookup, scheduler.dispatch(priority), trace);
                if (!registerFlight(existing)) {
                    overflow = existing;
                }
            }
            flight = existing;
            var interest = new Interest(offline);
            if (!offline)
                flight.onlineInterests++;
            flight.interests.add(interest);
            lease = new ResourceLeaseImpl(this, flight, interest, request, currentLookup, content);
            if (!start) {
                reportReuse(trace, FLIGHT_REUSE, resourceKey);
                if (priority == WorkPriority.LOCAL_PLAYER)
                    promoteFlight(flight);
            }
        }
        if (overflow != null) {
            acceptOrEnqueue(overflow,
                new ModelRenderTargetLoader.LoadResult.Failed(new ResourceFailure(ResourceFailure.Kind.TRANSIENT,
                    new IllegalStateException("Resource in-flight capacity is full"))),
                null, requiredBootstrap, terminalOwner);
        } else if (start) {
            start(flight, loader, requiredBootstrap, terminalOwner);
        }
        return lease;
    }

    private boolean registerFlight(Flight flight) {
        var background = flight.dispatch.priority() == WorkPriority.BACKGROUND;
        if (pending.size() >= MAX_IN_FLIGHT || background && backgroundInFlight >= MAX_BACKGROUND_IN_FLIGHT) {
            return false;
        }
        pending.put(flight.flightKey, flight);
        if (background) {
            backgroundInFlight++;
        }
        return true;
    }

    private boolean removeFlight(Flight flight) {
        if (!pending.remove(flight.flightKey, flight)) {
            return false;
        }
        if (flight.dispatch.priority() == WorkPriority.BACKGROUND) {
            backgroundInFlight--;
        }
        return true;
    }

    private void promoteFlight(Flight flight) {
        if (flight.dispatch.priority() == WorkPriority.LOCAL_PLAYER) {
            return;
        }
        flight.dispatch.promoteLocalPlayer();
        if (flight.dispatch.priority() == WorkPriority.LOCAL_PLAYER) {
            backgroundInFlight--;
            var completion = flight.completion;
            if (completion != null && backgroundCompletions.remove(completion)) {
                localCompletions.addLast(completion);
            }
        }
    }

    /** Stop invalid pending work before another network phase can be accepted. Existing Ready leases are untouched. */
    public void cancelIneligible() {
        cancelFlights(flight -> !flight.currentLookup.isCurrent(flight.key.identity, flight.key.key, flight.request),
            "Render target no longer eligible");
    }

    public void clearSession(Object workOwner) {
        cancelFlights(flight -> flight.flightKey.workOwner == workOwner, "Resource session ended");
    }

    private void cancelFlights(java.util.function.Predicate<Flight> matches, String reason) {
        var cancellations = new ArrayList<Flight>();
        synchronized (lock) {
            for (var flight : pending.values()) {
                if (matches.test(flight))
                    cancellations.add(flight);
            }
            for (var queue : List.of(localCompletions, backgroundCompletions))
                for (var item : queue)
                    if (pending.get(item.flight.flightKey) != item.flight && matches.test(item.flight))
                        cancellations.add(item.flight);
            for (var flight : cancellations) {
                removeFlight(flight);
                removeCompletion(flight);
            }
        }
        cancellations.forEach(flight -> flight.cancel(new CancellationException(reason)));
    }

    public void tick() {
        processReleases();
        var limit = dispositionLimit.getAsInt();
        if (limit < 1) {
            throw new IllegalStateException("Model result disposition limit must be positive");
        }
        var disposedBackground = false;
        for (var disposed = 0; disposed < limit; disposed++) {
            final Completion completion;
            synchronized (lock) {
                var reserveBackground = !disposedBackground && disposed == limit - 1 && !backgroundCompletions.isEmpty()
                    && (limit > 1 || !lastDispositionBackground);
                boolean background = reserveBackground || localCompletions.isEmpty();
                completion = (background ? backgroundCompletions : localCompletions).pollFirst();
                if (completion != null) {
                    lastDispositionBackground = background;
                    disposedBackground |= background;
                    completion.flight.completion = null;
                }
            }
            if (completion == null) {
                break;
            }
            if (completion.guard != null && !completion.guard.claim()) {
                continue;
            }
            acceptTerminal(completion.flight, completion.outcome, completion.error, null);
        }
        evictUnused();
    }

    public int loadingCount() {
        synchronized (lock) {
            return pending.size();
        }
    }

    /** Observes a required bootstrap lease while its host drives initialization without ordinary ticks. */
    public void whenRequiredTerminal(ResourceLease lease, Consumer<AcquireResult> completion) {
        var owned = ownedLease(lease);
        var flight = owned.state.flight;
        if (flight == null)
            completion.accept(owned.readyResult());
        else
            flight.observe(completion);
    }

    @Override
    public void close() {
        var cancellations = new ArrayList<Flight>();
        var queued = new ArrayList<Completion>();
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            ready.clear();
            unused.clear();
            cancellations.addAll(pending.values());
            for (var flight : cancellations) {
                removeFlight(flight);
            }
            queued.addAll(localCompletions);
            queued.addAll(backgroundCompletions);
            localCompletions.clear();
            backgroundCompletions.clear();
            for (var completion : queued) {
                completion.flight.completion = null;
                cancellations.add(completion.flight);
            }
            for (LeaseState state; (state = releases.poll()) != null;) {
                state.detach();
            }
        }
        cancellations.forEach(flight -> flight.cancel(new CancellationException("Resource owner was closed")));
        queued.forEach(completion -> {
            if (completion.guard != null && completion.guard.claim()) {
                rejectCandidate(((ModelRenderTargetLoader.LoadResult.Ready)completion.outcome).candidate());
            }
        });
    }

    private void removeCompletion(Flight flight) {
        flight.probe.retired = true;
        var completion = flight.completion;
        if (completion != null) {
            completionQueue(flight).remove(completion);
            flight.completion = null;
        }
    }

    private void processReleases() {
        for (var count = 0; count < MAX_RELEASES_PER_TICK; count++) {
            var state = releases.poll();
            if (state == null)
                return;
            release(state);
        }
    }

    private void release(LeaseState state) {
        Flight cancellation = null;
        Flight downgrade = null;
        synchronized (lock) {
            var flight = state.flight;
            var entry = state.ready;
            if (flight != null && flight.interests.remove(state.interest)) {
                if (!state.interest.offline && --flight.onlineInterests == 0)
                    downgrade = flight;
                if (flight.result == PENDING && flight.interests.isEmpty()) {
                    removeFlight(flight);
                    removeCompletion(flight);
                    cancellation = flight;
                }
            } else if (entry != null)
                releaseReady(entry);
            state.detach();
        }
        if (cancellation != null)
            cancellation.cancel(new CancellationException("The last resource interest was released"));
        else if (downgrade != null)
            downgrade.withdrawNetwork();
    }

    private void releaseReady(ReadyEntry entry) {
        if (--entry.consumers == 0 && ready.get(entry.key) == entry) {
            if (entry.key.detached != null)
                ready.remove(entry.key);
            else {
                unused.put(entry.key, entry);
                evictUnused();
            }
        }
    }

    private final class FramePin implements Closeable {
        private ReadyEntry entry;

        FramePin(ReadyEntry entry) {
            this.entry = entry;
            entry.consumers++;
        }

        @Override
        public void close() {
            synchronized (lock) {
                var previous = entry;
                entry = null;
                if (previous != null)
                    releaseReady(previous);
            }
        }
    }

    private void evictUnused() {
        var limit = retentionCount.getAsInt();
        if (limit < 0) {
            throw new IllegalStateException("Unused model target limit cannot be negative");
        }
        synchronized (lock) {
            int evicted = 0;
            ReadyKey sample = null;
            while (unused.size() > limit) {
                var iterator = unused.entrySet().iterator();
                var eldest = iterator.next();
                if (sample == null)
                    sample = eldest.getKey();
                iterator.remove();
                ready.remove(eldest.getKey(), eldest.getValue());
                evicted++;
            }
            if (sample != null) {
                var origin = StorageTrace.current();
                var trace = origin == null ? ClientTrace.context() : origin;
                if (trace.enabled(TraceCategory.RESOURCE))
                    trace.count(READY_EVICT, evicted, sample::toString);
            }
        }
    }

    private static void reportReuse(TraceContext trace, TraceCounter column, ReadyKey key) {
        if (trace.enabled(TraceCategory.RESOURCE))
            trace.count(column, 1, key::toString);
    }

    private ResourceLeaseImpl ownedLease(ResourceLease lease) {
        if (!(lease instanceof ResourceLeaseImpl owned) || owned.cache != this) {
            throw new IllegalArgumentException("Unsupported resource lease");
        }
        return owned;
    }

    private void enqueueRelease(LeaseState state) {
        synchronized (lock) {
            if (closed)
                state.detach();
            else
                releases.add(state);
        }
    }

    private void start(Flight flight, Loader loader, boolean requiredBootstrap, Executor terminalOwner) {
        try (var ignored = StorageTrace.use(flight.trace)) {
            loader.load(flight,
                (outcome, error) -> acceptOrEnqueue(flight, outcome, error, requiredBootstrap, terminalOwner));
        } catch (Throwable failure) {
            acceptOrEnqueue(flight, null, failure, requiredBootstrap, terminalOwner);
            if (failure instanceof Error fatal && !(fatal instanceof OutOfMemoryError))
                throw fatal;
        }
    }

    private void acceptOrEnqueue(Flight flight, ModelRenderTargetLoader.LoadResult outcome, Throwable error,
        boolean requiredBootstrap, Executor terminalOwner) {
        CandidateGuard guard = null;
        if (outcome instanceof ModelRenderTargetLoader.LoadResult.Ready loaded) {
            guard = CandidateGuard.register(flight, () -> rejectCandidate(loaded.candidate()));
            if (guard == null) {
                return;
            }
        }
        if (requiredBootstrap && !flight.probe.getAsBoolean()) {
            dispatchRequiredTerminal(flight, outcome, error, terminalOwner, guard);
            return;
        }
        synchronized (lock) {
            if (!closed && !flight.probe.getAsBoolean()) {
                if (outcome == ModelRenderTargetLoader.LoadResult.Missing.INSTANCE)
                    flight.missingConfirmed = true;
                var completion = new Completion(flight, outcome, error, guard);
                flight.completion = completion;
                completionQueue(flight).addLast(completion);
                return;
            }
        }
        flight.cancel(new CancellationException("Resource owner was closed"));
        if (guard != null && guard.claim() && outcome instanceof ModelRenderTargetLoader.LoadResult.Ready loaded) {
            rejectCandidate(loaded.candidate());
        }
    }

    private ArrayDeque<Completion> completionQueue(Flight flight) {
        return flight.dispatch.priority() == WorkPriority.LOCAL_PLAYER ? localCompletions : backgroundCompletions;
    }

    private void dispatchRequiredTerminal(Flight flight, ModelRenderTargetLoader.LoadResult outcome, Throwable error,
        Executor terminalOwner, CandidateGuard guard) {
        try {
            terminalOwner.execute(() -> {
                if (guard == null || guard.claim()) {
                    acceptTerminal(flight, outcome, error, terminalOwner);
                }
            });
        } catch (RuntimeException dispatchFailure) {
            if (guard != null && !guard.claim()) {
                return;
            }
            if (outcome instanceof ModelRenderTargetLoader.LoadResult.Ready loaded) {
                rejectCandidate(loaded.candidate());
            }
            acceptTerminal(flight, null,
                new IllegalStateException("Failed to dispatch required resource terminal to its host", dispatchFailure),
                terminalOwner);
        }
    }

    private void acceptTerminal(Flight flight, ModelRenderTargetLoader.LoadResult outcome, Throwable error,
        @Nullable Executor terminalOwner) {
        if (error != null) {
            var cause = error;
            while (cause instanceof CompletionException && cause.getCause() != null) {
                cause = cause.getCause();
            }
            if (cause instanceof OutOfMemoryError || cause instanceof RejectedExecutionException) {
                finishFailure(flight, new ResourceFailure(ResourceFailure.Kind.TRANSIENT, cause));
            } else if ((cause instanceof AssetLoadException
                || cause instanceof CancellationException && !flight.isCancelled())) {
                finishFailure(flight, ModelRenderTargetLoader.failure(cause).failure());
            } else if (cause instanceof IOException) {
                finishFailure(flight, new ResourceFailure(ResourceFailure.Kind.TRANSIENT, cause));
            } else if (!(cause instanceof CancellationException && flight.isCancelled())) {
                finishContractViolation(flight, error);
            }
        } else if (outcome == ModelRenderTargetLoader.LoadResult.Missing.INSTANCE) {
            synchronized (lock) {
                removeFlight(flight);
            }
            flight.finish(new AcquireResult.Missing());
        } else if (outcome instanceof ModelRenderTargetLoader.LoadResult.Ready loaded) {
            finishSuccess(flight, loaded, terminalOwner);
        } else if (outcome instanceof ModelRenderTargetLoader.LoadResult.Failed failed) {
            finishFailure(flight, failed.failure());
        } else {
            finishContractViolation(flight, new NullPointerException("Resource loader returned a null outcome"));
        }
    }

    private void finishSuccess(Flight flight, ModelRenderTargetLoader.LoadResult.Ready loaded,
        @Nullable Executor terminalOwner) {
        var candidate = loaded.candidate();
        var resources = candidate.resources();
        // Context changes can rebuild the live set and notify the model service. Keep both outside the cache lock.
        boolean physical =
            resources != null || candidate.publishesTextures() && texturePublisher == HostTexturePublisher.production();
        boolean available = !physical || ClientRenderContext.check();
        long context = ClientRenderContext.generation();
        boolean deferred = false;
        ReadyEntry accepted = null;
        boolean adopted = false;
        Throwable lookupFailure = null;
        Throwable publicationFailure = null;
        synchronized (lock) {
            if (pending.get(flight.flightKey) == flight) {
                try {
                    if (flight.currentLookup.isCurrent(flight.key.identity, flight.key.key, flight.request) && available
                        && (resources == null || resources.eligible())) {
                        try {
                            var entry = ready.get(flight.key);
                            var generation =
                                entry == null && resources != null ? resources.publicationGeneration() : null;
                            if (entry == null && resources != null && generation == null) {
                                deferred = true;
                            } else {
                                if (entry == null) {
                                    try (var ignored = StorageTrace.use(flight.trace)) {
                                        entry = new ReadyEntry(flight.key, candidate.publish(texturePublisher), 0);
                                    }
                                    // Host registration may reenter the cache or reload the device.
                                    if (pending.get(flight.flightKey) != flight
                                        || !flight.currentLookup.isCurrent(flight.key.identity, flight.key.key,
                                            flight.request)
                                        || physical && !ClientRenderContext.current(context)
                                        || resources != null && generation != resources.publicationGeneration())
                                        throw new CancellationException("Model changed during host registration");
                                    var winner = ready.putIfAbsent(flight.key, entry);
                                    if (winner != null)
                                        entry = winner;
                                    else {
                                        adopted = true;
                                        if (resources != null)
                                            resources.published();
                                    }
                                }
                                unused.remove(flight.key);
                                entry.consumers += flight.interests.size();
                                for (var interest : flight.interests) {
                                    interest.state.attachReady(entry);
                                }
                                flight.interests.clear();
                                removeFlight(flight);
                                accepted = entry;
                            }
                        } catch (Throwable failure) {
                            removeFlight(flight);
                            if (adopted) {
                                ready.remove(flight.key);
                                unused.remove(flight.key);
                            }
                            publicationFailure = failure;
                        }
                    } else {
                        removeFlight(flight);
                    }
                } catch (Throwable failure) {
                    removeFlight(flight);
                    lookupFailure = failure;
                }
            }
        }
        if (physical && !adopted)
            ClientRenderContext.check();
        if (deferred) {
            deferPublication(flight, loaded, resources, terminalOwner);
            return;
        }
        if (accepted != null) {
            if (adopted)
                ResourceTrace.info(flight.trace, "target_load", flight.key, "published");
            else
                rejectCandidate(candidate);
            flight.finish(new AcquireResult.Ready(accepted.target));
            return;
        }
        rejectCandidate(candidate);
        var resourceFailure = publicationFailure instanceof OutOfMemoryError ? publicationFailure
            : lookupFailure instanceof OutOfMemoryError ? lookupFailure : null;
        var cause = resourceFailure != null ? resourceFailure
            : publicationFailure != null
                ? new IllegalStateException("Model texture publication failed", publicationFailure)
                : lookupFailure == null ? new CancellationException("Resource flight was no longer current")
                    : new IllegalStateException("Resource current lookup failed", lookupFailure);
        flight.finish(new AcquireResult.Failed(
            new ResourceFailure(resourceFailure != null || publicationFailure instanceof CancellationException
                || lookupFailure == null && publicationFailure == null ? ResourceFailure.Kind.TRANSIENT
                    : ResourceFailure.Kind.DETERMINISTIC,
                cause)));
        if (lookupFailure != null && resourceFailure == null) {
            contractViolationReporter.accept(cause);
        }
    }

    private void deferPublication(Flight flight, ModelRenderTargetLoader.LoadResult.Ready loaded,
        EffectResources resources, @Nullable Executor terminalOwner) {
        var guard = CandidateGuard.register(flight, () -> rejectCandidate(loaded.candidate()));
        if (guard == null)
            return;
        boolean waiting = resources.whenReady(() -> {
            if (guard.claim())
                acceptOrEnqueue(flight, loaded, null, terminalOwner != null, terminalOwner);
        });
        if (!waiting && guard.claim()) {
            rejectCandidate(loaded.candidate());
            finishFailure(flight, new ResourceFailure(ResourceFailure.Kind.TRANSIENT,
                new CancellationException("Effect preparation closed")));
        }
    }

    private void rejectCandidate(ModelRenderTargetLoader.ModelCandidate candidate) {
        try {
            candidate.reject(rejectedTargetCloser);
        } catch (Throwable error) {
            contractViolationReporter
                .accept(new IllegalStateException("Failed to dispose rejected model candidate", error));
        }
    }

    private void finishFailure(Flight flight, ResourceFailure failure) {
        synchronized (lock) {
            removeFlight(flight);
        }
        if (failure.cause() == flight.offlineCorruption)
            failure = offlineFailure(failure);
        flight.finish(new AcquireResult.Failed(failure));
    }

    private static ResourceFailure offlineFailure(ResourceFailure failure) {
        return new ResourceFailure(failure.kind(), failure.cause(), true);
    }

    private void finishContractViolation(Flight flight, Throwable cause) {
        var violation = new IllegalStateException("Resource loader violated its outcome contract", cause);
        synchronized (lock) {
            removeFlight(flight);
        }
        flight.finish(new AcquireResult.Failed(new ResourceFailure(ResourceFailure.Kind.DETERMINISTIC, violation)));
        contractViolationReporter.accept(violation);
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("Resource cache is closed");
        }
    }

    private static void reportContractViolation(Throwable error) {
        YesSteveModel.LOGGER.error("Model render target loader contract violation", error);
    }

    @FunctionalInterface
    public interface Loader {
        void load(FlightWork work, BiConsumer<ModelRenderTargetLoader.LoadResult, Throwable> completion);
    }

    public interface FlightWork extends RemoteModelContent.NetworkAuthority {
        BooleanSupplier cancelled();

        ClientResourceScheduler.Dispatch dispatch();

        void onCancel(Runnable action);
    }

    /**
     * Answers the current qualification of a new acquisition or publication. The callback can run under the cache
     * monitor and must not wait for work that needs that monitor. It observes changing membership and policy;
     * established immutable content guarantees remain trusted.
     */
    @FunctionalInterface
    public interface CurrentLookup {
        boolean isCurrent(ModelFileIdentity identity, RenderTargetKey key, ResourceRequest request);
    }

    private static final class ResourceLeaseImpl implements ResourceLease {
        private final ModelRenderTargetCache cache;
        private final LeaseState state;
        private final Cleaner.Cleanable cleanable;
        private ResourceRequest originalRequest;
        private CurrentLookup currentLookup;
        private Runnable onDelivery;

        private ResourceLeaseImpl(ModelRenderTargetCache cache, Flight flight, Interest interest,
            ResourceRequest originalRequest, CurrentLookup currentLookup, ModelContent content) {
            this.cache = cache;
            this.originalRequest = originalRequest;
            this.currentLookup = currentLookup;
            onDelivery = content instanceof RemoteModelContent remote ? remote::recordDelivery : null;
            state = new LeaseState(cache, flight, interest);
            interest.state = state;
            cleanable = CleanerUtil.ref(this, state, LeaseState::release);
        }

        private ResourceLeaseImpl(ModelRenderTargetCache cache, ReadyEntry ready, ResourceRequest originalRequest,
            CurrentLookup currentLookup, ModelContent content) {
            this.cache = cache;
            this.originalRequest = originalRequest;
            this.currentLookup = currentLookup;
            onDelivery = content instanceof RemoteModelContent remote ? remote::recordDelivery : null;
            state = new LeaseState(cache, ready);
            cleanable = CleanerUtil.ref(this, state, LeaseState::release);
        }

        @Override
        public ModelResourcePurpose purpose() {
            requireOpen();
            var key = state.ready == null ? state.flight.key : state.ready.key;
            return key.key.purpose();
        }

        @Override
        public AcquireResult poll() {
            return state.released.get() ? new AcquireResult.Ended() : readyResult();
        }

        @Override
        public void recordDelivery() {
            if (onDelivery != null && !state.released.get() && state.ready != null) {
                var recording = onDelivery;
                onDelivery = null;
                recording.run();
            }
        }

        private AcquireResult readyResult() {
            var entry = state.ready;
            return entry != null ? new AcquireResult.Ready(entry.target) : state.flight.result;
        }

        @Override
        public @Nullable Closeable retainForFrame(ModelRenderTarget expected) {
            synchronized (cache.lock) {
                var entry = state.ready;
                if (cache.closed || state.released.get() || entry == null || entry.target != expected
                    || originalRequest.purpose().isGui() || entry.key.detached != null)
                    return null;
                return cache.new FramePin(entry);
            }
        }

        @Override
        public boolean isCurrent(ResourceRequest request) {
            if (state.released.get())
                return false;
            var key = state.ready == null ? state.flight.key : state.ready.key;
            return originalRequest.bakeProfile().equals(request.bakeProfile())
                && originalRequest.modelId().equals(request.modelId()) && originalRequest.purpose() == request.purpose()
                && originalRequest.expressionBinding().equals(request.expressionBinding())
                && currentLookup.isCurrent(key.identity, key.key, request);
        }

        @Override
        public void cancelPending() {
            close();
        }

        @Override
        public void close() {
            if (state.released.compareAndSet(false, true))
                cache.release(state);
            cleanable.clean();
            onDelivery = null;
            originalRequest = null;
            currentLookup = null;
        }

        private void requireOpen() {
            if (state.released.get() || originalRequest == null) {
                throw new IllegalStateException("Resource lease is closed");
            }
        }
    }

    private static final class LeaseState {
        private ModelRenderTargetCache cache;
        private Flight flight;
        private Interest interest;
        private ReadyEntry ready;
        private final AtomicBoolean released = new AtomicBoolean();

        private LeaseState(ModelRenderTargetCache cache, Flight flight, Interest interest) {
            this.cache = cache;
            this.flight = flight;
            this.interest = interest;
        }

        private LeaseState(ModelRenderTargetCache cache, ReadyEntry ready) {
            this.cache = cache;
            this.ready = ready;
        }

        private synchronized void attachReady(ReadyEntry entry) {
            ready = entry;
            flight = null;
            interest = null;
        }

        private void release() {
            final ModelRenderTargetCache owner;
            synchronized (this) {
                if (!released.compareAndSet(false, true))
                    return;
                owner = cache;
            }
            if (owner != null)
                owner.enqueueRelease(this);
        }

        private synchronized void detach() {
            cache = null;
            flight = null;
            interest = null;
            ready = null;
        }
    }

    // Read probes can outlive their flight. A captured Flight would also retain its terminal Ready result.
    private static final class ReadProbe implements BooleanSupplier {
        volatile boolean retired;
        volatile boolean cancelled;

        @Override
        public boolean getAsBoolean() {
            return retired || cancelled;
        }
    }

    private static final class Flight implements FlightWork {
        private final Object admissionLock;
        private final FlightKey flightKey;
        private boolean missingConfirmed;
        private final ReadyKey key;
        private final ResourceRequest request;
        private final CurrentLookup currentLookup;
        private volatile int onlineInterests;
        private volatile AssetLoadException offlineCorruption;
        private final Object networkLock = new Object();
        private Runnable withdraw;
        private final ClientResourceScheduler.Dispatch dispatch;
        private final TraceContext trace;
        private Completion completion;
        private final ReadProbe probe = new ReadProbe();
        // The cache monitor serializes every interest access, including Ready publication.
        private final Set<Interest> interests = Collections.newSetFromMap(new IdentityHashMap<>());
        private final Set<AutoCloseable> cancellationActions = Collections.newSetFromMap(new IdentityHashMap<>());
        private Consumer<AcquireResult> observer;
        private volatile AcquireResult result = PENDING;
        private boolean terminalState;

        private Flight(Object admissionLock, FlightKey key, ResourceRequest request, CurrentLookup currentLookup,
            ClientResourceScheduler.Dispatch dispatch, TraceContext trace) {
            this.trace = trace;
            this.admissionLock = admissionLock;
            this.flightKey = key;
            this.key = key.readyKey;
            this.request = request;
            this.currentLookup = currentLookup;
            this.dispatch = dispatch;
        }

        @Override
        public BooleanSupplier cancelled() {
            return probe;
        }

        @Override
        public ClientResourceScheduler.Dispatch dispatch() {
            return dispatch;
        }

        @Override
        public void onCancel(Runnable action) {
            guard(action::run);
        }

        @Override
        public boolean canRecoverCorruption(AssetLoadException failure) {
            synchronized (admissionLock) {
                if (onlineInterests > 0)
                    return true;
                offlineCorruption = failure;
                return false;
            }
        }

        @Override
        public void recordOfflineCorruption(AssetLoadException failure) {
            synchronized (admissionLock) {
                offlineCorruption = failure;
            }
        }

        @Override
        public void startNetwork(Supplier<Runnable> start, Runnable missing) {
            synchronized (networkLock) {
                synchronized (admissionLock) {
                    if (onlineInterests == 0 || probe.getAsBoolean()) {
                        // Seal the disk result before a new admission can join a completed probe.
                        missing.run();
                        return;
                    }
                }
                withdraw = start.get();
            }
        }

        private void withdrawNetwork() {
            synchronized (networkLock) {
                if (onlineInterests == 0 && withdraw != null) {
                    withdraw.run();
                    withdraw = null;
                }
            }
        }

        private void observe(Consumer<AcquireResult> completion) {
            AcquireResult current;
            synchronized (this) {
                current = result;
                if (current == PENDING) {
                    observer = observer == null ? completion : observer.andThen(completion);
                    return;
                }
            }
            completion.accept(current);
        }

        private boolean isCancelled() {
            return probe.cancelled;
        }

        private Closeable guard(AutoCloseable action) {
            Objects.requireNonNull(action, "action");
            synchronized (this) {
                if (!terminalState) {
                    cancellationActions.add(action);
                    return () -> {
                        synchronized (Flight.this) {
                            cancellationActions.remove(action);
                        }
                    };
                }
            }
            if (isCancelled()) {
                close(action);
            }
            return null;
        }

        private void cancel(CancellationException cause) {
            final ArrayList<AutoCloseable> actions;
            synchronized (this) {
                if (terminalState) {
                    return;
                }
                terminalState = true;
                probe.cancelled = true;
                actions = new ArrayList<>(cancellationActions);
                cancellationActions.clear();
            }
            actions.forEach(Flight::close);
            var failed = new AcquireResult.Failed(new ResourceFailure(ResourceFailure.Kind.TRANSIENT, cause));
            notifyResult(failed);
        }

        private void finish(AcquireResult outcome) {
            synchronized (this) {
                if (terminalState) {
                    return;
                }
                terminalState = true;
                cancellationActions.clear();
            }
            notifyResult(outcome);
        }

        private void notifyResult(AcquireResult outcome) {
            Consumer<AcquireResult> completion;
            synchronized (this) {
                result = outcome;
                completion = observer;
                observer = null;
            }
            if (completion != null)
                completion.accept(outcome);
        }

        private static void close(AutoCloseable action) {
            try {
                action.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static final class ReadyEntry {
        private final ReadyKey key;
        private final ModelRenderTarget target;
        private int consumers;

        private ReadyEntry(ReadyKey key, ModelRenderTarget target, int consumers) {
            this.key = key;
            this.target = target;
            this.consumers = consumers;
        }
    }

    private record Completion(Flight flight, ModelRenderTargetLoader.LoadResult outcome, Throwable error,
        CandidateGuard guard) {
    }

    private static final class CandidateGuard {
        private final Runnable disposer;
        private final AtomicBoolean available = new AtomicBoolean(true);
        private Closeable registration;

        private CandidateGuard(Runnable disposer) {
            this.disposer = disposer;
        }

        private static CandidateGuard register(Flight flight, Runnable disposer) {
            var guard = new CandidateGuard(disposer);
            var registration = flight.guard(guard::cancel);
            if (registration == null) {
                guard.cancel();
                return null;
            }
            guard.registration = registration;
            return guard;
        }

        private boolean claim() {
            registration.close();
            return available.compareAndSet(true, false);
        }

        private void cancel() {
            if (available.compareAndSet(true, false)) {
                disposer.run();
            }
        }
    }

    private record ReadyKey(ModelFileIdentity identity, RenderTargetKey key, CacheRegion region, Object detached) {
        private ReadyKey {
            Objects.requireNonNull(identity, "identity");
            Objects.requireNonNull(key, "key");
        }

        @Override
        public String toString() {
            return identity.containerId() + "/" + key.targetId() + "/" + key.purpose() + "/" + key.role() + " texture="
                + key.selectedTexture();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof ReadyKey value && identity.equals(value.identity) && key.equals(value.key)
                && region == value.region && detached == value.detached;
        }

        @Override
        public int hashCode() {
            return 31 * (31 * (31 * identity.hashCode() + key.hashCode()) + System.identityHashCode(region))
                + System.identityHashCode(detached);
        }
    }

    private record FlightKey(ReadyKey readyKey, Object workOwner) {
        @Override
        public boolean equals(Object other) {
            return other instanceof FlightKey value && workOwner == value.workOwner && readyKey.equals(value.readyKey);
        }

        @Override
        public int hashCode() {
            return 31 * readyKey.hashCode() + System.identityHashCode(workOwner);
        }
    }

    private static final class Interest {
        private final boolean offline;

        private Interest(boolean offline) {
            this.offline = offline;
        }

        private LeaseState state;
    }
}
