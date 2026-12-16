package com.elfmcys.ysm.natives.storage;

import com.elfmcys.ysm.diagnostics.StorageTrace.Event;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.natives.NativeObject;
import com.elfmcys.ysm.proto.storage.ReferenceBatchProto;
import com.elfmcys.ysm.proto.storage.StorageReplyProto;
import java.io.IOException;
import java.lang.ref.Reference;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import us.hebi.quickbuf.ProtoMessage;
import us.hebi.quickbuf.ProtoSink;

/** Keeps operation, result copying, and physical close in one resource window. */
abstract class NativeBusinessObject extends NativeObject {
    private boolean closed;
    private ByteBuffer requestBuffer;
    private ProtoSink requestSink;
    private StorageTrace.Origin openTrace;
    private String database;
    private String location;

    protected NativeBusinessObject(State state) {
        super(state);
    }

    @FunctionalInterface
    interface RequestOperation {
        ByteBuffer apply(int size, long token);
    }

    // Encoding must run inside execute's monitor, after the closed check and before the JNI operation.
    final LongFunction<ByteBuffer> request(ProtoMessage<?> message, RequestOperation operation) {
        return token -> operation.apply(encodeRequest(message), token);
    }

    private int encodeRequest(ProtoMessage<?> message) {
        if (!Thread.holdsLock(this) || closed)
            throw new IllegalStateException("Storage request outside the database operation");
        try {
            int size = message.getSerializedSize();
            if (size == 0)
                return 0;
            if (size < 0)
                throw new IllegalArgumentException("Storage request exceeds Java buffer size");
            if (requestBuffer == null || requestBuffer.capacity() < size) {
                // Growth can revoke the old address even if adopting its replacement fails.
                requestBuffer = null;
                requestSink = null;
                var buffer = Objects.requireNonNull(nReserveRequest(get(), size), "Missing storage request buffer");
                requestSink = ProtoSink.newDirectSink();
                requestBuffer = buffer;
            }
            requestSink.setOutput(requestBuffer.clear().limit(size));
            message.writeTo(requestSink);
            requestSink.checkNoSpaceLeft();
            return size;
        } catch (IOException | RuntimeException | Error failure) {
            throw new StorageDeliveryException(StorageDeliveryException.CommitState.NOT_COMMITTED, failure);
        }
    }

    private static native ByteBuffer nReserveRequest(long handle, int size);

    final <T> StorageResult<T> execute(String action, NativeCancellation cancelled, LongFunction<ByteBuffer> operation,
        Function<StorageReplyProto, List<T>> payload) {
        return execute(action, false, cancelled, operation, payload);
    }

    final <T> StorageResult<T> change(String action, NativeCancellation cancelled, LongFunction<ByteBuffer> operation,
        Function<StorageReplyProto, List<T>> payload) {
        return execute(action, true, cancelled, operation, payload);
    }

    private synchronized <T> StorageResult<T> execute(String action, boolean mutation, NativeCancellation cancelled,
        LongFunction<ByteBuffer> operation, Function<StorageReplyProto, List<T>> payload) {
        Objects.requireNonNull(cancelled);
        if (closed)
            return StorageResult.refused(StorageResult.Failure.CLOSED);
        try {
            return observe(action, mutation,
                cancelled.borrow(token -> StorageWire.read(get(), () -> operation.apply(token), payload)));
        } catch (StorageDeliveryException failure) {
            deliveryFailure(action, mutation, failure);
            throw failure;
        } finally {
            Reference.reachabilityFence(this);
        }
    }

    final StorageResult<Void> complete(String action, NativeCancellation cancelled,
        LongFunction<ByteBuffer> operation) {
        return change(action, cancelled, operation, result -> List.of());
    }

    final StorageResult<Long> queryUsage(String action, NativeCancellation cancelled,
        LongFunction<ByteBuffer> operation) {
        return execute(action, cancelled, operation, StorageWire::usage);
    }

    final StorageResult<CacheStorageTypes.References> queryReferences(String action, List<Hash256> containers,
        NativeCancellation cancelled, RequestOperation operation) {
        if (containers.isEmpty() || containers.size() > StorageResult.MAXIMUM_ROWS)
            throw new IllegalArgumentException("Invalid reference batch");
        var keys = containers.stream().map(Hash256::toString).toList();
        var batch = ReferenceBatchProto.newBuilder().addAllContainers(keys).build();
        return execute(action, cancelled, request(batch, operation),
            result -> StorageWire.references(result, keys.size()));
    }

    final synchronized StorageResult<Void> recover(String action, Supplier<ByteBuffer> operation) {
        if (closed)
            return StorageResult.refused(StorageResult.Failure.CLOSED);
        try {
            return observe(action, false, StorageWire.read(get(), operation, result -> List.of()));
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
        requestSink = null;
        requestBuffer = null;
        super.close();
        if (openTrace != null && openTrace.enabled())
            openTrace.direct("db_handle_close database=" + database + " path=" + location);
    }
}
