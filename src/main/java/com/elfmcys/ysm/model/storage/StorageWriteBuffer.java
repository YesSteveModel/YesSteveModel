package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.natives.storage.StorageDeliveryException;
import com.elfmcys.ysm.natives.storage.StorageDeliveryException.CommitState;
import com.elfmcys.ysm.natives.storage.StorageResult;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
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
    private static final int MAXIMUM_BATCH = 64;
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
        Work<T> work;
        long sequence;

        Node(Key key, Object value, boolean boundary, StorageQuery<T> query,
            Function<Map<Key, Object>, Work<T>> prepare) {
            this.key = key;
            this.value = value;
            this.boundary = boundary;
            var context = StorageTrace.current();
            trace = context == null ? null : new StorageTrace.Origin(context, true);
            this.query = query == null ? null : new WeakReference<>(query);
            this.prepare = prepare;
        }

        boolean restore() {
            return value == null && query == null;
        }

        WriteResult observation() {
            return new WriteResult(key, operation.result, operation.failure);
        }

        void reportCompletion(StorageResult<T> result, StorageDeliveryException failure) {
            if (restore() && trace != null)
                PlayerPreferences.reportRoamingRestore(trace.context(), (RoamingKey)key, result, failure);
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
    private final Map<Key, Node<?>> outstanding = new HashMap<>();
    private final LinkedHashMap<Key, Object> failedValues = new LinkedHashMap<>();
    // Reports retain commit facts independently of the bounded values and never retain a work closure.
    private final List<WriteResult> failures = new ArrayList<>();
    private final ConcurrentLinkedQueue<Node<?>> completed = new ConcurrentLinkedQueue<>();
    private List<Node<?>> active = List.of();
    private CompletableFuture<StorageResult<Void>> batch;
    private int operations;
    private long sequence;
    private long flushThrough;
    private long firstPending;
    private boolean sealed;
    private List<WriteResult> closedReport;

    StorageWriteBuffer(PlayerPreferences preferences) {
        this.preferences = Objects.requireNonNull(preferences);
        database = preferences.databaseWork();
    }

    <T> Operation<T> write(Key key, T value, Work<T> work, boolean boundary) {
        return enqueue(new Node<>(key, value, boundary, null, ignored -> work));
    }

    <T> Operation<T> restore(RoamingKey key, Function<Map<Key, Object>, Work<T>> prepare) {
        return enqueue(new Node<>(key, null, true, null, prepare));
    }

    <T> StorageQuery<T> query(Key key, Function<Map<Key, Object>, Work<T>> prepare) {
        var handle = new StorageQuery<T>();
        enqueue(new Node<>(key, null, true, handle, prepare));
        return handle;
    }

    private <T> Operation<T> enqueue(Node<T> node) {
        StorageResult<T> rejection;
        synchronized (this) {
            if (!sealed && operations < MAXIMUM_IN_FLIGHT) {
                operations++;
                ingress.addLast(node);
                return node.operation;
            }
            node.operation.admitted = sealed ? Admission.CLOSED : Admission.FULL;
            rejection = StorageResult.refused(sealed ? StorageResult.Failure.CLOSED : StorageResult.Failure.CAPACITY);
        }
        node.reportCompletion(rejection, null);
        node.publish(rejection, null);
        return node.operation;
    }

    public synchronized Admission offerRoaming(UUID player, PublishedModelId identity, NamedRoamingSnapshot payload) {
        return preferences.writeRoaming(player, identity, payload).admission();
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
            flushThrough = node.sequence;
        }
        if (node.value == null) {
            var view = snapshot(node.key, node.restore());
            node.work = node.prepare.apply(view);
            if (node.key != null && view.containsKey(node.key)) {
                execute(node, null);
                return;
            }
        } else {
            node.work = node.prepare.apply(Map.of());
            failedValues.remove(node.key);
            outstanding.put(node.key, node);
            if (!node.boundary) {
                var replaced = coalescing.put(node.key, node);
                if (replaced != null) {
                    pending.remove(replaced);
                    finish(replaced, new StorageResult<>(StorageResult.Outcome.SUPERSEDED, StorageResult.Failure.NONE,
                        false, List.of()), null);
                }
            }
        }
        if (!hadPending)
            firstPending = now;
        pending.addLast(node);
    }

    private Map<Key, Object> snapshot(Key key, boolean includeDonors) {
        if (key != null && !includeDonors) {
            var latest = outstanding.get(key);
            var value = latest == null ? failedValues.get(key) : latest.value;
            return value == null ? Map.of() : Map.of(key, value);
        }
        var values = new HashMap<>(failedValues);
        outstanding.forEach((k, node) -> values.put(k, node.value));
        return values;
    }

    private void startBatch() {
        var nodes = new ArrayList<Node<?>>(MAXIMUM_BATCH);
        while (nodes.size() < MAXIMUM_BATCH && !pending.isEmpty()) {
            var next = pending.removeFirst();
            coalescing.remove(next.key, next);
            nodes.add(next);
        }
        active = nodes;
        try {
            batch = database.<Void>submitTask(token -> {
                for (var node : nodes)
                    execute(node, token);
                return new StorageResult<>(StorageResult.Outcome.FOUND, StorageResult.Failure.NONE, false, List.of());
            }).result().toCompletableFuture();
        } catch (RuntimeException | Error failure) {
            for (var node : nodes)
                finishUnstarted(node, null, new StorageDeliveryException(CommitState.NOT_COMMITTED, failure));
            active = List.of();
        }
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
            if (outstanding.remove(node.key, node) && fact.commitState() != CommitState.COMMITTED) {
                failedValues.put(node.key, node.value);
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
