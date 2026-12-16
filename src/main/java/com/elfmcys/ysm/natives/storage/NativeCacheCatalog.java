package com.elfmcys.ysm.natives.storage;

import com.elfmcys.ysm.format.parser.RawModelDiagnostic;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.proto.storage.*;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.Function;
import static com.elfmcys.ysm.natives.storage.CacheStorageTypes.*;

/**
 * Owns new-layout source facts, converted ownership, preview proofs and root maintenance state.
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
 * Seam: implements [typed cache persistence](docs/architecture/model-management/storage/overview.md#共享存储与清理).
 */
public final class NativeCacheCatalog extends NativeBusinessObject implements NativeArtifactIndex {
    private static final Function<State, NativeCacheCatalog> FACTORY = NativeCacheCatalog::new;

    private NativeCacheCatalog(State state) {
        super(state);
    }

    public static NativeCacheCatalog open(Path layoutRoot, NativeCancellation cancelled) {
        return open(layoutRoot, cancelled, false);
    }

    /** Opens a required maintenance index without initializing a missing source authority. */
    public static NativeCacheCatalog openExisting(Path layoutRoot, NativeCancellation cancelled) {
        return open(layoutRoot, cancelled, true);
    }

    private static NativeCacheCatalog open(Path layoutRoot, NativeCancellation cancelled, boolean existingOnly) {
        var root = Objects.requireNonNull(layoutRoot).toAbsolutePath().normalize().toString();
        return Objects.requireNonNull(cancelled).borrow(token -> StorageWire.open("catalog", root,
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
        if (kind != NativeArtifactIndex.ExactKind.PREVIEW)
            throw new IllegalArgumentException("Artifact kind belongs to a different index");
    }

    public StorageResult<Source> lookupSource(String scope, String source, NativeCancellation cancelled) {
        return lookupSources(scope, List.of(source), cancelled);
    }

    /** Scan pages can contain untrusted paths. Isolate unrepresentable keys before requesting a shared lookup. */
    public static boolean acceptsSourceKey(String source) {
        try {
            StorageWire.key(source);
            return !source.isEmpty();
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    /** Only hits are returned, keyed by source path. A malformed hit fails the whole snapshot. */
    public StorageResult<Source> lookupSources(String scope, List<String> sources, NativeCancellation cancelled) {
        StorageWire.key(scope);
        return execute("lookupSources", cancelled,
            request(StorageWire.keys(sources), (size, token) -> nLookupSources(get(), scope, size, token)),
            NativeCacheCatalog::sources);
    }

    /** Bounded source-key pages; only an empty page ends traversal. Calls share no snapshot. */
    public StorageResult<Source> pageSources(String scope, String source, NativeCancellation cancelled) {
        StorageWire.key(scope);
        StorageWire.key(source);
        return execute("pageSources", cancelled, token -> nPageSources(get(), scope, source, token),
            NativeCacheCatalog::sources);
    }

    public StorageResult<Void> publishSource(String scope, Source source, NativeCancellation cancelled) {
        return publishSources(scope, List.of(source), cancelled);
    }

    /** All productions, source links and ordered diagnostics are accepted or rejected together. */
    public StorageResult<Void> publishSources(String scope, List<Source> sources, NativeCancellation cancelled) {
        StorageWire.key(scope);
        if (scope.isEmpty() || sources.isEmpty() || sources.size() > StorageResult.MAXIMUM_ROWS)
            throw new IllegalArgumentException("Invalid source publication batch");
        var batch = CatalogSourcesProto.newBuilder();
        for (var source : sources)
            batch.addRows(encode(scope, source));
        return complete("publishSources", cancelled,
            request(batch.build(), (length, token) -> nPublishSources(get(), scope, length, token)));
    }

    private static CatalogSourceProto encode(String scope, Source source) {
        var object = source.converted();
        if (object.isPresent() && !scope.equals(object.get().scope()))
            throw new IllegalArgumentException("Converted scope mismatch");
        var row = CatalogSourceProto.newBuilder().setSource(source.source())
            .setModel(source.identity().modelId().toString()).setContainer(source.identity().containerId().toString());
        source.observation().ifPresent(hash -> row.setObservation(hash.toString()));
        source.metadataDigest().ifPresent(hash -> row.setMetadataDigest(hash.toString()));
        object
            .ifPresent(value -> row.setConverted(CatalogConvertedProto.newBuilder().setFileId(value.location().fileId())
                .setInstance(value.location().instance().toString()).setScope(value.scope())
                .setCacheVersion(value.cacheVersion()).setModel(value.identity().modelId().toString())
                .setContainer(value.identity().containerId().toString()).setReusable(value.reusable()).build()));
        for (var diagnostic : source.diagnostics())
            row.addDiagnostics(
                CatalogDiagnosticProto.newBuilder().setKind(DiagnosticKind.valueOf(diagnostic.kind().name()))
                    .setLocation(diagnostic.location()).setDetail(diagnostic.detail())
                    .setSegmentIndex(diagnostic.segmentIndex()).setSourceOffset(diagnostic.sourceOffset()).build());
        return row.build();
    }

    private static Converted converted(CatalogConvertedProto row) {
        return new Converted(new Location(row.fileId(), UUID.fromString(row.instance())), row.scope(),
            row.cacheVersion(), new ModelFileIdentity(ModelId.parse(row.model()), Hash256.parse(row.container())),
            row.reusable());
    }

    private static List<Converted> convertedRows(StorageReplyProto result) {
        if (result.count().orElseThrow() == 0)
            return List.of();
        try {
            return result.converted().stream().map(NativeCacheCatalog::converted).toList();
        } catch (IllegalArgumentException invalid) {
            throw StorageWire.invalidValue(invalid);
        }
    }

    private static Optional<Hash256> digest(String value) {
        return value.isEmpty() ? Optional.empty() : Optional.of(Hash256.parse(value));
    }

    private static List<Source> sources(StorageReplyProto result) {
        if (result.count().orElseThrow() == 0)
            return List.of();
        try {
            return result.sources().stream().map(row -> {
                var identity = new ModelFileIdentity(ModelId.parse(row.model()), Hash256.parse(row.container()));
                var diagnostics = row.diagnostics().stream()
                    .map(item -> new RawModelDiagnostic(RawModelDiagnostic.Kind.valueOf(item.kind().name()),
                        item.location(), item.detail(), item.segmentIndex(), item.sourceOffset()))
                    .toList();
                return new Source(row.source(), identity, row.converted().map(NativeCacheCatalog::converted),
                    digest(row.observation()), diagnostics, digest(row.metadataDigest()));
            }).toList();
        } catch (IllegalArgumentException invalid) {
            throw StorageWire.invalidValue(invalid);
        }
    }

    /** Commits one nonempty, bounded batch. Replaced sources lose their converted links and payloads. */
    public StorageResult<Void> publishSourceReferences(String scope, List<SourceReference> sources,
        NativeCancellation cancelled) {
        StorageWire.key(scope);
        int size = sources.size();
        if (scope.isEmpty() || size == 0 || size > StorageResult.MAXIMUM_ROWS)
            throw new IllegalArgumentException("Invalid source reference batch");
        var rows = CatalogSourceReferencesProto.newBuilder();
        for (var source : sources)
            rows.addRows(CatalogSourceReferenceProto.newBuilder().setSource(source.source())
                .setModel(source.identity().modelId().toString())
                .setContainer(source.identity().containerId().toString()).build());
        var message = rows.build();
        return complete("publishSourceReferences", cancelled,
            request(message, (length, token) -> nPublishSourceReferences(get(), scope, length, token)));
    }

    /** Register before publishing a scan; set complete only after all source facts and retirements are committed. */
    public StorageResult<Void> setScopeComplete(String scope, boolean complete, NativeCancellation cancelled) {
        return setScopesComplete(List.of(scope), complete, cancelled);
    }

    public StorageResult<Void> setScopesComplete(List<String> scopes, boolean complete, NativeCancellation cancelled) {
        return complete("setScopesComplete", cancelled,
            request(StorageWire.keys(scopes), (size, token) -> nSetScopesComplete(get(), size, complete, token)));
    }

    public StorageResult<Void> finishScan(String scope, List<String> obsoleteSources, NativeCancellation cancelled) {
        StorageWire.key(scope);
        var message =
            obsoleteSources.isEmpty() ? StorageKeysProto.newBuilder().build() : StorageWire.keys(obsoleteSources);
        return complete("finishScan", cancelled,
            request(message, (length, token) -> nFinishScan(get(), scope, length, token)));
    }

    /** Includes retired and unlinked productions across all scopes and schemas, ordered by unsigned file ID. */
    public StorageResult<Converted> pageConverted(OptionalLong afterId, NativeCancellation cancelled) {
        Objects.requireNonNull(afterId);
        return execute("pageConverted", cancelled,
            token -> nPageConverted(get(), afterId.isPresent(), afterId.orElse(0), token),
            NativeCacheCatalog::convertedRows);
    }

    /** Requires proof of first establishment or complete coverage of all applicable source domains. */
    public StorageResult<Void> setReferencesComplete(boolean complete, NativeCancellation cancelled) {
        return complete("setReferencesComplete", cancelled, token -> nSetReferencesComplete(get(), complete, token));
    }

    public StorageResult<Scope> pageScopes(String afterScope, NativeCancellation cancelled) {
        StorageWire.key(afterScope);
        return execute("pageScopes", cancelled, token -> nPageScopes(get(), afterScope, token),
            result -> result.count().orElseThrow() == 0 ? List.of()
                : result.scopes().stream().map(row -> new Scope(row.scope(), row.complete())).toList());
    }

    public StorageResult<Converted> pageConvertedScope(String scope, OptionalLong afterId,
        NativeCancellation cancelled) {
        StorageWire.key(scope);
        Objects.requireNonNull(afterId);
        return execute("pageConvertedScope", cancelled,
            token -> nPageConvertedScope(get(), scope, afterId.isPresent(), afterId.orElse(0), token),
            NativeCacheCatalog::convertedRows);
    }

    public StorageResult<Maintenance> readMaintenance(NativeCancellation cancelled) {
        return execute("readMaintenance", cancelled, token -> nReadMaintenance(get(), token),
            result -> result.count().orElseThrow() == 0 ? List.of() : result.maintenance().stream()
                .map(row -> new Maintenance(row.lastSuccessUtc(), row.resetRevision(), row.pendingAll())).toList());
    }

    /** Atomically clears the date and advances a non-wrapping revision; a plain reset preserves pending all. */
    public StorageResult<Void> resetMaintenance(boolean requestAll, NativeCancellation cancelled) {
        return complete("resetMaintenance", cancelled, token -> nResetMaintenance(get(), requestAll, token));
    }

    /**
     * After the whole prune succeeds, records UTC seconds and consumes all only if the accepted revision still matches.
     */
    public StorageResult<Void> completeMaintenance(long acceptedRevision, long utcSeconds,
        NativeCancellation cancelled) {
        if (utcSeconds < 0)
            throw new IllegalArgumentException("Negative maintenance time");
        return complete("completeMaintenance", cancelled,
            token -> nCompleteMaintenance(get(), acceptedRevision, utcSeconds, token));
    }

    /** Revokes only this production, preserves source facts and ownership, and rejects a different instance. */
    public StorageResult<Void> revokeConverted(Location location, NativeCancellation cancelled) {
        return revokeConverted(List.of(location), cancelled);
    }

    public StorageResult<Void> revokeConverted(List<Location> locations, NativeCancellation cancelled) {
        return complete("revokeConverted", cancelled,
            request(BakeWire.locations(locations), (size, token) -> nRevokeConverted(get(), size, token)));
    }

    /** Requires physical deletion to have succeeded or found no file; a still qualified object is rejected. */
    public StorageResult<Void> forgetConverted(Location location, NativeCancellation cancelled) {
        return forgetConverted(List.of(location), cancelled);
    }

    public StorageResult<Void> forgetConverted(List<Location> locations, NativeCancellation cancelled) {
        return complete("forgetConverted", cancelled,
            request(BakeWire.locations(locations), (size, token) -> nForgetConverted(get(), size, token)));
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

    private static native long nOpen(String root, boolean existingOnly, long cancelled,
        java.util.function.IntConsumer schemaCommitted);

    private static native ByteBuffer nLookupExact(long handle, int kind, String key, long cancelled);

    private static native ByteBuffer nLookupExactMany(long handle, int kind, int size, long cancelled);

    private static native ByteBuffer nPublishExactMany(long handle, int kind, int size, long cancelled);

    private static native ByteBuffer nReferencesMany(long handle, int size, long cancelled);

    private static native ByteBuffer nLookupSources(long handle, String scope, int size, long cancelled);

    private static native ByteBuffer nPageSources(long handle, String scope, String source, long cancelled);

    private static native ByteBuffer nPublishSources(long handle, String scope, int size, long cancelled);

    private static native ByteBuffer nPublishSourceReferences(long handle, String scope, int size, long cancelled);

    private static native ByteBuffer nSetScopesComplete(long handle, int size, boolean complete, long cancelled);

    private static native ByteBuffer nFinishScan(long handle, String scope, int size, long cancelled);

    private static native ByteBuffer nPageConverted(long handle, boolean hasAfter, long after, long cancelled);

    private static native ByteBuffer nSetReferencesComplete(long handle, boolean complete, long cancelled);

    private static native ByteBuffer nPageScopes(long handle, String after, long cancelled);

    private static native ByteBuffer nPageConvertedScope(long handle, String scope, boolean hasAfter, long after,
        long cancelled);

    private static native ByteBuffer nReadMaintenance(long handle, long cancelled);

    private static native ByteBuffer nResetMaintenance(long handle, boolean all, long cancelled);

    private static native ByteBuffer nCompleteMaintenance(long handle, long revision, long utc, long cancelled);

    private static native ByteBuffer nRevokeConverted(long handle, int size, long cancelled);

    private static native ByteBuffer nForgetConverted(long handle, int size, long cancelled);
}
