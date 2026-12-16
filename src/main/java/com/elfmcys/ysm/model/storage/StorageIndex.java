package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.natives.storage.NativeArtifactIndex;
import com.elfmcys.ysm.natives.storage.StorageResult;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Location;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.ExactFile;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.concurrent.CompletionStage;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Pins a business index to one guarded cache region. Synchronous calls belong to file or catalog workers; database
 * callbacks must not wait for this adapter.
 *
 * <p>
 * Ownership: the cache retains this capability, and DatabaseWork closes its lazy resource after draining work.
 *
 * <p>
 * Seam: consumes [database execution](docs/architecture/model-management/storage/overview.md#数据库执行).
 */
public final class StorageIndex<R extends NativeArtifactIndex> {
    private final AtomicSharedCache cache;
    private final DatabaseWork.Resource<R> resource;

    private final Pool previewPool;

    StorageIndex(AtomicSharedCache cache, Pool previewPool, BiFunction<Path, NativeCancellation, R> factory) {
        this.cache = cache;
        this.previewPool = previewPool;
        resource = cache.databaseWork().createResource(cancelled -> {
            try {
                var guard = cache.guard();
                guard.verify();
                return factory.apply(cache.layoutRoot(), cancelled);
            } catch (IOException | SecurityException failure) {
                throw new StorageResult.OpenException(accessFailure());
            }
        });
    }

    public <T> StorageResult<T> execute(DatabaseWork.Operation<R, T> operation) throws IOException {
        return execute(operation, true);
    }

    private <T> StorageResult<T> execute(DatabaseWork.Operation<R, T> operation, boolean mutation) throws IOException {
        return submitJob(operation, mutation).await();
    }

    public <T> CompletionStage<StorageResult<T>> submit(DatabaseWork.Operation<R, T> operation) {
        try {
            return submitJob(operation, true).result();
        } catch (IOException failure) {
            return java.util.concurrent.CompletableFuture.failedFuture(failure);
        }
    }

    private <T> DatabaseWork.Job<T> submitJob(DatabaseWork.Operation<R, T> operation, boolean mutation)
        throws IOException {
        Function<NativeCancellation, StorageResult<T>> task = cancelled -> run(operation, cancelled, mutation);
        return cache.databaseWork().submitTask(task, cache.coordinator().borrow());
    }

    private <T> StorageResult<T> run(DatabaseWork.Operation<R, T> operation, NativeCancellation token,
        boolean mutation) {
        return resource.run((index, cancelled) -> {
            if (mutation) {
                try {
                    cache.guard().verify();
                } catch (IOException | SecurityException failure) {
                    return accessFailure();
                }
            }
            return operation.run(index, cancelled);
        }, token);
    }

    private static <T> StorageResult<T> accessFailure() {
        return new StorageResult<>(StorageResult.Outcome.FAILED, StorageResult.Failure.ACCESS_IO, false, List.of());
    }

    public static <T> StorageResult<T> require(StorageResult<T> result) throws IOException {
        if (result.failure() == StorageResult.Failure.CANCELLED || result.outcome() == StorageResult.Outcome.CANCELLED)
            throw new java.util.concurrent.CancellationException("Storage index operation cancelled");
        if (result.failure() == StorageResult.Failure.CLOSED)
            throw new java.nio.channels.ClosedChannelException();
        if (result.failure() == StorageResult.Failure.INTERNAL)
            throw new IllegalStateException("Storage index reported an internal failure");
        if (!result.succeeded())
            throw new IOException("Storage index failed: " + result.failure() + " committed=" + result.committed());
        return result;
    }

    public Pool pool(NativeArtifactIndex.ExactKind kind) {
        return switch (kind) {
            case PREVIEW -> previewPool;
            case METADATA -> Pool.METADATA;
            case CHUNK -> Pool.CHUNK;
        };
    }

    public Optional<ExactFile> find(NativeArtifactIndex.ExactKind kind, String key) throws IOException {
        return cache.coordinator().acquire(() -> {
            var result = require(execute((index, cancelled) -> index.lookupExact(kind, key, cancelled), false));
            if (result.outcome() == StorageResult.Outcome.MISSING)
                return Optional.empty();
            var value = result.rows().get(0);
            cache.coordinator().retainUnderAccess(pool(kind), value.location());
            return Optional.of(value);
        });
    }

    /** One bounded snapshot. Callers decide whether to start another page after cancellation or close. */
    public List<Optional<ExactFile>> findPage(NativeArtifactIndex.ExactKind kind, List<String> keys)
        throws IOException {
        var page = List.copyOf(keys);
        return cache.coordinator().acquire(() -> {
            var files = require(execute((db, token) -> db.lookupExactMany(kind, page, token), false)).rows();
            for (var candidate : files) {
                if (candidate.isPresent())
                    cache.coordinator().retainUnderAccess(pool(kind), candidate.get().location());
            }
            return files;
        });
    }

    /** Caller holds publication eligibility for every file until this transaction returns. */
    public void publishMany(NativeArtifactIndex.ExactKind kind, Map<String, Location> locations) throws IOException {
        var files = new LinkedHashMap<String, ExactFile>();
        locations.forEach((key, location) -> files.put(key, new ExactFile(location, Optional.empty())));
        cache.coordinator().acquire(() -> {
            require(execute((db, token) -> db.publishExactMany(kind, files, token)));
            return null;
        });
    }

    public void publish(NativeArtifactIndex.ExactKind kind, String key, Location location) throws IOException {
        publish(kind, key, new ExactFile(location, Optional.empty()));
    }

    public void publishPreview(String key, Location location, Hash256 digest) throws IOException {
        publish(NativeArtifactIndex.ExactKind.PREVIEW, key, new ExactFile(location, Optional.of(digest)));
    }

    private void publish(NativeArtifactIndex.ExactKind kind, String key, ExactFile file) throws IOException {
        cache.coordinator().acquire(() -> {
            require(execute((index, cancelled) -> index.publishExact(kind, key, file, cancelled)));
            return null;
        });
    }
}
