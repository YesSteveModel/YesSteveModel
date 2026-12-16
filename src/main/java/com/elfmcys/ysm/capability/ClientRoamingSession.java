package com.elfmcys.ysm.capability;

import com.elfmcys.ysm.client.animation.AnimationParallelTicker;
import com.elfmcys.ysm.client.animation.FrameEffects;
import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.SyncTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.host.EventArguments;
import com.elfmcys.ysm.model.selection.PlayerPreferenceSession;
import com.elfmcys.ysm.model.storage.NamedRoamingSnapshot;
import com.elfmcys.ysm.network.protocol.ProtocolLimits;
import com.elfmcys.ysm.network.protocol.RoamingDictionary;
import com.elfmcys.ysm.network.protocol.RoamingValues;
import dev.semaweave.RoamingPayload;
import net.minecraft.world.entity.player.Player;
import java.util.function.Supplier;
import java.util.function.Consumer;
import java.util.concurrent.CancellationException;
import org.jetbrains.annotations.Nullable;

/** Owns the current selection projection, unconsumed inputs, and their qualified installation. */
final class ClientRoamingSession {
    private static final RoamingPayload EMPTY = new RoamingPayload(new short[0], new float[0]);
    private final Player player;
    private final boolean localPlayer;
    private final Supplier<Object> selectionOperation;
    private ModelId currentHash;
    private PublishedModelId currentIdentity;
    private java.util.List<String> currentFields;
    private EntityExpressionRuntime.Installation currentInstallation;
    private Object currentOperation;
    private PlayerPreferenceSession.Scope currentScope;
    private PlayerPreferenceSession preferenceSession;
    private boolean restored;
    private CommittedSelection remote;
    private Object remoteOperation;
    private RoamingDictionary.Mapping mapping;
    private RemoteSyncBudget remoteBudget;
    private @Nullable TraceContext remoteTrace;
    private PendingRemoteReplay pending;
    private boolean draining;

    ClientRoamingSession(Player player, boolean localPlayer, Supplier<Object> selectionOperation) {
        this.player = player;
        this.localPlayer = localPlayer;
        this.selectionOperation = selectionOperation;
    }

    void preferences(PlayerPreferenceSession session) {
        preferenceSession = session;
    }

    private PlayerPreferenceSession preferences() {
        return preferenceSession != null ? preferenceSession : com.elfmcys.ysm.model.service.ClientModelService
            .current().map(service -> service.selection()).map(owner -> owner.roaming()).orElse(null);
    }

    Runnable prepare(ModelId key, EntityExpressionRuntime.PreparedInstallation prepared) {
        return prepare(key, prepared, PublishedModelId.model(key));
    }

    Runnable prepare(ModelId key, EntityExpressionRuntime.PreparedInstallation prepared, PublishedModelId identity) {
        return prepare(key, prepared, identity, null);
    }

    Runnable prepare(ModelId key, EntityExpressionRuntime.PreparedInstallation prepared, PublishedModelId identity,
        @Nullable TraceContext trace) {
        return prepare(key, prepared, identity, trace, captureLocalBaseline(identity));
    }

    record LocalBaseline(PlayerPreferenceSession.Scope scope, @Nullable NamedRoamingSnapshot values) {
    }

    @Nullable
    LocalBaseline captureLocalBaseline(PublishedModelId identity) {
        var preferences = localPlayer ? preferences() : null;
        var scope = preferences == null ? null : preferences.scope();
        if (scope == null || selectionOperation.get() != scope || !scope.identity().equals(identity)
            || player != null && !scope.player().equals(player.getUUID()))
            return null;
        return new LocalBaseline(scope, preferences.snapshot(scope));
    }

    Runnable prepare(ModelId key, EntityExpressionRuntime.PreparedInstallation prepared, PublishedModelId identity,
        @Nullable TraceContext trace, @Nullable LocalBaseline localBaseline) {
        var fields = prepared.installation().roamingFields();
        var operation = selectionOperation.get();
        var baseline = localBaseline == null ? null : localBaseline.values();
        var preparedMapping =
            !localPlayer && remote != null && remoteOperation == operation && remote.model().equals(identity)
                ? remote.dictionary().mapTo(fields) : null;
        var installation = prepared.installation();
        if (localPlayer) {
            var payload = baseline == null ? EMPTY : baseline.toPayload(fields);
            prepared.initializeRoaming(payload);
            if (trace != null)
                prepared.reportRoamingAdoption(() -> reportInitial(trace, identity, baseline));
        } else {
            var budget = remoteBudget;
            prepared.initializeRoamingAtCommit(() -> {
                if (selectionOperation.get() != operation || budget != null
                    && (remote == null || remoteOperation != operation || remoteBudget != budget || !budget.isActive()))
                    throw new CancellationException("Remote selection changed before installation");
                var replay = pending;
                var payload = preparedMapping == null ? EMPTY : preparedMapping
                    .decode(replay != null && !replay.started() ? replay.baseline() : remote.roaming().snapshot());
                var source = remoteTrace;
                prepared.reportRoamingAdoption(() -> {
                    if (replay != null && pending == replay) {
                        if (replay.started())
                            clearPending("installation-replaced");
                        else if (preparedMapping != null) {
                            if (replay.hasInputs())
                                replay.start(installation);
                            else
                                pending = null;
                        }
                    }
                    if (preparedMapping != null && PlayerStateTrace.animation(source))
                        PlayerStateTrace.installed(source, subjectId(), remote.intentId(), fields, payload);
                });
                return payload;
            });
        }
        return () -> {
            currentHash = key;
            currentIdentity = identity;
            currentFields = fields;
            currentInstallation = installation;
            currentOperation = operation;
            currentScope = localBaseline == null ? null : localBaseline.scope();
            restored = baseline != null;
            mapping = preparedMapping;
        };
    }

    boolean hasDeferredInputs() {
        return pending != null && pending.hasInputs() && qualified();
    }

    private void reportInitial(TraceContext trace, PublishedModelId identity, @Nullable NamedRoamingSnapshot baseline) {
        if (!trace.enabled(TraceCategory.ANIMATION))
            return;
        var values = new StringBuilder("[");
        if (baseline != null) {
            for (int i = 0; i < baseline.names().length; i++) {
                if (i != 0)
                    values.append(", ");
                values.append(baseline.names()[i]).append('=').append(baseline.values()[i]);
            }
        }
        trace.info(TraceCategory.ANIMATION,
            "Roaming installed entity=" + subjectId() + " model=" + identity + " initial=" + values.append(']'));
    }

    void modelReset() {
        if (pending != null && pending.started())
            clearPending("installation-retired");
        currentHash = null;
        currentIdentity = null;
        currentFields = null;
        currentInstallation = null;
        currentOperation = null;
        currentScope = null;
        restored = false;
        mapping = null;
    }

    ModelId currentRoamingKey() {
        return currentFields == null ? null : currentHash;
    }

    CommittedSelection remoteSelection() {
        return remote;
    }

    Object remoteOperation() {
        return remoteOperation;
    }

    boolean ownsRemoteSelection(RemoteSyncBudget budget) {
        return remoteBudget == budget;
    }

    @Nullable
    TraceContext remoteTrace() {
        return remoteTrace;
    }

    void acceptSelection(EntityExpressionRuntime runtime, CommittedSelection next, Object operation,
        RemoteSyncBudget budget, @Nullable TraceContext trace) {
        if (localPlayer)
            return;
        boolean same = remote != null && remoteOperation == operation && remoteBudget == budget
            && remote.intentId() == next.intentId() && remote.model().equals(next.model())
            && java.util.Arrays.equals(remote.dictionary().names(), next.dictionary().names());
        if (!same) {
            clearPending("selection-replaced");
            mapping = null;
        }
        remote = next;
        remoteOperation = operation;
        remoteBudget = budget;
        remoteTrace = trace;
        if (mapping == null && currentFields != null && currentOperation == operation
            && next.model().equals(currentIdentity))
            mapping = next.dictionary().mapTo(currentFields);
        var full = next.roaming().snapshot();
        PlayerStateTrace.accepted(trace, subjectId(), next, full, true);
        if (pending != null) {
            pending.state(full, true);
        } else if (qualified()
            && currentInstallation.commit(() -> applyRoaming(runtime, trace, mapping.decode(full), true, "live"))) {
            return;
        } else {
            pending = new PendingRemoteReplay(next.dictionary(), full, budget);
        }
        PlayerStateTrace.waiting(trace, full);
    }

    void updateRemote(EntityExpressionRuntime runtime, RoamingValues delta) {
        if (localPlayer || remote == null)
            return;
        remote.roaming().apply(delta, false);
        PlayerStateTrace.accepted(remoteTrace, subjectId(), remote, delta, false);
        if (pending != null) {
            pending.state(delta, false);
        } else if (qualified()) {
            var payload = mapping.decode(delta);
            if (currentInstallation.commit(() -> applyRoaming(runtime, remoteTrace, payload, false, "live"))) {
                updateVehicle(payload);
                return;
            }
            pending = new PendingRemoteReplay(remote.dictionary(), remote.roaming().snapshot(), remoteBudget);
        } else {
            pending = new PendingRemoteReplay(remote.dictionary(), remote.roaming().snapshot(), remoteBudget);
        }
        PlayerStateTrace.waiting(remoteTrace, delta);
    }

    void acceptSync(EntityExpressionRuntime runtime, EventArguments arguments, Consumer<EventArguments> dispatch) {
        if (localPlayer || remote == null || !remoteBudget.isActive())
            return;
        if (pending == null) {
            pending = new PendingRemoteReplay(remote.dictionary(), remote.roaming().snapshot(), remoteBudget);
            if (qualified() && currentInstallation.commit(() -> {
            }))
                pending.start(currentInstallation);
        }
        if (pending.sync(arguments)) {
            recordSync(remoteTrace, SyncTrace.Stage.ACCEPT, 1, "accepted");
            if (!pending.started())
                recordSync(remoteTrace, SyncTrace.Stage.WAIT, 1, "matching-installation");
        } else {
            recordSync(remoteTrace, SyncTrace.Stage.DROP, 1, "budget");
        }
        drain(runtime, dispatch);
    }

    /** Each callback returns after its script borrow and queued actions have completed. */
    void drain(EntityExpressionRuntime runtime, Consumer<EventArguments> dispatch) {
        if (draining || pending == null || !qualified())
            return;
        var replay = pending;
        var installation = currentInstallation;
        if (!replay.active() || replay.started() && !replay.belongsTo(installation)) {
            clearPending("installation-or-session-retired");
            return;
        }
        draining = true;
        try {
            if (!replay.started()) {
                var baseline = mapping.decode(replay.baseline());
                if (!installation.commit(() -> applyRoaming(runtime, remoteTrace, baseline, true, "baseline")))
                    return;
                replay.start(installation);
            }
            while (pending == replay && qualified()) {
                if (!installation.commit(() -> {
                })) {
                    clearPending("installation-retired");
                    return;
                }
                var input = replay.poll();
                if (input == null) {
                    clearPending("drained");
                    return;
                }
                if (input instanceof PendingRemoteReplay.State state) {
                    var payload = mapping.decode(state.values());
                    installation.commit(() -> applyRoaming(runtime, remoteTrace, payload, state.full(), "replay"));
                    updateVehicle(payload);
                } else if (input instanceof PendingRemoteReplay.Sync sync) {
                    var trace = remoteTrace;
                    recordSync(trace, SyncTrace.Stage.DELIVER, 1, "replay");
                    try {
                        dispatch.accept(sync.arguments());
                    } catch (RuntimeException | LinkageError failure) {
                        if (trace == null || !(failure instanceof com.elfmcys.ysm.expression.host.ExecutionFailure
                            || failure instanceof LinkageError))
                            com.elfmcys.ysm.YesSteveModel.LOGGER.warn("Remote sync execution failed", failure);
                    }
                }
            }
            if (pending == replay)
                clearPending("selection-or-installation-retired");
        } finally {
            draining = false;
        }
    }

    private int subjectId() {
        return player == null ? -1 : player.getId();
    }

    private void recordSync(@Nullable TraceContext trace, SyncTrace.Stage stage, int count, String reason) {
        if (count != 0)
            SyncTrace.remote(trace, stage, count, subjectId(), remote.intentId(), reason);
    }

    private void applyRoaming(EntityExpressionRuntime runtime, @Nullable TraceContext trace, RoamingPayload payload,
        boolean full, String stage) {
        // Full snapshots already include every wire value, including zeroes. Preserve unsynced script state.
        if (full && currentFields.size() <= ProtocolLimits.MAX_ROAMING_VARIABLES)
            runtime.applyRoamingFull(payload);
        else
            runtime.applyRoamingPatch(payload);
        PlayerStateTrace.applied(trace, subjectId(), remote.intentId(), currentFields, payload, full, stage);
    }

    private boolean qualified() {
        return remote != null && remoteBudget.isActive() && mapping != null && currentFields != null
            && currentOperation == remoteOperation && selectionOperation.get() == remoteOperation
            && currentInstallation != null && remote.model().equals(currentIdentity);
    }

    void clearRemote() {
        clearPending("selection-retired");
        remote = null;
        remoteOperation = null;
        remoteBudget = null;
        remoteTrace = null;
        mapping = null;
    }

    private void clearPending(String reason) {
        var replay = pending;
        pending = null;
        if (replay == null)
            return;
        try {
            recordSync(remoteTrace, SyncTrace.Stage.DROP, replay.pendingSyncs(), reason);
            if (PlayerStateTrace.animation(remoteTrace))
                PlayerStateTrace.dropped(remoteTrace, subjectId(), remote.intentId(), replay.pendingStates(), reason);
        } finally {
            replay.close();
        }
    }

    private void maintainLocalChanges(RoamingPayload delta, @Nullable TraceContext trace) {
        var preferences = preferences();
        if (localPlayer && restored && preferences != null && preferences.scope() == currentScope
            && currentOperation == currentScope)
            preferences.adopt(currentScope,
                NamedRoamingSnapshot.fromPayload(currentInstallation.roamingFields(), delta), trace);
    }

    EntityExpressionRuntime.ProjectionSink prepareLocalProjection() {
        var destination = player == null ? null : AnimationParallelTicker.vehicleProjection(player);
        return prepareLocalProjection(destination);
    }

    EntityExpressionRuntime.ProjectionSink
        prepareLocalProjection(@Nullable AnimationParallelTicker.VehicleProjection destination) {
        var fields = currentFields;
        var source = currentInstallation;
        var scope = currentScope;
        var operation = currentOperation;
        var identity = currentIdentity;
        var trace = localPlayer ? ClientTrace.context() : null;
        return new EntityExpressionRuntime.ProjectionSink() {
            private boolean localApplied;

            public boolean adopt(RoamingPayload delta, boolean finalWindow) {
                if (!localPlayer || !restored || source == null || currentInstallation != source
                    || currentOperation != operation || preferences() == null || preferences().scope() != scope
                    || operation != scope)
                    return true;
                if (!localApplied) {
                    if (!source.commit(() -> {
                        maintainLocalChanges(delta, trace);
                    }))
                        return true;
                    localApplied = true;
                }
                if (destination == null)
                    return true;
                if (!finalWindow)
                    return false;
                if (destination.current(player))
                    destination.owner().adoptRoamingChanges(delta, fields, identity);
                return true;
            }
        };
    }

    PlayerAnimatableCapability.RoamingSnapshot snapshot(EntityExpressionRuntime runtime, PublishedModelId identity) {
        var preferences = localPlayer ? preferences() : null;
        var scope = preferences == null ? null : preferences.scope();
        if (!localPlayer || scope == null || !scope.identity().equals(identity) || !restored || currentScope != scope
            || currentOperation != scope || currentInstallation == null)
            return PlayerAnimatableCapability.RoamingSnapshot.unavailable(identity);
        var installation = currentInstallation;
        var operation = currentOperation;
        return runtime
            .sample(snapshot -> new PlayerAnimatableCapability.RoamingSnapshot(identity, snapshot.payload(),
                installation, operation, true))
            .orElseGet(() -> PlayerAnimatableCapability.RoamingSnapshot.unavailable(identity));
    }

    private void updateVehicle(RoamingPayload delta) {
        var destination = player == null ? null : AnimationParallelTicker.vehicleProjection(player);
        if (destination == null)
            return;
        var source = currentInstallation;
        var fields = currentFields;
        var identity = currentIdentity;
        FrameEffects.publish(() -> {
            if (currentInstallation == source && qualified() && destination.current(player))
                destination.owner().adoptRoamingChanges(delta, fields, identity);
        });
    }
}
