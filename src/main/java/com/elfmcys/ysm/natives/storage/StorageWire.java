package com.elfmcys.ysm.natives.storage;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.natives.storage.StorageDeliveryException.CommitState;
import com.elfmcys.ysm.proto.storage.*;
import com.google.common.base.Utf8;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import us.hebi.quickbuf.ProtoSource;

/** Decodes the DB's borrowed buffer before another operation or close can invalidate it. */
final class StorageWire {
    private StorageWire() {}

    static List<Long> usage(StorageReplyProto result) {
        if (result.outcomeUnsafe() == StorageOutcome.MISSING)
            return List.of();
        if (result.outcomeUnsafe() != StorageOutcome.FOUND || result.count().orElseThrow() != 1
            || phase(result) != CommitState.NOT_COMMITTED)
            throw new IllegalStateException("Invalid native usage result");
        return List.of(nonnegative(result.number().orElseThrow()));
    }

    static List<CacheStorageTypes.References> references(StorageReplyProto result, int expected) {
        if (result.outcomeUnsafe() != StorageOutcome.FOUND || result.count().orElseThrow() != expected
            || phase(result) != CommitState.NOT_COMMITTED)
            throw new IllegalStateException("Invalid native reference result");
        var rows = new ArrayList<CacheStorageTypes.References>(expected);
        for (var item : result.references()) {
            var state = switch (item.state()) {
                case REFERENCED -> CacheStorageTypes.ReferenceState.REFERENCED;
                case UNREFERENCED -> CacheStorageTypes.ReferenceState.UNREFERENCED;
                case UNKNOWN -> CacheStorageTypes.ReferenceState.UNKNOWN;
                case UNRECOGNIZED -> throw new IllegalStateException("Invalid reference state");
            };
            rows.add(new CacheStorageTypes.References(state, item.domains(), item.incompleteDomains()));
        }
        return rows;
    }

    static <T> StorageResult<T> read(long handle, Supplier<ByteBuffer> operation,
        Function<StorageReplyProto, List<T>> payload) {
        ByteBuffer borrowed = null;
        CommitState commit = null;
        try {
            borrowed = Objects.requireNonNull(operation.get(), "Missing storage reply");
            // Quickbuf's default mode copies values. Never expose a view into the reusable DB buffer.
            var reply = StorageReplyProto.parseFrom(ProtoSource.newDirectSource().setInput(borrowed));
            commit = phase(reply);
            validateHeader(reply, commit);
            var outcome = StorageResult.Outcome.valueOf(reply.outcomeUnsafe().name());
            var failure = StorageResult.Failure.valueOf(reply.failureUnsafe().name());
            try {
                var rows = switch (outcome) {
                    case FOUND, MISSING, COMMITTED -> payload.apply(reply);
                    default -> List.<T>of();
                };
                if (rows.size() != reply.count().orElseThrow())
                    throw new IllegalStateException("Incomplete native storage result payload");
                return new StorageResult<>(outcome, failure, commit, rows);
            } catch (InvalidValue invalid) {
                return new StorageResult<>(StorageResult.Outcome.FAILED, StorageResult.Failure.CONTENT, commit,
                    List.of());
            }
        } catch (StorageDeliveryException failure) {
            throw failure;
        } catch (IOException | RuntimeException | Error failure) {
            if (commit == null)
                commit = failurePhase(handle, borrowed != null);
            throw new StorageDeliveryException(commit, failure);
        }
    }

    private static CommitState failurePhase(long handle, boolean borrowed) {
        if (handle == 0)
            return CommitState.UNKNOWN;
        try {
            return commitState(TransactionPhase.forNumber(nFailurePhase(handle, borrowed)));
        } catch (RuntimeException | Error unavailable) {
            return CommitState.UNKNOWN;
        }
    }

    static <T extends NativeBusinessObject> T open(String database, String path, ToLongFunction<IntConsumer> operation,
        LongFunction<T> adoption) {
        var trace = StorageTrace.capture();
        var opened = trace == null ? null : new SchemaCommit(trace, path);
        T owner = null;
        try {
            long handle = operation.applyAsLong(opened);
            if (handle == 0)
                throw new IllegalStateException("Native storage did not deliver a database handle");
            owner = adoption.apply(handle);
            StorageResult<Void> result = read(handle, () -> nOpenReply(handle), ignored -> List.of());
            if (result.outcome() != StorageResult.Outcome.FOUND) {
                if (trace != null && trace.enabled())
                    trace.direct("db_open database=" + database + " path=" + path + " outcome=" + result.outcome()
                        + " reason=" + result.failure());
                throw new StorageResult.OpenException(result);
            }
            if (result.commitState() != CommitState.NOT_COMMITTED)
                throw new IllegalStateException("Native storage open returned a transaction");
            owner.attached(trace, database, path);
            if (trace != null && trace.enabled())
                trace.direct("db_open database=" + database + " path=" + path
                    + (opened.created ? " outcome=initialized" : " outcome=reopened"));
            var adopted = owner;
            owner = null;
            return adopted;
        } catch (StorageResult.OpenException | StorageDeliveryException failure) {
            throw failure;
        } catch (RuntimeException | Error failure) {
            if (trace != null && trace.enabled())
                trace.direct("db_open database=" + database + " path=" + path + " outcome=delivery_failed");
            throw new StorageDeliveryException(CommitState.UNKNOWN, failure);
        } finally {
            if (owner != null)
                owner.close();
        }
    }

    private static final class SchemaCommit implements IntConsumer {
        private final StorageTrace.Origin trace;
        private final String path;
        private boolean created;

        SchemaCommit(StorageTrace.Origin trace, String path) {
            this.trace = trace;
            this.path = path;
        }

        @Override
        public void accept(int role) {
            created = true;
            if (trace.enabled()) {
                var code = DatabaseRole.forNumber(role);
                var database =
                    code == DatabaseRole.UNRECOGNIZED ? "role_" + role : code.name().toLowerCase(java.util.Locale.ROOT);
                trace.direct("db_create database=" + database + " path=" + path + " outcome=committed");
            }
        }
    }

    private static CommitState phase(StorageReplyProto reply) {
        return commitState(reply.phase().orElseThrow());
    }

    static void validateHeader(StorageReplyProto header, CommitState phase) {
        var outcome = header.outcome().orElse(StorageOutcome.UNRECOGNIZED);
        var failure = header.failure().orElse(StorageFailure.UNRECOGNIZED);
        int count = header.count().orElse(-1);
        if (outcome == StorageOutcome.UNRECOGNIZED || failure == StorageFailure.UNRECOGNIZED || count < 0
            || count > StorageResult.MAXIMUM_ROWS)
            throw new IllegalStateException("Incomplete native storage result header");
        int rows = (header.number().isPresent() ? 1 : 0) + header.references().size() + header.preferences().size()
            + header.roaming().size() + header.modelIds().size() + header.locations().size()
            + header.bakeObjects().size() + header.sources().size() + header.converted().size() + header.scopes().size()
            + header.maintenance().size() + header.matches().size() + header.fileIds().size();
        if (rows != count)
            throw new IllegalStateException("Inconsistent storage reply size");
        boolean succeeded =
            outcome == StorageOutcome.FOUND || outcome == StorageOutcome.MISSING || outcome == StorageOutcome.COMMITTED;
        if ((succeeded && failure != StorageFailure.NONE)
            || ((outcome == StorageOutcome.FAILED || outcome == StorageOutcome.CANCELLED)
                && failure == StorageFailure.NONE)
            || (outcome == StorageOutcome.COMMITTED && phase != CommitState.COMMITTED)
            || ((outcome == StorageOutcome.FOUND || outcome == StorageOutcome.MISSING)
                && phase != CommitState.NOT_COMMITTED)
            || ((!succeeded || outcome == StorageOutcome.MISSING) && count != 0))
            throw new IllegalStateException("Inconsistent native storage result header");
    }

    private static CommitState commitState(TransactionPhase phase) {
        return switch (phase) {
            case NOT_COMMITTED -> CommitState.NOT_COMMITTED;
            case COMMITTED -> CommitState.COMMITTED;
            case ROLLED_BACK -> CommitState.ROLLED_BACK;
            case UNKNOWN -> CommitState.UNKNOWN;
            case UNRECOGNIZED -> throw new IllegalStateException("Unknown native transaction phase");
        };
    }

    static boolean scalarBoolean(StorageReplyProto reply) {
        long value = reply.number().orElseThrow();
        if (value != 0 && value != 1)
            throw invalidValue(new IllegalArgumentException("Invalid storage boolean"));
        return value != 0;
    }

    static void checkBatch(int size) {
        if (size < 1 || size > StorageResult.MAXIMUM_ROWS)
            throw new IllegalArgumentException("Invalid storage batch size");
    }

    static StorageKeysProto keys(List<String> values) {
        checkBatch(values.size());
        var message = StorageKeysProto.newBuilder();
        for (var value : values)
            message.addKeys(key(value));
        return message.build();
    }

    static List<Long> allocations(StorageReplyProto reply, int requested) {
        var rows = reply.number().isPresent() ? List.of(reply.number().orElseThrow()) : List.copyOf(reply.fileIds());
        if (rows.isEmpty() || rows.size() > requested)
            throw new IllegalStateException("Invalid file ID allocation");
        return rows;
    }

    static String key(String value) {
        Objects.requireNonNull(value);
        if (value.indexOf('\0') >= 0 || Utf8.encodedLength(value) > 4096)
            throw new IllegalArgumentException("Storage key exceeds bounds");
        return value;
    }

    static RuntimeException invalidValue(RuntimeException cause) {
        return new InvalidValue(cause);
    }

    private static long nonnegative(long value) {
        if (value < 0)
            throw new IllegalStateException("Native storage result number is absent");
        return value;
    }

    private static final class InvalidValue extends RuntimeException {
        private InvalidValue(RuntimeException cause) {
            super(cause);
        }
    }

    private static native ByteBuffer nOpenReply(long handle);

    private static native int nFailurePhase(long handle, boolean borrowed);
}
