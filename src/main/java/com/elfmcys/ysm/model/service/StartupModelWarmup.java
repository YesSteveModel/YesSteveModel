package com.elfmcys.ysm.model.service;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.model.catalog.ReloadableModelCatalog;
import com.elfmcys.ysm.model.session.client.ClientCatalogProjection;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot.SelectionResolution;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.domain.RenderTargetIds;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.ClientModelRenderTargetManager;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.model.storage.PlayerPreferences;
import com.elfmcys.ysm.model.storage.PlayerPreferences.LocalSelection;
import com.elfmcys.ysm.model.storage.StorageQuery;
import com.elfmcys.ysm.natives.storage.StorageResult;
import com.elfmcys.ysm.network.session.SessionMode;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.client.player.AbstractClientPlayer;

/**
 * Owns one optional preparation opportunity after required service publication.
 *
 * <p>
 * Execution: the published service serializes tick and close on its owner window. Catalog callbacks only invalidate the
 * next tick's observation; construction starts no work.
 *
 * <p>
 * Ownership: closes only its query, subscription and independent resource lease. Ready releases this use into the
 * ordinary cache without waiting for persistence or retaining the target until world entry.
 *
 * <p>
 * Seam: implements [startup warmup](docs/architecture/runtime/overview.md#启动模型一次性预热).
 */
final class StartupModelWarmup implements AutoCloseable {
    record HostState(boolean playerPresent, boolean hasActiveSession, boolean isRemoteSession, SessionMode mode,
        UUID playerId) {
    }

    interface Inputs {
        AutoCloseable subscribe(Runnable changed);

        CatalogSnapshot catalog();

        boolean permitsRendering(LocalSelection selection);

        StorageQuery<LocalSelection> readSelection(UUID playerId);

        /** Returns null when the current projection denies local acquisition; never fetches remotely. */
        ResourceLease acquire(LocalSelection selection, Object owner);
    }

    record ClientInputs(ReloadableModelCatalog local, PlayerPreferences preferences, ClientCatalogProjection projection,
        ClientModelRenderTargetManager resources, TraceContext trace) implements Inputs {
        @Override
        public AutoCloseable subscribe(Runnable changed) {
            return local.subscribe(changed);
        }

        @Override
        public CatalogSnapshot catalog() {
            return local.current();
        }

        @Override
        public boolean permitsRendering(LocalSelection selection) {
            return projection.snapshot().permitsRendering(selection.identity());
        }

        @Override
        public StorageQuery<LocalSelection> readSelection(UUID playerId) {
            try (var ignored = StorageTrace.use(trace)) {
                return preferences.readSelection(playerId);
            }
        }

        @Override
        public ResourceLease acquire(LocalSelection selection, Object owner) {
            var entry = projection.snapshot().find(selection.identity()).orElse(null);
            if (entry == null || !entry.hasLocalSource())
                return null;
            var request = resources.request(selection.identity(), RenderTargetIds.PLAYER, selection.texture(),
                ModelResourcePurpose.FULL, AbstractClientPlayer.class);
            if (!resources.permitsAcquisition(request))
                return null;
            return resources.getOrStartWarmup(request, owner, trace);
        }
    }

    private enum State {
        NEW, WAITING, LOADING, DONE, CLOSED
    }

    private final Supplier<HostState> host;
    private final Inputs inputs;
    private final Consumer<Throwable> failures;
    private State state = State.NEW;
    private HostState initialHost;
    private AutoCloseable subscription;
    private CatalogUpdate catalogUpdate;
    private StorageQuery<LocalSelection> query;
    private LocalSelection selection;
    private ResourceLease lease;
    private Object workOwner;
    private boolean handedOver;
    private boolean builtinTarget;

    private static final class CatalogUpdate {
        private boolean pending;

        private void markPending() {
            pending = true;
        }
    }

    StartupModelWarmup(Supplier<HostState> host, Inputs inputs, Consumer<Throwable> failures) {
        this.host = host;
        this.inputs = inputs;
        this.failures = failures;
    }

    void textureLimitChanged() {
        if (state == State.WAITING)
            catalogUpdate.markPending();
    }

    void tick() {
        if (state == State.DONE || state == State.CLOSED)
            return;
        try {
            if (state == State.NEW)
                begin();
            if (state == State.WAITING)
                awaitTarget();
            if (state == State.LOADING) {
                var current = host.get();
                if (!sameAccountAndMode(current) || current.isRemoteSession()
                    || (current.hasActiveSession() || current.playerPresent()) && !handedOver) {
                    finish(State.DONE);
                    return;
                }
                var result = lease.poll();
                if (!(result instanceof AcquireResult.Pending)) {
                    finish(State.DONE);
                    if (result instanceof AcquireResult.Failed failed)
                        report(failed.failure().cause());
                }
            }
        } catch (Throwable failure) {
            try {
                finish(State.DONE);
            } catch (Throwable closeFailure) {
                if (closeFailure != failure)
                    failure.addSuppressed(closeFailure);
            }
            report(failure);
        }
    }

    private void begin() {
        initialHost = host.get();
        if (initialHost.playerPresent() || initialHost.hasActiveSession()) {
            finish(State.DONE);
            return;
        }
        state = State.WAITING;
        // Inline replay and callbacks already selected at close only touch this wait's marker.
        catalogUpdate = new CatalogUpdate();
        subscription = inputs.subscribe(catalogUpdate::markPending);
        if (initialHost.mode() != SessionMode.LOCAL) {
            builtinTarget = true;
            return;
        }
        try {
            query = inputs.readSelection(initialHost.playerId());
        } catch (Throwable failure) {
            if (cancelled(failure))
                finish(State.DONE);
            else {
                report(failure);
                builtinTarget = true;
            }
        }
    }

    private void awaitTarget() {
        if (!eligible(initialHost, host.get())) {
            finish(State.DONE);
            return;
        }
        if (query != null) {
            var completion = query.poll();
            if (completion == null)
                return;
            query.close();
            query = null;
            if (completion.closed() || cancelled(completion.failure())
                || completion.result() != null && (completion.result().outcome() == StorageResult.Outcome.CANCELLED
                    || completion.result().failure() == StorageResult.Failure.CANCELLED)) {
                finish(State.DONE);
                return;
            }
            var result = completion.result();
            if (completion.failure() != null || !result.succeeded()) {
                report(completion.failure() != null ? completion.failure()
                    : new IllegalStateException("Startup Local selection read failed: " + result));
                builtinTarget = true;
            } else if (result.rows().isEmpty())
                builtinTarget = true;
            else {
                selection = result.rows().get(0);
                if (selection.identity().isIntrinsicDefault()) {
                    finish(State.DONE);
                    return;
                }
            }
            catalogUpdate.pending = true;
        }
        if (!catalogUpdate.pending)
            return;
        catalogUpdate.pending = false;
        var catalog = inputs.catalog();
        var target = selection;
        if (builtinTarget) {
            var identity = catalog.resolve(CatalogLocation.BUILTIN_DEFAULT).orElse(null);
            if (identity == null)
                return;
            target = new LocalSelection(PublishedModelId.model(identity), "");
        } else {
            var saved = (PublishedModelId.Model)target.identity();
            var resolution = catalog.resolveSelection(saved.hash(), target.location());
            if (resolution instanceof SelectionResolution.Missing)
                return;
            if (resolution instanceof SelectionResolution.Replacement replacement) {
                var recovered = SelectionTarget.recovered(replacement.record(), target.texture());
                target = new LocalSelection(recovered.identity(), recovered.texture(), replacement.record().location());
            }
        }

        // Keep the one preparation opportunity for a new publication or limit, without polling a rejected target.
        if (!inputs.permitsRendering(target))
            return;
        var expectedHost = initialHost;
        // Consume the opportunity before external cleanup or acquisition can fail or notify again.
        finish(State.DONE);
        if (!eligible(expectedHost, host.get()))
            return;
        initialHost = expectedHost;
        workOwner = new Object();
        lease = inputs.acquire(target, workOwner);
        if (lease != null)
            state = State.LOADING;
        else
            finish(State.DONE);
    }

    private static boolean eligible(HostState expected, HostState current) {
        return !current.playerPresent() && !current.hasActiveSession() && current.mode() == expected.mode()
            && current.playerId().equals(expected.playerId());
    }

    Object beginSession(boolean remote) {
        if (state != State.LOADING) {
            if (state == State.WAITING || state == State.NEW)
                finish(State.DONE);
            return null;
        }
        if (remote || handedOver || !sameAccountAndMode(host.get())
            || !(lease.poll() instanceof AcquireResult.Pending)) {
            finish(State.DONE);
            return null;
        }
        handedOver = true;
        return workOwner;
    }

    private boolean sameAccountAndMode(HostState current) {
        return current.mode() == initialHost.mode() && current.playerId().equals(initialHost.playerId());
    }

    private void report(Throwable failure) {
        if (!cancelled(failure))
            failures.accept(failure);
    }

    private static boolean cancelled(Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null)
            failure = failure.getCause();
        return failure instanceof CancellationException;
    }

    @Override
    public void close() {
        finish(State.CLOSED);
    }

    private void finish(State terminal) {
        if (state != State.CLOSED)
            state = terminal;
        var oldQuery = query;
        var oldSubscription = subscription;
        var oldLease = lease;
        query = null;
        subscription = null;
        catalogUpdate = null;
        lease = null;
        selection = null;
        initialHost = null;
        workOwner = null;
        Throwable failure = closeOwned(oldQuery, null);
        failure = closeOwned(oldSubscription, failure);
        failure = closeOwned(oldLease, failure);
        if (failure instanceof Error error)
            throw error;
        if (failure instanceof RuntimeException exception)
            throw exception;
        if (failure != null)
            throw new IllegalStateException("Failed to release startup model warmup", failure);
    }

    private static Throwable closeOwned(AutoCloseable resource, Throwable failure) {
        if (resource != null) {
            try {
                resource.close();
            } catch (Throwable closeFailure) {
                if (failure == null)
                    return closeFailure;
                if (failure != closeFailure)
                    failure.addSuppressed(closeFailure);
            }
        }
        return failure;
    }
}
