package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.natives.storage.NativeCacheRemote;
import com.elfmcys.ysm.natives.storage.StorageResult;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** Best-effort usage timestamps. A slow database can occupy only one job on behalf of this buffer. */
final class RemoteUsageBuffer implements AutoCloseable {
    private static final int MAXIMUM_KEYS = 512;
    private static final int BATCH_SIZE = 64;
    private static final long PERIOD_NANOS = TimeUnit.SECONDS.toNanos(1);

    private record Usage(long utcSeconds, StorageTrace.Origin trace) {
    }

    private final StorageIndex<NativeCacheRemote> index;
    private final Map<Hash256, Usage> pending = new LinkedHashMap<>();
    private boolean batchInFlight;
    private boolean closed;
    private long lastBatch;

    RemoteUsageBuffer(StorageIndex<NativeCacheRemote> index) {
        this.index = index;
    }

    synchronized void record(Hash256 container, long utcSeconds) {
        if (utcSeconds < 0)
            throw new IllegalArgumentException("Negative UTC seconds");
        Objects.requireNonNull(container);
        var previous = pending.get(container);
        if (!closed && (previous == null ? pending.size() < MAXIMUM_KEYS : utcSeconds > previous.utcSeconds())) {
            var trace = StorageTrace.current();
            pending.put(container, new Usage(utcSeconds, trace == null ? null : new StorageTrace.Origin(trace, true)));
        }
    }

    void tick(long now) {
        final Map<Hash256, Usage> batch;
        synchronized (this) {
            if (closed || batchInFlight || pending.isEmpty()
                || (pending.size() < BATCH_SIZE && now - lastBatch < PERIOD_NANOS))
                return;
            batch = new LinkedHashMap<>();
            var it = pending.entrySet().iterator();
            while (it.hasNext() && batch.size() < BATCH_SIZE) {
                var entry = it.next();
                batch.put(entry.getKey(), entry.getValue());
                it.remove();
            }
            lastBatch = now;
            batchInFlight = true;
        }
        try {
            index.<Void>submit((db, token) -> persist(db, batch, token)).whenComplete((result, failure) -> {
                finishBatch();
                if (failure != null || !result.succeeded())
                    com.elfmcys.ysm.YesSteveModel.LOGGER.warn("Remote usage batch failed: {}",
                        failure == null ? result : failure);
            });
        } catch (RuntimeException | Error failure) {
            finishBatch();
            throw failure;
        }
    }

    private static StorageResult<Void> persist(NativeCacheRemote db, Map<Hash256, Usage> batch,
        NativeCancellation token) {
        StorageResult<Void> result =
            new StorageResult<>(StorageResult.Outcome.COMMITTED, StorageResult.Failure.NONE, true, List.of());
        for (var entry : batch.entrySet()) {
            var usage = entry.getValue();
            try (var ignored = StorageTrace.bind(usage.trace())) {
                var row = db.maxUsage(entry.getKey(), usage.utcSeconds(), token);
                if (!row.succeeded())
                    result = row;
            }
        }
        return result;
    }

    private synchronized void finishBatch() {
        batchInFlight = false;
    }

    @Override
    public synchronized void close() {
        closed = true;
        pending.clear();
    }
}
