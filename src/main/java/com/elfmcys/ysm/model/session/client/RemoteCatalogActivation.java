package com.elfmcys.ysm.model.session.client;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CancellationException;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogEntry;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.model.catalog.content.CatalogContentBinding;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexEntry;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexSnapshot;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.catalog.source.SourceObservation;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.session.client.state.ActivationFailure;
import com.elfmcys.ysm.model.session.client.state.ActivationSnapshot;
import com.elfmcys.ysm.model.session.client.state.PublicationEntry;
import java.io.IOException;
import java.nio.file.FileSystemException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jetbrains.annotations.Nullable;

/** The main thread advances probe, transfer and metadata admission; workers never wait for network input. */
public final class RemoteCatalogActivation implements AutoCloseable {
    private final Supplier<CatalogIndexSnapshot> localIndex;
    private final RemoteMetadataStore store;
    private final RemoteMetadataFetcher fetcher;
    private final Executor workers;
    private CatalogSnapshot active;
    private Batch batch;
    private boolean closed;

    public RemoteCatalogActivation(Supplier<CatalogIndexSnapshot> localIndex, CatalogSnapshot active,
        RemoteMetadataStore store, RemoteMetadataFetcher fetcher, Executor workers) {
        this.localIndex = localIndex;
        this.active = active;
        this.store = store;
        this.fetcher = fetcher;
        this.workers = workers;
    }

    public void activate(ActivationSnapshot base) {
        activate(base, StorageTrace.current());
    }

    public void activate(ActivationSnapshot base, TraceContext trace) {
        if (closed)
            throw new IllegalStateException("Remote activation is closed");
        if (batch != null) {
            if (batch.matches(base)) {
                batch.base = base;
                return;
            }
            batch.finish("replaced");
        }
        var next = new Batch(base, trace);
        batch = next;
        var pending = next.pending();
        var local = active;
        if (!pending.isEmpty()) {
            var index = localIndex.get();
            dispatch(next, outcome -> {
                for (var entry : pending) {
                    if (next.retired)
                        return;
                    try {
                        probe(outcome, entry, index, local);
                    } catch (Exception failure) {
                        outcome.states.put(entry.modelId(), failure(entry, failure));
                    }
                }
            });
        } else {
            next.offer(new Outcome());
        }
    }

    /** Advances at most one completed worker or network stage. Null means there is no terminal publication. */
    public @Nullable ActivationSnapshot poll() {
        var current = batch;
        if (current == null)
            return null;
        if (current.transfer != null) {
            if (!current.transfer.isDone())
                return null;
            var transfer = current.transfer;
            current.transfer = null;
            try {
                transfer.join();
                dispatch(current, outcome -> {
                    for (var entry : current.missing) {
                        if (current.retired)
                            return;
                        var prefix = current.prefixes.get(entry.identity());
                        if (prefix == null)
                            throw new IllegalStateException("Metadata action omitted an exact prefix");
                        try {
                            outcome.ready(entry, store.commitMetadataPrefix(entry.identity(),
                                ArrayBuffer.borrow(prefix), entry.path().value()), null, true);
                        } catch (IOException | RuntimeException failure) {
                            outcome.states.put(entry.modelId(), failure(entry, failure));
                        }
                    }
                });
                return null;
            } catch (RuntimeException failure) {
                current.failMissing(failure);
            }
        } else {
            var outcome = current.take();
            if (outcome == null)
                return null;
            current.results.merge(outcome);
            if (outcome.error != null) {
                if (outcome.error instanceof Error fatal) {
                    current.finish("failed");
                    batch = null;
                    throw fatal;
                }
                current.pending().stream().filter(entry -> !current.results.states.containsKey(entry.modelId()))
                    .forEach(entry -> current.results.states.put(entry.modelId(), failure(entry, outcome.error)));
            }
            if (!outcome.missing.isEmpty() && outcome.error == null) {
                current.missing = outcome.missing;
                var identities = current.missing.stream().map(PublicationEntry::identity).distinct()
                    .sorted(Comparator.comparing(ModelFileIdentity::containerId)).toList();
                try {
                    current.transfer = fetcher.fetchMetadata(identities, (identity, prefix) -> {
                        var bytes = new byte[prefix.size()];
                        prefix.nio().get(bytes);
                        current.prefixes.put(identity, bytes);
                    });
                    return null;
                } catch (RuntimeException failure) {
                    current.failMissing(failure);
                }
            }
        }
        var states = new LinkedHashMap<>(current.base.entries());
        current.results.states.forEach((id, state) -> {
            var entry = current.base.publication().entries().get(id);
            if (state instanceof ActivationSnapshot.Ready ready)
                states.put(id, new ActivationSnapshot.Ready(entry, ready.record()));
            else if (state instanceof ActivationSnapshot.Failed failed)
                states.put(id, new ActivationSnapshot.Failed(entry, failed.failure()));
        });
        try {
            var result = new ActivationSnapshot(current.base.publication(), states);
            current.results.owned.clear();
            active = CatalogSnapshot.empty();
            current.report("completed");
            return result;
        } finally {
            current.close();
            batch = null;
        }
    }

    private void dispatch(Batch target, Consumer<Outcome> action) {
        try {
            workers.execute(() -> {
                var outcome = new Outcome();
                try (var ignored = StorageTrace.bind(target.trace)) {
                    if (!target.retired)
                        action.accept(outcome);
                } catch (Throwable failure) {
                    outcome.error = failure;
                }
                target.offer(outcome);
            });
        } catch (RuntimeException rejected) {
            var outcome = new Outcome();
            outcome.error = AssetLoadException.access("Metadata worker unavailable", rejected);
            target.offer(outcome);
        }
    }

    private void probe(Outcome outcome, PublicationEntry entry, CatalogIndexSnapshot index, CatalogSnapshot local)
        throws IOException {
        var previous = local.byModelId().get(entry.modelId());
        if (previous != null && entry.identity().equals(previous.binding().content().representation().identity())) {
            outcome.ready(entry, previous.binding().content(), previous.source(), false);
            return;
        }
        var candidates = index.findCandidates(entry.identity());
        for (var candidate : candidates) {
            if (candidate.identity().equals(entry.identity()) && open(outcome, entry, candidate))
                return;
        }
        if (entry.modelId().isHash()) {
            if (previous != null && previous.binding().content() instanceof ManagedContainer) {
                outcome.ready(entry, previous.binding().content(), previous.source(), false);
                return;
            }
            for (var candidate : candidates) {
                if (!candidate.identity().equals(entry.identity()) && open(outcome, entry, candidate))
                    return;
            }
        }
        var cached = store.probeMetadata(entry.identity(), entry.path().value()).orElse(null);
        if (cached != null)
            outcome.ready(entry, cached, null, true);
        else
            outcome.missing.add(entry);
    }

    private static boolean open(Outcome outcome, PublicationEntry entry, CatalogIndexEntry candidate)
        throws AssetLoadException {
        var content = openCandidate(candidate);
        if (content == null)
            return false;
        outcome.ready(entry, content, candidate.source(), true);
        return true;
    }

    private static ManagedContainer openCandidate(CatalogIndexEntry candidate) throws AssetLoadException {
        try {
            return ManagedContainer.openIndexed(candidate);
        } catch (AssetLoadException failure) {
            if (failure.reason() == AssetLoadException.Reason.ACCESS) {
                throw failure;
            }
            return null;
        } catch (FileSystemException | SecurityException access) {
            throw AssetLoadException.access("Failed to access local model candidate: " + candidate.backingFile(),
                access);
        } catch (IOException | RuntimeException invalidContent) {
            return null;
        }
    }

    private static CatalogRecord record(PublicationEntry entry, ModelContent content,
        @Nullable SourceObservation source) {
        var location = CatalogLocation.parse(entry.path().value());
        var binding = new CatalogContentBinding(entry.modelId(), content);
        var presentation = new CatalogRecord(location, binding).entry().presentation();
        return new CatalogRecord(new CatalogEntry(entry.modelId(), entry.path(), entry.access(), presentation),
            location, binding, source);
    }

    private static ActivationSnapshot.Failed failed(PublicationEntry entry, AssetLoadException.Reason reason,
        Throwable failure) {
        YesSteveModel.LOGGER.warn("Remote catalog activation failed location={}", entry.path().value(), failure);
        var kind = reason == AssetLoadException.Reason.ACCESS ? ActivationFailure.Kind.TRANSIENT_ACCESS
            : ActivationFailure.Kind.DETERMINISTIC_CONTENT;
        return new ActivationSnapshot.Failed(entry, new ActivationFailure(kind,
            reason == AssetLoadException.Reason.ACCESS ? "Source is inaccessible" : "Content validation failed"));
    }

    private static ActivationSnapshot.Failed failure(PublicationEntry entry, Throwable error) {
        while (error instanceof CompletionException && error.getCause() != null)
            error = error.getCause();
        if (error instanceof Error fatal)
            throw fatal;
        var reason = error instanceof AssetLoadException asset ? asset.reason()
            : error instanceof FileSystemException || error instanceof SecurityException
                || error instanceof CancellationException ? AssetLoadException.Reason.ACCESS
                    : AssetLoadException.Reason.CONTENT;
        return failed(entry, reason, error);
    }

    @Override
    public void close() {
        closed = true;
        active = CatalogSnapshot.empty();
        if (batch != null) {
            batch.finish("cancelled");
            batch = null;
        }
    }

    private static final class Batch implements AutoCloseable {
        private ActivationSnapshot base;
        private final StorageTrace.Origin trace;
        private final Outcome results = new Outcome();
        private List<PublicationEntry> missing = List.of();
        private final Map<ModelFileIdentity, byte[]> prefixes = new ConcurrentHashMap<>();
        private CompletableFuture<Void> transfer;
        private volatile boolean retired;
        private Outcome arrived;

        private Batch(ActivationSnapshot base, TraceContext trace) {
            this.base = base;
            this.trace = trace == null ? null : new StorageTrace.Origin(trace, true);
        }

        private void finish(String outcome) {
            close();
            report(outcome);
        }

        private void report(String outcome) {
            if (trace != null && trace.enabled()) {
                var failed =
                    results.states.values().stream().filter(ActivationSnapshot.Failed.class::isInstance).count();
                trace.direct("catalog_activation outcome=" + outcome + " entries=" + base.entries().size()
                    + " resolved=" + results.states.size() + " failed=" + failed);
            }
        }

        private List<PublicationEntry> pending() {
            return base.entries().values().stream().filter(ActivationSnapshot.Pending.class::isInstance)
                .map(ActivationSnapshot.State::publication).toList();
        }

        private boolean matches(ActivationSnapshot next) {
            if (!base.entries().keySet().equals(next.entries().keySet()))
                return false;
            return next.entries().entrySet().stream().allMatch(value -> {
                var previous = base.entries().get(value.getKey());
                return value.getValue().getClass() == previous.getClass()
                    && value.getValue().publication().sameContent(previous.publication());
            });
        }

        private void failMissing(Throwable error) {
            missing.forEach(entry -> results.states.put(entry.modelId(), failure(entry, error)));
        }

        private synchronized void offer(Outcome outcome) {
            if (retired)
                outcome.close();
            else
                arrived = outcome;
        }

        private synchronized Outcome take() {
            var result = arrived;
            arrived = null;
            return result;
        }

        @Override
        public void close() {
            synchronized (this) {
                retired = true;
                if (arrived != null) {
                    arrived.close();
                    arrived = null;
                }
            }
            if (transfer != null)
                transfer.cancel(false);
            results.close();
        }
    }

    private static final class Outcome {
        private final Map<ModelId, ActivationSnapshot.State> states = new LinkedHashMap<>();
        private final List<PublicationEntry> missing = new ArrayList<>();
        private final List<ModelContent> owned = new ArrayList<>();
        private Throwable error;

        private void ready(PublicationEntry entry, ModelContent content, SourceObservation source, boolean exclusive) {
            try {
                states.put(entry.modelId(), new ActivationSnapshot.Ready(entry, record(entry, content, source)));
                if (exclusive)
                    owned.add(content);
            } catch (RuntimeException | Error failure) {
                if (exclusive)
                    content.representation().close();
                throw failure;
            }
        }

        private void merge(Outcome next) {
            states.putAll(next.states);
            owned.addAll(next.owned);
            next.owned.clear();
        }

        private void close() {
            owned.forEach(content -> content.representation().close());
            owned.clear();
        }
    }
}
