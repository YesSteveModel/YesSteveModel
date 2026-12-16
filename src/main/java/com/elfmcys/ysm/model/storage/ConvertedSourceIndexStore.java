package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.natives.storage.NativeCacheCatalog;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.*;
import com.elfmcys.ysm.natives.storage.StorageResult;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Scope source facts and converted ownership. The root gate orders mutations with retention and deletion. */
public final class ConvertedSourceIndexStore {
    private final ConvertedScope scope;
    private final AtomicSharedCache cache;
    private final CacheDatabase<NativeCacheCatalog> index;
    private final String key;

    public ConvertedSourceIndexStore(ConvertedScope scope, AtomicSharedCache cache) {
        this.scope = Objects.requireNonNull(scope);
        this.cache = Objects.requireNonNull(cache);
        index = cache.catalog();
        key = java.util.Base64.getEncoder().encodeToString(
            scope.dataIdentity().getBytes(java.nio.charset.StandardCharsets.UTF_8)) + ":" + scope.version()
            + ":directory-inline-6:" + com.elfmcys.ysm.format.schema.model.ModelFileConstant.CURRENT_VERSION;
    }

    public ConvertedScope scope() {
        return scope;
    }

    public Path root() {
        return cache.root();
    }

    public String cacheVersion() {
        return scope.version();
    }

    public String key() {
        return key;
    }

    public Optional<ConvertedSourceIndex> find(String source) throws IOException {
        return Optional.ofNullable(findAll(List.of(source)).get(source));
    }

    /** Pins all matching productions under the same access gate as the lookup. Missing keys have no map entry. */
    public Map<String, ConvertedSourceIndex> findAll(List<String> sources) throws IOException {
        sources.forEach(ConvertedSourceIndex::normalizeRawRelativePath);
        return cache.coordinator().acquire(() -> {
            var result = StorageIndex.require(index.read((db, token) -> db.lookupSources(key, sources, token)));
            var entries = new LinkedHashMap<String, ConvertedSourceIndex>();
            for (var value : result.rows()) {
                if (value.converted().isPresent()) {
                    var entry = entry(value);
                    cache.coordinator().retainUnderAccess(Pool.CONVERTED, entry.location());
                    entries.put(value.source(), entry);
                }
            }
            return Map.copyOf(entries);
        });
    }

    private ConvertedSourceIndex entry(Source value) throws IOException {
        var object = value.converted().orElseThrow();
        if (!scope.version().equals(object.cacheVersion()))
            throw new IOException("Converted cache version mismatch for " + value.source());
        try {
            return new ConvertedSourceIndex(value.identity(), value.source(), object.cacheVersion(), object.location(),
                cache.path(Pool.CONVERTED, object.location().fileId()), value.observation(), value.diagnostics(),
                value.metadataDigest().orElseThrow());
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid converted cache entry for " + value.source(), invalid);
        }
    }

    public Map<String, ConvertedSourceIndex> read() throws IOException {
        return cache.coordinator().acquire(() -> {
            var entries = new LinkedHashMap<String, ConvertedSourceIndex>();
            var after = "";
            while (true) {
                var cursor = after;
                var result = StorageIndex.require(index.read((db, token) -> db.pageSources(key, cursor, token)));
                if (result.rows().isEmpty())
                    return Map.copyOf(entries);
                for (var value : result.rows()) {
                    if (value.converted().isPresent())
                        entries.put(value.source(), entry(value));
                    after = value.source();
                }
            }
        });
    }

    /** Publishes only this completed production. An instance collision is an explicit invariant failure. */
    public ConvertedSourceIndex publish(ConvertedSourceIndex value) throws IOException {
        publishAll(List.of(value));
        return value;
    }

    /** Every supplied file must already be fully verified and published. No partial index update on rejection. */
    public void publishAll(List<ConvertedSourceIndex> values) throws IOException {
        var sources = new ArrayList<Source>(values.size());
        for (var value : values) {
            if (!value.cacheVersion().equals(scope.version())
                || !value.file().equals(cache.path(Pool.CONVERTED, value.location().fileId())))
                throw new IllegalArgumentException("Converted publication does not belong to this schema and pool");
            var object = new Converted(value.location(), key, value.cacheVersion(), value.identity(), true);
            sources.add(new Source(value.rawRelativePath(), value.identity(), Optional.of(object), value.observation(),
                value.diagnostics(), Optional.of(value.metadataDigest())));
        }
        cache.coordinator().acquire(() -> {
            for (var value : values)
                cache.coordinator().retainUnderAccess(Pool.CONVERTED, value.location());
            var result = StorageIndex.require(index.execute((db, token) -> db.publishSources(key, sources, token)));
            if (!result.committed())
                throw new IOException("Converted publication was rejected: " + result);
            return null;
        });
    }

    public java.util.concurrent.CompletionStage<StorageResult<Void>> revokeAsync(Location location) {
        try {
            return cache.coordinator().acquire(() -> index.submit((db, token) -> db.revokeConverted(location, token)));
        } catch (IOException failure) {
            return java.util.concurrent.CompletableFuture.failedFuture(failure);
        }
    }

    public void revoke(Location location) throws IOException {
        cache.coordinator().acquire(() -> {
            var result = index.execute((db, token) -> db.revokeConverted(location, token));
            if (result.outcome() != StorageResult.Outcome.REJECTED || result.failure() != StorageResult.Failure.NONE)
                StorageIndex.require(result);
            return null;
        });
    }

    public void replace(Collection<ConvertedSourceIndex> retained) throws IOException {
        replaceScopes(Set.of("custom", "auth", "builtin"), retained);
    }

    public void replaceScopes(Set<String> namespaces, Collection<ConvertedSourceIndex> retained) throws IOException {
        var references = new LinkedHashMap<String, com.elfmcys.ysm.model.domain.ModelFileIdentity>();
        retained.forEach(value -> references.put(value.rawRelativePath(), value.identity()));
        replaceScopes(namespaces, retained, references);
    }

    /** Reconciles only fully observed namespaces; other scopes and incomplete roots retain their source facts. */
    public void replaceScopes(Set<String> namespaces, Collection<ConvertedSourceIndex> retained,
        Map<String, com.elfmcys.ysm.model.domain.ModelFileIdentity> references) throws IOException {
        cache.coordinator().acquire(() -> {
            var converted = retained.stream().map(ConvertedSourceIndex::rawRelativePath)
                .collect(java.util.stream.Collectors.toSet());
            var batch = new ArrayList<SourceReference>(StorageResult.MAXIMUM_ROWS);
            for (var reference : references.entrySet()) {
                if (converted.contains(reference.getKey()))
                    continue;
                batch.add(new SourceReference(reference.getKey(), reference.getValue()));
                if (batch.size() == StorageResult.MAXIMUM_ROWS) {
                    StorageIndex.require(index.execute((db, token) -> db.publishSourceReferences(key, batch, token)));
                    batch.clear();
                }
            }
            if (!batch.isEmpty())
                StorageIndex.require(index.execute((db, token) -> db.publishSourceReferences(key, batch, token)));
            var obsolete = new java.util.ArrayList<String>();
            var after = "";
            while (true) {
                var cursor = after;
                var rows = StorageIndex.require(index.read((db, token) -> db.pageSources(key, cursor, token))).rows();
                if (rows.isEmpty())
                    break;
                for (var value : rows) {
                    var source = value.source();
                    int separator = source.indexOf('/');
                    if (separator <= 0 || separator == source.length() - 1)
                        throw new IOException("Missing namespace or path in catalog source: " + source);
                    if (namespaces.contains(source.substring(0, separator)) && !references.containsKey(source))
                        obsolete.add(source);
                    after = source;
                }
            }
            for (var start = 0; start < obsolete.size(); start += StorageResult.MAXIMUM_ROWS) {
                var page = obsolete.subList(start, Math.min(start + StorageResult.MAXIMUM_ROWS, obsolete.size()));
                StorageIndex.require(index.execute((db, token) -> db.finishScan(key, page, token)));
            }
            return null;
        });
    }
}
