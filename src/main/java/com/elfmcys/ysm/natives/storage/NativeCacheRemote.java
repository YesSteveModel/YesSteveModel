package com.elfmcys.ysm.natives.storage;

import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.proto.storage.*;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.function.Function;
import static com.elfmcys.ysm.natives.storage.CacheStorageTypes.*;

/**
 * Owns new-layout remote exact locations, accepted content references and usage.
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
 * Seam: implements [typed cache persistence](docs/architecture/model-management/storage/overview.md#数据库执行).
 */
public final class NativeCacheRemote extends NativeBusinessObject implements NativeArtifactIndex {
    private static final Function<State, NativeCacheRemote> FACTORY = NativeCacheRemote::new;

    private NativeCacheRemote(State state) {
        super(state);
    }

    public static NativeCacheRemote open(Path layoutRoot, NativeCancellation cancelled) {
        return open(layoutRoot, cancelled, false);
    }

    /** Opens a required maintenance index without initializing a missing source authority. */
    public static NativeCacheRemote openExisting(Path layoutRoot, NativeCancellation cancelled) {
        return open(layoutRoot, cancelled, true);
    }

    private static NativeCacheRemote open(Path layoutRoot, NativeCancellation cancelled, boolean existingOnly) {
        var root = Objects.requireNonNull(layoutRoot).toAbsolutePath().normalize().toString();
        return Objects.requireNonNull(cancelled).borrow(token -> StorageWire.open("remote", root,
            schema -> nOpen(root, existingOnly, token, schema), handle -> adopt(handle, FACTORY)));
    }

    public StorageResult<ExactFile> lookupExact(NativeArtifactIndex.ExactKind kind, String key,
        NativeCancellation cancelled) {
        requireKind(kind);
        StorageWire.key(key);
        return execute("lookupExact", cancelled, token -> nLookupExact(get(), kind.nativeId(), key, token),
            BakeWire::exactFiles);
    }

    public StorageResult<Optional<ExactFile>> lookupExactMany(ExactKind kind, List<String> keys,
        NativeCancellation cancelled) {
        requireKind(kind);
        var message = StorageWire.keys(keys);
        return execute("lookupExactMany", cancelled,
            request(message, (size, token) -> nLookupExactMany(get(), kind.nativeId(), size, token)),
            result -> BakeWire.matches(result, message.keys().size()));
    }

    public StorageResult<Void> publishExactMany(ExactKind kind, Map<String, ExactFile> files,
        NativeCancellation cancelled) {
        requireKind(kind);
        var message = BakeWire.publications(kind, files);
        return complete("publishExactMany", cancelled,
            request(message, (size, token) -> nPublishExactMany(get(), kind.nativeId(), size, token)));
    }

    /** Publishes verified metadata and its accepted source identity in one transaction. */
    public StorageResult<Void> publishMetadata(String source, Location location, ModelFileIdentity identity,
        NativeCancellation cancelled) {
        return publishMetadataMany(List.of(new Metadata(source, location, identity)), cancelled);
    }

    public record Metadata(String source, Location location, ModelFileIdentity identity) {
        public Metadata {
            StorageWire.key(source);
            Objects.requireNonNull(location);
            Objects.requireNonNull(identity);
        }
    }

    public StorageResult<Void> publishMetadataMany(List<Metadata> rows, NativeCancellation cancelled) {
        StorageWire.checkBatch(rows.size());
        var batch = RemoteMetadataBatchProto.newBuilder();
        for (var row : rows)
            batch.addRows(RemoteMetadataProto.newBuilder().setSource(row.source())
                .setFile(BakeWire.toProto(row.location())).setModel(row.identity().modelId().toString())
                .setContainer(row.identity().containerId().toString()).build());
        return complete("publishMetadata", cancelled,
            request(batch.build(), (size, token) -> nPublishMetadata(get(), size, token)));
    }

    public StorageResult<References> references(Hash256 container, NativeCancellation cancelled) {
        return referencesMany(List.of(container), cancelled);
    }

    /** Reads a nonempty, bounded batch in input order under one database snapshot. */
    public StorageResult<References> referencesMany(List<Hash256> containers, NativeCancellation cancelled) {
        return queryReferences("referencesMany", containers, cancelled,
            (size, token) -> nReferencesMany(get(), size, token));
    }

    private static void requireKind(NativeArtifactIndex.ExactKind kind) {
        Objects.requireNonNull(kind);
        if (kind != NativeArtifactIndex.ExactKind.METADATA && kind != NativeArtifactIndex.ExactKind.CHUNK
            && kind != NativeArtifactIndex.ExactKind.PREVIEW)
            throw new IllegalArgumentException("Artifact kind belongs to a different index");
    }

    /** Source retention is an accepted full content identity; mere metadata/chunk presence is insufficient. */
    public StorageResult<Void> setReference(String source, ModelFileIdentity identity, boolean present,
        NativeCancellation cancelled) {
        return setReferences(List.of(new SourceReference(source, identity)), present, cancelled);
    }

    public StorageResult<Void> setReferences(List<SourceReference> rows, boolean present,
        NativeCancellation cancelled) {
        StorageWire.checkBatch(rows.size());
        var batch = CatalogSourceReferencesProto.newBuilder();
        for (var row : rows)
            batch.addRows(CatalogSourceReferenceProto.newBuilder().setSource(row.source())
                .setModel(row.identity().modelId().toString()).setContainer(row.identity().containerId().toString())
                .build());
        return complete("setReferences", cancelled,
            request(batch.build(), (size, token) -> nSetReferences(get(), size, present, token)));
    }

    /** Requires proof of first establishment or complete coverage of all applicable remote sources. */
    public StorageResult<Void> setReferencesComplete(boolean complete, NativeCancellation cancelled) {
        return complete("setReferencesComplete", cancelled, token -> nSetReferencesComplete(get(), complete, token));
    }

    public StorageResult<Void> maxUsage(Hash256 container, long utcSeconds, NativeCancellation cancelled) {
        return maxUsage(Map.of(container, utcSeconds), cancelled);
    }

    public StorageResult<Void> maxUsage(Map<Hash256, Long> rows, NativeCancellation cancelled) {
        StorageWire.checkBatch(rows.size());
        var batch = RemoteUsageBatchProto.newBuilder();
        rows.forEach((container, seconds) -> {
            if (seconds < 0)
                throw new IllegalArgumentException("Negative usage time");
            batch.addRows(RemoteUsageProto.newBuilder().setContainer(container.toString()).setSeconds(seconds).build());
        });
        return complete("maxUsage", cancelled, request(batch.build(), (size, token) -> nMaxUsage(get(), size, token)));
    }

    public StorageResult<Long> readUsage(Hash256 container, NativeCancellation cancelled) {
        Objects.requireNonNull(container);
        return queryUsage("readUsage", cancelled, token -> nReadUsage(get(), container.toString(), token));
    }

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

    private static native long nOpen(String root, boolean existingOnly, long cancelled,
        java.util.function.IntConsumer schemaCommitted);

    private static native ByteBuffer nLookupExact(long handle, int kind, String key, long cancelled);

    private static native ByteBuffer nLookupExactMany(long handle, int kind, int size, long cancelled);

    private static native ByteBuffer nPublishExactMany(long handle, int kind, int size, long cancelled);

    private static native ByteBuffer nPublishMetadata(long handle, int size, long cancelled);

    private static native ByteBuffer nReferencesMany(long handle, int size, long cancelled);

    private static native ByteBuffer nSetReferences(long handle, int size, boolean present, long cancelled);

    private static native ByteBuffer nSetReferencesComplete(long handle, boolean complete, long cancelled);

    private static native ByteBuffer nMaxUsage(long handle, int size, long cancelled);

    private static native ByteBuffer nReadUsage(long handle, String container, long cancelled);
}
