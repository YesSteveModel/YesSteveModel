package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.natives.storage.NativePlayerData.Batch;
import com.elfmcys.ysm.natives.storage.NativePlayerData.RoamingWrite;
import com.elfmcys.ysm.natives.storage.StorageDeliveryException;
import com.elfmcys.ysm.natives.storage.StorageDeliveryException.CommitState;
import com.elfmcys.ysm.natives.storage.StorageResult;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jetbrains.annotations.Nullable;

/**
 * Orders player preferences at main-thread admission. Producers reserve an ingress slot and never wait for storage.
 * Each physical attempt releases its own slot. Only the logical owner changes which value a new reader observes.
 *
 * <p>
 * Seam: implements [ordered storage](docs/architecture/model-management/storage/preferences.md#周期提交与关闭).
 */
public final class StorageWriteBuffer {
    private static final int MAXIMUM_IN_FLIGHT = 256;
    private static final int MAXIMUM_OVERLAY_KEYS = 256;
    private static final int MAXIMUM_BATCH = StorageResult.MAXIMUM_ROWS;
    private static final long PERIOD_NANOS = 1_000_000_000L;

    public sealed interface Key permits RoamingKey, SelectionKey, FavouriteKey, TextureKey {}

    public record RoamingKey(UUID player, PublishedModelId identity) implements Key {
    }

    public record SelectionKey(UUID player) implements Key {
    }

    public record FavouriteKey(UUID player, ModelId identity) implements Key {
    }

    public record TextureKey(UUID player, ModelId identity) implements Key {
    }

    public enum Admission {
        QUEUED, ACCEPTED, FULL, CLOSED
    }

    public static final class Operation<T> {
        private volatile Admission admitted = Admission.QUEUED;
        private volatile boolean cancelled;
        private volatile StorageResult<T> result;
        private volatile StorageDeliveryException failure;

        private Operation() {}

        public Admission admission() {
            return admitted;
        }

        /** Returns null while waiting. A delivery exception carries the native commit state. */
        public @Nullable StorageResult<T> poll() {
            if (failure != null)
                throw failure;
            return result;
        }

        /** A restore observes cancellation once, immediately before its individual attempt starts. */
        public void cancel() {
            cancelled = true;
        }
    }

    public record WriteResult(Key key, @Nullable StorageResult<?> storage,
        @Nullable StorageDeliveryException deliveryFailure) {
        public boolean succeeded() {
            return storage != null && storage.succeeded();
        }

        public CommitState commitState() {
            return deliveryFailure != null ? deliveryFailure.commitState() : storage.commitState();
        }
    }

    @FunctionalInterface
    interface Work<T> {
        StorageResult<T> run(NativeCancellation cancelled);
    }

    private static final class Node<T> {
        final Key key;
        final Object value;
        final boolean boundary;
        final StorageTrace.Origin trace;
        final Operation<T> operation = new Operation<>();
        final WeakReference<StorageQuery<T>> query;
        final Function<Map<Key, Object>, Work<T>> prepare;
        final Function<Batch, T> append;
        String modelDescription;
        Work<T> work;
        T submitted;
        long sequence;
        long window;

        Node(Key key, Object value, boolean boundary, StorageQuery<T> query,
            Function<Map<Key, Object>, Work<T>> prepare, Function<Batch, T> append) {
            this.append = append;
            this.key = key;
            this.value = value;
            this.boundary = boundary;
            var context = StorageTrace.current();
            trace = context == null ? null : new StorageTrace.Origin(context, true);
            this.query = query == null ? null : new WeakReference<>(query);
            this.prepare = prepare;
        }

        void appendTo(Batch batch) {
            submitted = append.apply(batch);
        }

        boolean restore() {
            return value == null && query == null;
        }

        WriteResult observation() {
            return new WriteResult(key, operation.result, operation.failure);
        }

        void reportCompletion(StorageResult<T> result, StorageDeliveryException failure) {
            if (restore() && trace != null)
                PlayerPreferences.reportRoamingRestore(trace.context(), (RoamingKey)key, modelDescription, result,
                    failure);
        }

        void publish(StorageResult<T> result, StorageDeliveryException failure) {
            operation.result = result;
            operation.failure = failure;
            var consumer = query == null ? null : query.get();
            if (consumer != null)
                consumer.publish(result, failure);
        }
    }

    private final PlayerPreferences preferences;
    private final DatabaseWork database;
    private final ArrayDeque<Node<?>> ingress = new ArrayDeque<>();
    private final ArrayDeque<Node<?>> pending = new ArrayDeque<>();
    private final Map<Key, Node<?>> coalescing = new HashMap<>();
    private final Set<Node<?>> outstanding = new LinkedHashSet<>();
    private final LinkedHashMap<Key, Object> failedValues = new LinkedHashMap<>();
    // Reports retain commit facts independently of the bounded values and never retain a work closure.
    private final List<WriteResult> failures = new ArrayList<>();
    private final ConcurrentLinkedQueue<Node<?>> completed = new ConcurrentLinkedQueue<>();
    private List<Node<?>> active = List.of();
    private CompletableFuture<StorageResult<Void>> batch;
    private int operations;
    private long sequence;
    private long flushThrough;
    private long writeWindow;
    private long firstPending;
    private boolean sealed;
    private List<WriteResult> closedReport;

    StorageWriteBuffer(PlayerPreferences preferences) {
        this.preferences = Objects.requireNonNull(preferences);
        database = preferences.databaseWork();
    }

    <T> Operation<T> write(Key key, T value, Work<T> work, boolean boundary) {
        return enqueue(new Node<>(key, value, boundary, null, ignored -> work, null));
    }

    <T> Operation<T> update(Key key, T value, Consumer<Batch> append) {
        return enqueue(new Node<>(key, value, false, null, null, batch -> {
            append.accept(batch);
            return value;
        }));
    }

    <T> Operation<T> restore(RoamingKey key, @Nullable String modelDescription,
        Function<Map<Key, Object>, Work<T>> prepare) {
        var node = new Node<>(key, null, true, null, prepare, null);
        node.modelDescription = modelDescription;
        return enqueue(node);
    }

    <T> StorageQuery<T> query(Key key, Function<Map<Key, Object>, Work<T>> prepare) {
        var handle = new StorageQuery<T>();
        enqueue(new Node<>(key, null, true, handle, prepare, null));
        return handle;
    }

    private <T> Operation<T> enqueue(Node<T> node) {
        offer(node);
        return node.operation;
    }

    // A tick can advance the operation to ACCEPTED as soon as we release the ingress lock.
    private <T> Admission offer(Node<T> node) {
        StorageResult<T> rejection;
        synchronized (this) {
            if (!sealed && operations < MAXIMUM_IN_FLIGHT) {
                operations++;
                ingress.addLast(node);
                return Admission.QUEUED;
            }
            node.operation.admitted = sealed ? Admission.CLOSED : Admission.FULL;
            rejection = StorageResult.refused(sealed ? StorageResult.Failure.CLOSED : StorageResult.Failure.CAPACITY);
        }
        node.reportCompletion(rejection, null);
        node.publish(rejection, null);
        return node.operation.admission();
    }

    private static final class Patch {
        RoamingAccumulator dirty;

        Patch(NamedRoamingSnapshot delta) {
            dirty = new RoamingAccumulator(delta);
        }

        Object afterCommit(Object failed) {
            if (!(failed instanceof Patch previous))
                return overlay(failed, this);
            var remaining = new RoamingAccumulator(previous.dirty.snapshot());
            remaining.remove(dirty.snapshot().names());
            var value = remaining.snapshot();
            return value.names().length == 0 ? null : new Patch(value);
        }

        void absorb(Patch earlier) {
            earlier.dirty.apply(dirty.snapshot());
            dirty = earlier.dirty;
        }
    }

    public Admission offerRoaming(UUID player, PublishedModelId identity, NamedRoamingSnapshot delta) {
        var key = new RoamingKey(player, identity);
        var patch = new Patch(PreferenceValidation.snapshot(delta));
        return offer(new Node<>(key, patch, false, null, null, batch -> {
            var deltaValue = patch.dirty.snapshot();
            batch.roaming(player, identity, RoamingWrite.PATCH, deltaValue.names(), deltaValue.values());
            return deltaValue;
        }));
    }

    public Operation<NamedRoamingSnapshot> clearRoaming(UUID player, PublishedModelId identity) {
        return preferences.clearRoaming(player, identity);
    }

    /** Advances bounded work in the main-thread write window and returns newly observed write outcomes. */
    public List<WriteResult> tick(long elapsedNanos) {
        if (batch != null && batch.isDone())
            finishBatch();
        var reports = acceptCompletions();
        List<Node<?>> incoming;
        synchronized (this) {
            incoming = List.copyOf(ingress);
            ingress.clear();
        }
        for (var node : incoming)
            admit(node, elapsedNanos);
        if (batch == null && !pending.isEmpty() && (sealed || pending.peekFirst().sequence <= flushThrough
            || pending.size() >= MAXIMUM_BATCH || elapsedNanos - firstPending >= PERIOD_NANOS))
            startBatch();
        return reports;
    }

    private <T> void admit(Node<T> node, long now) {
        boolean hadPending = !pending.isEmpty();
        node.sequence = ++sequence;
        node.operation.admitted = Admission.ACCEPTED;
        if (node.boundary) {
            coalescing.clear();
            // Even an overlay hit that never reaches the worker separates physical write segments.
            writeWindow = node.sequence;
        }
        if (node.boundary || node.key instanceof TextureKey)
            flushThrough = node.sequence;
        if (node.value == null) {
            var view = snapshot(node.key, node.restore());
            node.work = node.prepare.apply(view);
            if (node.key != null && view.containsKey(node.key) && !(view.get(node.key) instanceof Patch)) {
                execute(node, null);
                return;
            }
        } else {
            if (node.append == null)
                node.work = node.prepare.apply(Map.of());
            outstanding.add(node);
            if (!node.boundary) {
                var replaced = coalescing.put(node.key, node);
                // A patch depends on a preceding replacement. It can only subsume other patches.
                if (replaced != null && node.value instanceof Patch && !(replaced.value instanceof Patch)) {
                    writeWindow = node.sequence;
                } else if (replaced != null) {
                    if (node.value instanceof Patch patch)
                        patch.absorb((Patch)replaced.value);
                    outstanding.remove(replaced);
                    pending.remove(replaced);
                    finish(replaced, new StorageResult<>(StorageResult.Outcome.SUPERSEDED, StorageResult.Failure.NONE,
                        false, List.of()), null);
                }
            }
        }
        node.window = writeWindow;
        if (!hadPending)
            firstPending = now;
        pending.addLast(node);
    }

    private Map<Key, Object> snapshot(Key key, boolean includeDonors) {
        var values = new HashMap<Key, Object>();
        failedValues.forEach((k, value) -> {
            if (observed(key, includeDonors, k))
                values.put(k, value);
        });
        // A read closes the coalescing window, so every captured patch is now immutable.
        for (var node : outstanding)
            if (observed(key, includeDonors, node.key))
                values.merge(node.key, node.value, StorageWriteBuffer::overlay);
        return values;
    }

    private static boolean observed(Key key, boolean includeDonors, Key candidate) {
        if (key == null)
            return candidate instanceof FavouriteKey;
        return key.equals(candidate) || includeDonors && key instanceof RoamingKey target
            && candidate instanceof RoamingKey donor && donor.player().equals(target.player());
    }

    private static Object overlay(Object earlier, Object later) {
        if (!(later instanceof Patch patch))
            return later;
        if (earlier instanceof Patch previous) {
            var merged = new Patch(previous.dirty.snapshot());
            merged.dirty.apply(patch.dirty.snapshot());
            return merged;
        }
        return applyPatch((NamedRoamingSnapshot)earlier, patch);
    }

    static NamedRoamingSnapshot applyPatch(NamedRoamingSnapshot base, Object overlay) {
        if (!(overlay instanceof Patch patch))
            return base;
        var merged = new RoamingAccumulator(base);
        merged.apply(patch.dirty.snapshot());
        return merged.snapshot();
    }

    private void startBatch() {
        var nodes = new ArrayList<Node<?>>(MAXIMUM_BATCH);
        while (nodes.size() < MAXIMUM_BATCH && !pending.isEmpty()) {
            var next = pending.removeFirst();
            coalescing.remove(next.key, next);
            if (next.value instanceof Patch patch)
                patch.dirty.snapshot();
            nodes.add(next);
        }
        active = nodes;
        try {
            batch = database.<Void>submitTask(token -> {
                for (int index = 0; index < nodes.size();) {
                    var first = nodes.get(index);
                    if (first.append == null) {
                        execute(first, token);
                        index++;
                        continue;
                    }
                    int end = index + 1;
                    while (end < nodes.size() && nodes.get(end).append != null && nodes.get(end).window == first.window)
                        end++;
                    executeUpdates(nodes.subList(index, end), token);
                    index = end;
                }
                return new StorageResult<>(StorageResult.Outcome.FOUND, StorageResult.Failure.NONE, false, List.of());
            }).result().toCompletableFuture();
        } catch (RuntimeException | Error failure) {
            for (var node : nodes)
                finishUnstarted(node, null, new StorageDeliveryException(CommitState.NOT_COMMITTED, failure));
            active = List.of();
        }
    }

    private void executeUpdates(List<Node<?>> nodes, NativeCancellation token) {
        StorageResult<Void> result = null;
        StorageDeliveryException delivery = null;
        boolean attempted = false;
        try (var ignored = StorageTrace.bind(nodes.get(0).trace)) {
            var updates = new Batch();
            for (var node : nodes)
                node.appendTo(updates);
            attempted = true;
            result = preferences.commit(updates, token);
        } catch (StorageResult.OpenException ex) {
            var opened = ex.result();
            result = new StorageResult<>(opened.outcome(), opened.failure(), opened.commitState(), List.of());
        } catch (RuntimeException | Error ex) {
            delivery = ex instanceof StorageDeliveryException failure ? failure
                : new StorageDeliveryException(attempted ? CommitState.UNKNOWN : CommitState.NOT_COMMITTED, ex);
        }
        for (var node : nodes)
            finishUpdate(node, result, delivery);
    }

    private <T> void finishUpdate(Node<T> node, StorageResult<Void> result, StorageDeliveryException failure) {
        StorageResult<T> saved = null;
        if (failure == null) {
            try {
                saved = new StorageResult<>(result.outcome(), result.failure(), result.commitState(),
                    result.committed() ? List.of(node.submitted) : List.of());
            } catch (RuntimeException | Error ex) {
                failure = StorageDeliveryException.after(result, ex);
            }
        }
        finish(node, saved, failure);
    }

    private void finishBatch() {
        StorageResult<Void> result = null;
        StorageDeliveryException failure = null;
        try {
            result = batch.join();
        } catch (CompletionException ex) {
            failure = new StorageDeliveryException(CommitState.NOT_COMMITTED, ex.getCause());
        }
        // A rejected or abandoned DatabaseWork job never invoked the remaining individual operations.
        for (var node : active)
            if (node.operation.result == null && node.operation.failure == null)
                finishUnstarted(node, failure == null ? StorageResult.refused(result.failure()) : null, failure);
        batch = null;
        active = List.of();
    }

    private <T> void execute(Node<T> node, NativeCancellation token) {
        var consumer = node.query == null ? null : node.query.get();
        StorageResult<T> result = null;
        StorageDeliveryException delivery = null;
        try (var ignored = StorageTrace.bind(node.trace)) {
            if (node.query != null && (consumer == null || !consumer.active())
                || node.restore() && node.operation.cancelled)
                result = StorageResult.refused(StorageResult.Failure.CANCELLED);
            else
                result = node.work.run(token);
        } catch (StorageResult.OpenException ex) {
            var opened = ex.result();
            result = new StorageResult<>(opened.outcome(), opened.failure(), opened.commitState(), List.of());
        } catch (RuntimeException | Error ex) {
            delivery = ex instanceof StorageDeliveryException failure ? failure
                : new StorageDeliveryException(CommitState.UNKNOWN, ex);
        }
        finish(node, result, delivery);
        java.lang.ref.Reference.reachabilityFence(consumer);
    }

    private <T> void finishUnstarted(Node<T> node, StorageResult<T> result, StorageDeliveryException failure) {
        if (node.restore() && node.operation.cancelled)
            finish(node, StorageResult.refused(StorageResult.Failure.CANCELLED), null);
        else
            finish(node, result, failure);
    }

    private <T> void finish(Node<T> node, StorageResult<T> result, StorageDeliveryException failure) {
        node.reportCompletion(result, failure);
        synchronized (this) {
            operations--;
            node.publish(result, failure);
            completed.add(node);
        }
    }

    private List<WriteResult> acceptCompletions() {
        if (completed.isEmpty())
            return List.of();
        var reports = new ArrayList<WriteResult>();
        Node<?> node;
        while ((node = completed.poll()) != null) {
            if (node.value == null)
                continue;
            var fact = node.observation();
            if (outstanding.remove(node)) {
                if (fact.commitState() != CommitState.COMMITTED)
                    failedValues.merge(node.key, node.value, StorageWriteBuffer::overlay);
                else if (node.value instanceof Patch patch)
                    failedValues.computeIfPresent(node.key, (key, value) -> patch.afterCommit(value));
                else
                    failedValues.remove(node.key);
                if (failedValues.size() > MAXIMUM_OVERLAY_KEYS)
                    failedValues.remove(failedValues.keySet().iterator().next());
            }
            if (!fact.succeeded())
                failures.add(fact);
            reports.add(fact);
        }
        return reports;
    }

    /** Seals ingress and drains accepted work in the owner's exclusive shutdown window. */
    public List<WriteResult> closeAndDrain() {
        if (closedReport != null)
            return closedReport;
        var reports = new ArrayList<>(failures);
        List<Node<?>> abandoned;
        synchronized (this) {
            sealed = true;
            abandoned = List.copyOf(ingress);
            ingress.clear();
        }
        for (var node : abandoned) {
            node.operation.admitted = Admission.CLOSED;
            finishUnstarted(node, StorageResult.refused(StorageResult.Failure.CLOSED), null);
        }
        do {
            reports.addAll(tick(Long.MAX_VALUE));
            if (batch != null) {
                try {
                    batch.join();
                } catch (CompletionException ignored) {
                    // finishBatch attributes unstarted operations on the next drain pass.
                }
            }
        } while (batch != null || !pending.isEmpty() || !completed.isEmpty());
        failedValues.clear();
        failures.clear();
        closedReport = List.copyOf(reports);
        return closedReport;
    }
}
