package com.elfmcys.ysm.natives.storage;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace.Event;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.natives.NativeObject;
import java.lang.ref.Reference;
import java.util.List;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongUnaryOperator;
import java.util.function.LongFunction;
import java.util.function.Supplier;

/** Keeps operation, result copying, and physical close in one resource window. */
abstract class NativeBusinessObject extends NativeObject {
    private boolean closed;
    private StorageTrace.Origin openTrace;
    private String database;
    private String location;

    protected NativeBusinessObject(State state) {
        super(state);
    }

    final <T> StorageResult<T> execute(String action, NativeCancellation cancelled, LongUnaryOperator operation,
        Function<NativeStorageResult, List<T>> payload) {
        return execute(action, false, cancelled, operation, payload);
    }

    final <T> StorageResult<T> change(String action, NativeCancellation cancelled, LongUnaryOperator operation,
        Function<NativeStorageResult, List<T>> payload) {
        return execute(action, true, cancelled, operation, payload);
    }

    private synchronized <T> StorageResult<T> execute(String action, boolean mutation, NativeCancellation cancelled,
        LongUnaryOperator operation, Function<NativeStorageResult, List<T>> payload) {
        Objects.requireNonNull(cancelled);
        if (closed)
            return StorageResult.refused(StorageResult.Failure.CLOSED);
        try {
            return observe(action, mutation,
                cancelled.borrow(token -> NativeStorageResult.read(() -> operation.applyAsLong(token), payload)));
        } catch (StorageDeliveryException failure) {
            deliveryFailure(action, mutation, failure);
            throw failure;
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    final synchronized StorageResult<Void> complete(String action, NativeCancellation cancelled,
        LongFunction<long[]> operation) {
        Objects.requireNonNull(cancelled);
        if (closed)
            return StorageResult.refused(StorageResult.Failure.CLOSED);
        try {
            return observe(action, true,
                cancelled.borrow(token -> NativeStorageResult.terminal(() -> operation.apply(token))));
        } catch (StorageDeliveryException failure) {
            deliveryFailure(action, true, failure);
            throw failure;
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    final synchronized StorageResult<Long> queryUsage(String action, NativeCancellation cancelled,
        LongFunction<long[]> operation) {
        Objects.requireNonNull(cancelled);
        if (closed)
            return StorageResult.refused(StorageResult.Failure.CLOSED);
        try {
            return observe(action, false,
                cancelled.borrow(token -> NativeStorageResult.usage(() -> operation.apply(token))));
        } catch (StorageDeliveryException failure) {
            deliveryFailure(action, false, failure);
            throw failure;
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    final synchronized StorageResult<CacheStorageTypes.References> queryReferences(String action,
        List<Hash256> containers, NativeCancellation cancelled, BiFunction<String[], Long, long[]> operation) {
        Objects.requireNonNull(cancelled);
        if (containers.isEmpty() || containers.size() > StorageResult.MAXIMUM_ROWS)
            throw new IllegalArgumentException("Invalid reference batch");
        if (closed)
            return StorageResult.refused(StorageResult.Failure.CLOSED);
        var fields = containers.stream().map(Hash256::toString).toArray(String[]::new);
        try {
            return observe(action, false, cancelled
                .borrow(token -> NativeStorageResult.references(() -> operation.apply(fields, token), fields.length)));
        } catch (StorageDeliveryException failure) {
            deliveryFailure(action, false, failure);
            throw failure;
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    final synchronized StorageResult<Void> recover(String action, Supplier<long[]> operation) {
        if (closed)
            return StorageResult.refused(StorageResult.Failure.CLOSED);
        try {
            return observe(action, false, NativeStorageResult.terminal(operation));
        } catch (StorageDeliveryException failure) {
            deliveryFailure(action, false, failure);
            throw failure;
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    private <T> StorageResult<T> observe(String action, boolean mutation, StorageResult<T> result) {
        var trace = StorageTrace.capture();
        if (trace == null || !trace.enabled())
            return result;
        var event = switch (result.outcome()) {
            case FOUND -> Event.DB_FOUND;
            case MISSING -> Event.DB_MISSING;
            case REJECTED -> Event.DB_REJECTED;
            case FAILED -> Event.DB_FAILED;
            case CANCELLED -> Event.DB_CANCELLED;
            case COMMITTED, SUPERSEDED -> null;
        };
        if (event != null)
            trace.reportDatabase(event, database, action, location, result.succeeded() ? null : result.failure());
        if (mutation)
            reportTransaction(trace, action, result.commitState());
        return result;
    }

    private void deliveryFailure(String action, boolean mutation, StorageDeliveryException failure) {
        var trace = StorageTrace.capture();
        if (trace == null || !trace.enabled())
            return;
        trace.reportDatabase(Event.DB_DELIVERY, database, action, location, null);
        if (mutation)
            reportTransaction(trace, action, failure.commitState());
    }

    private void reportTransaction(StorageTrace.Origin trace, String action,
        StorageDeliveryException.CommitState phase) {
        var event = switch (phase) {
            case COMMITTED -> Event.DB_COMMIT;
            case ROLLED_BACK -> Event.DB_ROLLBACK;
            case UNKNOWN -> Event.DB_UNKNOWN;
            case NOT_COMMITTED -> null;
        };
        if (event != null)
            trace.reportDatabase(event, database, action, location, null);
    }

    final void attached(StorageTrace.Origin trace, String database, String path) {
        openTrace = trace;
        this.database = database;
        location = path;
    }

    @Override
    public final synchronized void close() {
        if (closed)
            return;
        closed = true;
        super.close();
        if (openTrace != null && openTrace.enabled())
            openTrace.direct("db_handle_close database=" + database + " path=" + location);
    }
}
