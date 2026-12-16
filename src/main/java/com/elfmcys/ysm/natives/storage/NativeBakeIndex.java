package com.elfmcys.ysm.natives.storage;

import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.proto.storage.BakeKeysProto;
import com.elfmcys.ysm.proto.storage.BakeObjectsProto;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import static com.elfmcys.ysm.natives.storage.CacheStorageTypes.*;

/**
 * Owns new-layout geometry and complete animation-set qualifications and retained object ownership.
 *
 * <p>
 * Requires: the caller supplies the fixed, guarded CACHE/f root. Published files are complete and independently
 * validated; file retention and deletion exclusion belong to the region owner.
 *
 * <p>
 * Failure: operations return {@link StorageResult}; delivery failure preserves the known commit state in
 * {@link StorageDeliveryException}. Open rejects invalid existing databases without replacement. No operation retries.
 *
 * <p>
 * Execution: blocking calls belong to DatabaseWork. Operations, result copying and close are serialized per owner;
 * cancellation uses its independent token. Results are snapshots and do not retain the native owner.
 *
 * <p>
 * Seam: implements [typed cache
 * persistence](docs/architecture/model-management/storage/derived-artifacts.md#seam-contract).
 */
public final class NativeBakeIndex extends NativeBusinessObject {
    private static final Function<State, NativeBakeIndex> FACTORY = NativeBakeIndex::new;

    private NativeBakeIndex(State state) {
        super(state);
    }

    public static NativeBakeIndex open(Path layoutRoot, NativeCancellation cancelled) {
        var root = Objects.requireNonNull(layoutRoot).toAbsolutePath().normalize().toString();
        return Objects.requireNonNull(cancelled).borrow(token -> StorageWire.open("bake", root,
            schema -> nOpen(root, false, token, schema), handle -> adopt(handle, FACTORY)));
    }

    public StorageResult<Void> revoke(Location location, NativeCancellation cancelled) {
        return revoke(List.of(location), cancelled);
    }

    public StorageResult<Void> revoke(List<Location> locations, NativeCancellation cancelled) {
        return complete("revoke", cancelled,
            request(BakeWire.locations(locations), (size, token) -> nRevoke(get(), size, token)));
    }

    /** Requires physical deletion to have succeeded or found no file; a qualified object is rejected. */
    public StorageResult<Void> forget(Location location, NativeCancellation cancelled) {
        return forget(List.of(location), cancelled);
    }

    public StorageResult<Void> forget(List<Location> locations, NativeCancellation cancelled) {
        return complete("forget", cancelled,
            request(BakeWire.locations(locations), (size, token) -> nForget(get(), size, token)));
    }

    /** An absent new-layout database returns empty; access, identity and content failures remain failures. */
    public static Optional<NativeBakeIndex> openReadOnly(Path layoutRoot, NativeCancellation cancelled) {
        var root = Objects.requireNonNull(layoutRoot).toAbsolutePath().normalize().toString();
        try {
            return Optional.of(Objects.requireNonNull(cancelled).borrow(token -> StorageWire.open("bake", root,
                schema -> nOpen(root, true, token, schema), handle -> adopt(handle, FACTORY))));
        } catch (StorageResult.OpenException failure) {
            if (failure.result().outcome() == StorageResult.Outcome.MISSING)
                return Optional.empty();
            throw failure;
        }
    }

    public StorageResult<Location> lookupExact(BakeKey key, NativeCancellation cancelled) {
        Objects.requireNonNull(key);
        var message = BakeWire.toProto(key);
        return execute("lookupExact", cancelled,
            request(message, (length, token) -> nLookupExact(get(), length, token)), BakeWire::locations);
    }

    public StorageResult<Optional<Location>> lookupExactMany(List<BakeKey> keys, NativeCancellation cancelled) {
        StorageWire.checkBatch(keys.size());
        var message = BakeKeysProto.newBuilder().addAllKeys(keys.stream().map(BakeWire::toProto).toList()).build();
        return execute("lookupExactMany", cancelled,
            request(message, (size, token) -> nLookupExactMany(get(), size, token)), result -> BakeWire
                .matches(result, message.keys().size()).stream().map(row -> row.map(ExactFile::location)).toList());
    }

    /** A negative result avoids constructing expected; a positive result does not validate any payload. */
    public StorageResult<Boolean> hasPartition(Partition partition, NativeCancellation cancelled) {
        Objects.requireNonNull(partition);
        var message = BakeWire.toProto(partition);
        return execute("hasPartition", cancelled,
            request(message, (length, token) -> nHasPartition(get(), length, token)),
            result -> List.of(StorageWire.scalarBoolean(result)));
    }

    public StorageResult<Void> publish(BakeObject object, NativeCancellation cancelled) {
        return publishMany(List.of(object), cancelled);
    }

    public StorageResult<Void> publishMany(List<BakeObject> objects, NativeCancellation cancelled) {
        StorageWire.checkBatch(objects.size());
        var message =
            BakeObjectsProto.newBuilder().addAllRows(objects.stream().map(BakeWire::toProto).toList()).build();
        return complete("publish", cancelled, request(message, (length, token) -> nPublish(get(), length, token)));
    }

    /** Includes retired productions and every ABI/schema, ordered by unsigned file ID; pages share no snapshot. */
    public StorageResult<BakeObject> pageObjects(OptionalLong afterId, NativeCancellation cancelled) {
        Objects.requireNonNull(afterId);
        return execute("pageObjects", cancelled,
            token -> nPageObjects(get(), afterId.isPresent(), afterId.orElse(0), token), BakeWire::objects);
    }

    /** Includes retired ownership so allocator reconstruction cannot reuse an unfinished deletion. */
    public StorageResult<Boolean> ownsFile(long fileId, NativeCancellation cancelled) {
        return execute("ownsFile", cancelled, token -> nOwnsFile(get(), fileId, token),
            result -> List.of(StorageWire.scalarBoolean(result)));
    }

    private static native ByteBuffer nOwnsFile(long handle, long id, long cancelled);

    public StorageResult<Long> allocate(NativeCancellation cancelled) {
        return allocate(1, cancelled);
    }

    /** May return a shorter block at a signed boundary or when a retired object still owns a number. */
    public StorageResult<Long> allocate(int count, NativeCancellation cancelled) {
        StorageWire.checkBatch(count);
        return change("allocate", cancelled, token -> nAllocate(get(), count, token),
            result -> StorageWire.allocations(result, count));
    }

    private static native ByteBuffer nAllocate(long handle, int count, long cancelled);

    private static native long nOpen(String root, boolean readOnly, long cancelled,
        java.util.function.IntConsumer schemaCommitted);

    private static native ByteBuffer nRevoke(long handle, int size, long cancelled);

    private static native ByteBuffer nForget(long handle, int size, long cancelled);

    private static native ByteBuffer nLookupExact(long handle, int size, long cancelled);

    private static native ByteBuffer nLookupExactMany(long handle, int size, long cancelled);

    private static native ByteBuffer nHasPartition(long handle, int size, long cancelled);

    private static native ByteBuffer nPublish(long handle, int size, long cancelled);

    private static native ByteBuffer nPageObjects(long handle, boolean hasAfter, long after, long cancelled);
}
