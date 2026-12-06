package com.elfmcys.ysm.model.selection;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.storage.NamedRoamingSnapshot;
import com.elfmcys.ysm.model.storage.PlayerPreferences;
import com.elfmcys.ysm.model.storage.StorageQuery;
import com.elfmcys.ysm.model.storage.StorageWriteBuffer;
import com.elfmcys.ysm.natives.storage.StorageDeliveryException;
import com.elfmcys.ysm.natives.storage.StorageResult;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jetbrains.annotations.Nullable;

/**
 * Owns one local producer's restoration qualification independently of entity installation.
 *
 * <p>
 * Execution: the client owner adopts restored input and dispatches write feedback in tick. A Scope is an incarnation,
 * never a permission to follow a later selection or account. Storage completion cannot update runtime or submit a
 * network report.
 *
 * <p>
 * Seam: implements [local restoration](docs/architecture/network/player-state.md#表现报告与真实基线).
 */
public final class PlayerPreferenceSession {
    public record Scope(UUID player, Object authority, PublishedModelId identity, long intentId) {
    }

    enum LocalRestoreSource {
        RECORD, MISSING, FAILED
    }

    private final PlayerPreferences preferences;
    private final StorageWriteBuffer writes;
    private final ArrayDeque<PendingWrite<?>> pendingWrites = new ArrayDeque<>();
    private final Consumer<Throwable> failures;
    private final Consumer<Throwable> readFailures;
    private final Supplier<TraceContext> trace;
    private Scope scope;
    private NamedRoamingSnapshot payload;
    private boolean persistable;
    private StorageQuery<PlayerPreferences.LocalSelection> localSelectionRead;
    private PlayerPreferences.LocalSelection localFallback;
    private BiConsumer<PlayerPreferences.LocalSelection, LocalRestoreSource> localRestored;

    public PlayerPreferenceSession(PlayerPreferences preferences, StorageWriteBuffer writes,
        Consumer<Throwable> failures, Consumer<Throwable> readFailures) {
        this(preferences, writes, failures, readFailures, StorageTrace::current);
    }

    public PlayerPreferenceSession(PlayerPreferences preferences, StorageWriteBuffer writes,
        Consumer<Throwable> failures, Consumer<Throwable> readFailures, Supplier<TraceContext> trace) {
        this.preferences = preferences;
        this.writes = writes;
        this.failures = failures;
        this.readFailures = readFailures;
        this.trace = trace;
    }

    public Scope select(UUID player, Object authority, PublishedModelId identity, long intentId,
        NamedRoamingSnapshot initial) {
        return select(player, authority, identity, intentId, initial, true);
    }

    public Scope select(UUID player, Object authority, PublishedModelId identity, long intentId,
        NamedRoamingSnapshot initial, boolean persistable) {
        if (intentId <= 0)
            throw new IllegalArgumentException("Selection intent must be positive");
        scope = new Scope(player, authority, identity, intentId);
        payload = java.util.Objects.requireNonNull(initial);
        this.persistable = persistable;
        return scope;
    }

    public void retire() {
        cancelLocalSelection();
        scope = null;
        payload = null;
        persistable = false;
    }

    void retireAccount() {
        retire();
        pendingWrites.clear();
    }

    /** The binding owner retires this session on UUID or authority replacement. */
    void restoreLocalSelection(UUID player, PlayerPreferences.LocalSelection fallback,
        BiConsumer<PlayerPreferences.LocalSelection, LocalRestoreSource> restored) {
        cancelLocalSelection();
        localFallback = fallback;
        localRestored = restored;
        try (var ignored = StorageTrace.use(trace.get())) {
            localSelectionRead = preferences.readSelection(player);
        }
    }

    private void cancelLocalSelection() {
        if (localSelectionRead != null)
            localSelectionRead.close();
        localSelectionRead = null;
        localFallback = null;
        localRestored = null;
    }

    /** Publishes input only at the existing client owner boundary; animation reads snapshot without polling handles. */
    public void tick() {
        if (localSelectionRead != null) {
            var completion = localSelectionRead.poll();
            if (completion != null) {
                var restored = localRestored;
                var fallback = localFallback;
                cancelLocalSelection();
                if (!completion.closed()) {
                    var result = completion.result();
                    if (completion.failure() != null || !result.succeeded()) {
                        readFailures.accept(completion.failure() != null ? completion.failure()
                            : new IllegalStateException("Local selection restore failed: " + result));
                        restored.accept(fallback, LocalRestoreSource.FAILED);
                    } else if (result.rows().isEmpty()) {
                        restored.accept(fallback, LocalRestoreSource.MISSING);
                    } else {
                        restored.accept(result.rows().get(0), LocalRestoreSource.RECORD);
                    }
                }
            }
        }
        for (int i = 0; i < 64 && !pendingWrites.isEmpty() && pendingWrites.peekFirst().dispatch(); i++)
            pendingWrites.removeFirst();
    }

    private record PendingWrite<T>(StorageWriteBuffer.Operation<T> operation, Consumer<StorageResult<T>> completed,
        Consumer<StorageDeliveryException> failed) {
        boolean dispatch() {
            StorageResult<T> result;
            try {
                result = operation.poll();
            } catch (StorageDeliveryException failure) {
                failed.accept(failure);
                return true;
            }
            if (result == null)
                return false;
            completed.accept(result);
            return true;
        }
    }

    public void writeLocalSelection(UUID player, PlayerPreferences.LocalSelection selection) {
        cancelLocalSelection();
        try (var ignored = StorageTrace.use(trace.get())) {
            observeWrite(preferences.writeSelection(player, selection));
        } catch (IllegalArgumentException failure) {
            failures.accept(failure);
        }
    }

    public void writeFavourite(UUID player, ModelId model, boolean selected) {
        try (var ignored = StorageTrace.use(trace.get())) {
            observeWrite(preferences.writeFavourite(player, model, selected));
        }
    }

    void writeTexture(UUID player, ModelId model, String texture) {
        try (var ignored = StorageTrace.use(trace.get())) {
            observeWrite(preferences.writeTexture(player, model, texture));
        } catch (IllegalArgumentException failure) {
            failures.accept(failure);
        }
    }

    private <T> void observeWrite(StorageWriteBuffer.Operation<T> operation) {
        pendingWrites.addLast(new PendingWrite<>(operation, result -> {
            if (!result.succeeded())
                failures.accept(new IllegalStateException("Player preference was not saved: " + result));
        }, failures::accept));
    }

    public Scope scope() {
        return scope;
    }

    public NamedRoamingSnapshot snapshot(Scope expected) {
        return expected != null && scope == expected ? payload : null;
    }

    public boolean persistable(Scope expected) {
        return expected != null && scope == expected && persistable;
    }

    /** Only the current scope can supply a report snapshot. */
    public NamedRoamingSnapshot reportableSnapshot(Scope expected) {
        return snapshot(expected);
    }

    /** The installation owner converts a finite exported delta with its exact module layout. */
    public boolean adopt(Scope expected, NamedRoamingSnapshot delta) {
        return adopt(expected, delta, trace.get());
    }

    /** A deferred projection supplies the origin captured before execution. */
    public boolean adopt(Scope expected, NamedRoamingSnapshot delta, @Nullable TraceContext origin) {
        if (snapshot(expected) == null)
            return false;
        int extra = 0;
        for (var name : delta.names()) {
            if (indexOf(payload.names(), name) < 0)
                extra++;
        }
        var names = Arrays.copyOf(payload.names(), payload.names().length + extra);
        var values = Arrays.copyOf(payload.values(), names.length);
        int next = payload.names().length;
        for (int index = 0; index < delta.names().length; index++) {
            int target = indexOf(payload.names(), delta.names()[index]);
            if (target < 0) {
                target = next++;
                names[target] = delta.names()[index];
            }
            values[target] = delta.values()[index];
        }
        var complete = new NamedRoamingSnapshot(names, values);
        payload = complete;
        if (persistable) {
            StorageWriteBuffer.Admission admission;
            try (var ignored = StorageTrace.use(origin)) {
                admission = writes.offerRoaming(expected.player(), expected.identity(), complete);
            }
            if (admission != StorageWriteBuffer.Admission.QUEUED)
                failures.accept(new IllegalStateException("Roaming buffer rejected snapshot: " + admission));
        }
        return true;
    }

    private static int indexOf(String[] names, String expected) {
        for (int index = 0; index < names.length; index++) {
            if (names[index].equals(expected))
                return index;
        }
        return -1;
    }

    /** Persistence is independent of the already published authority and producer scope. */
    public void clearStored(UUID player, PublishedModelId identity, Consumer<Boolean> completed) {
        StorageWriteBuffer.Operation<NamedRoamingSnapshot> operation;
        try (var ignored = StorageTrace.use(trace.get())) {
            operation = writes.clearRoaming(player, identity);
        }
        pendingWrites.addLast(new PendingWrite<>(operation, result -> completed.accept(result.committed()), failure -> {
            failures.accept(failure);
            completed.accept(failure.commitState() == StorageDeliveryException.CommitState.COMMITTED);
        }));
    }
}
