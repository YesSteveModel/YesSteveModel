package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceCounter;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;

/** Only completed, independently pinned dependencies can be reused across work owners. */
final class PreparedTargetCache<K, V extends AutoCloseable> implements AutoCloseable {
    private static final TraceCounter RESIDENT = TraceCounter.info(TraceCategory.RESOURCE, 195, "prepared-reuse");
    private static final TraceCounter JOINED = TraceCounter.info(TraceCategory.RESOURCE, 196, "prepared-join");

    private final Map<FlightKey<K>, Entry> pending = new HashMap<>();
    private final Map<K, Entry> ready = new HashMap<>();
    private final ClientResourceScheduler scheduler;
    private boolean closed;

    PreparedTargetCache(ClientResourceScheduler scheduler) {
        this.scheduler = Objects.requireNonNull(scheduler);
    }

    Runnable acquire(K key, Object owner, Object detached, ClientResourceScheduler.Dispatch consumer,
        ProducerFactory<V> producer, BiConsumer<Pin, Throwable> completion) {
        final Entry entry;
        final Pin pin;
        final boolean start;
        final boolean available;
        synchronized (this) {
            if (closed) {
                entry = null;
                pin = null;
                start = false;
                available = false;
            } else {
                var flight = new FlightKey<>(key, Objects.requireNonNull(owner), detached);
                var cached = detached == null ? ready.get(key) : null;
                var current = cached == null ? pending.get(flight) : cached;
                start = current == null;
                available = cached != null;
                entry = start ? new Entry(flight, scheduler.dispatch(consumer.priority())) : current;
                if (start)
                    pending.put(flight, entry);
                pin = new Pin(entry, completion);
                entry.pins.add(pin);
                if (!available)
                    pin.promotion = consumer.forwardPromotionTo(entry.dispatch);
            }
        }
        if (entry == null) {
            completion.accept(null, new CancellationException("preparation owner stopped"));
            return () -> {
            };
        }
        if (!start) {
            var trace = ResourceTrace.current();
            if (trace.enabled(TraceCategory.RESOURCE))
                trace.count(available ? RESIDENT : JOINED, 1, key::toString);
        }
        if (available) {
            pin.settle(null);
        }
        if (start) {
            try {
                var job = new Production(entry, producer.create());
                try {
                    synchronized (this) {
                        if (!entry.abandoned.get()) {
                            entry.production = job;
                            job.queued = entry.dispatch.enqueue(job);
                            return pin::cancel;
                        }
                    }
                } catch (Throwable rejected) {
                    try {
                        job.discard();
                    } catch (Throwable cleanup) {
                        rejected.addSuppressed(cleanup);
                    }
                    throw rejected;
                }
                job.discard();
            } catch (Throwable failure) {
                finish(entry, null, failure);
            }
        }
        return pin::cancel;
    }

    private void finish(Entry entry, V value, Throwable failure) {
        final ArrayList<Pin> consumers;
        synchronized (this) {
            entry.production = null;
            if (entry.flight != null)
                pending.remove(entry.flight, entry);
            boolean shareReady = entry.flight != null && entry.flight.detached() == null;
            entry.flight = null;
            if (closed || entry.abandoned.get()) {
                if (failure == null)
                    failure = new CancellationException("preparation abandoned");
            } else if (failure == null) {
                entry.value = value;
                if (shareReady)
                    ready.putIfAbsent(entry.key, entry);
            }
            consumers = new ArrayList<>(entry.pins);
        }
        if (failure != null && value != null) {
            try {
                release(value);
            } catch (Throwable cleanup) {
                failure.addSuppressed(cleanup);
            }
        }
        for (var pin : consumers)
            pin.settle(failure);
    }

    @Override
    public void close() {
        var pins = new ArrayList<Pin>();
        synchronized (this) {
            if (closed)
                return;
            closed = true;
            pending.values().forEach(entry -> pins.addAll(entry.pins));
            pending.clear();
            ready.clear();
        }
        Throwable cleanup = null;
        for (var pin : pins) {
            try {
                pin.cancel();
            } catch (Throwable failure) {
                if (cleanup == null)
                    cleanup = failure;
                else if (cleanup != failure)
                    cleanup.addSuppressed(failure);
            }
        }
        if (cleanup != null)
            throw new IllegalStateException("Preparation owner close failed", cleanup);
    }

    synchronized int size() {
        return pending.size() + ready.size();
    }

    private final class Production implements Runnable {
        private final Entry entry;
        private final Producer<V> producer;
        private final StorageTrace.Origin trace = StorageTrace.capture();
        private final AtomicBoolean claimed = new AtomicBoolean();
        private ClientResourceScheduler.QueuedTask queued;

        Production(Entry entry, Producer<V> producer) {
            this.entry = entry;
            this.producer = Objects.requireNonNull(producer);
        }

        @Override
        public void run() {
            if (!claimed.compareAndSet(false, true))
                return;
            V value = null;
            Throwable failure = null;
            try (var ignored = StorageTrace.bind(trace)) {
                try (producer) {
                    value = Objects.requireNonNull(producer.produce(entry.abandoned::get));
                }
                ResourceTrace.info(ResourceTrace.current(), "prepared_load", entry.key, "success");
            } catch (Throwable rejected) {
                failure = rejected;
            }
            finish(entry, value, failure);
        }

        void discard() {
            if (queued != null)
                queued.withdraw();
            if (claimed.compareAndSet(false, true))
                release(producer);
        }
    }

    final class Pin implements AutoCloseable {
        private final Entry entry;
        private BiConsumer<Pin, Throwable> completion;
        private ClientResourceScheduler.PromotionLink promotion;

        Pin(Entry entry, BiConsumer<Pin, Throwable> completion) {
            this.entry = entry;
            this.completion = completion;
        }

        V value() {
            synchronized (PreparedTargetCache.this) {
                return Objects.requireNonNull(entry.value);
            }
        }

        private void settle(Throwable failure) {
            final BiConsumer<Pin, Throwable> receiver;
            synchronized (PreparedTargetCache.this) {
                receiver = completion;
                if (receiver == null)
                    return;
                completion = null;
                if (promotion != null) {
                    promotion.close();
                    promotion = null;
                }
            }
            if (failure == null) {
                receiver.accept(this, null);
            } else {
                try {
                    close();
                } finally {
                    receiver.accept(null, failure);
                }
            }
        }

        private void cancel() {
            settle(new CancellationException("preparation interest ended"));
        }

        @Override
        public void close() {
            final V value;
            final Production production;
            synchronized (PreparedTargetCache.this) {
                if (!entry.pins.remove(this) || !entry.pins.isEmpty())
                    return;
                if (entry.flight != null)
                    pending.remove(entry.flight, entry);
                ready.remove(entry.key, entry);
                entry.abandoned.set(true);
                production = entry.production;
                entry.production = null;
                value = entry.value;
                entry.value = null;
            }
            if (production != null)
                production.discard();
            if (value != null)
                release(value);
        }
    }

    private record FlightKey<K>(K key, Object owner, Object detached) {
        @Override
        public boolean equals(Object other) {
            return other instanceof FlightKey<?> flight && key.equals(flight.key) && owner == flight.owner
                && detached == flight.detached;
        }

        @Override
        public int hashCode() {
            return 31 * (31 * key.hashCode() + System.identityHashCode(owner)) + System.identityHashCode(detached);
        }
    }

    private final class Entry {
        private final K key;
        private FlightKey<K> flight;
        private final ClientResourceScheduler.Dispatch dispatch;
        private final Set<Pin> pins = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        private final AtomicBoolean abandoned = new AtomicBoolean();
        private V value;
        private Production production;

        Entry(FlightKey<K> flight, ClientResourceScheduler.Dispatch dispatch) {
            this.key = flight.key();
            this.flight = flight;
            this.dispatch = dispatch;
        }
    }

    @FunctionalInterface
    interface Producer<V> extends AutoCloseable {
        V produce(BooleanSupplier cancelled) throws Exception;

        @Override
        default void close() throws Exception {}
    }

    @FunctionalInterface
    interface ProducerFactory<V> {
        Producer<V> create() throws Exception;
    }

    private static void release(AutoCloseable value) {
        try {
            value.close();
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IllegalStateException("preparation close failed", failure);
        }
    }
}
