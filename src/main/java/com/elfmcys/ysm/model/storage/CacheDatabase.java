package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.natives.storage.StorageResult;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.function.BiFunction;
import java.util.function.Function;

/** New-layout typed database access. Callers hold the root mutation gate for changes affecting file ownership. */
public final class CacheDatabase<R extends AutoCloseable> {
    private final AtomicSharedCache cache;
    private final DatabaseWork.Resource<R> resource;

    CacheDatabase(AtomicSharedCache cache, BiFunction<Path, NativeCancellation, R> factory) {
        this.cache = cache;
        resource = cache.databaseWork().createResource(token -> factory.apply(cache.layoutRoot(), token));
    }

    public <T> StorageResult<T> execute(DatabaseWork.Operation<R, T> operation) throws IOException {
        return execute(operation, true);
    }

    /** Native database access owns its path checks; a lookup does not qualify any candidate payload path. */
    public <T> StorageResult<T> read(DatabaseWork.Operation<R, T> operation) throws IOException {
        return execute(operation, false);
    }

    private <T> StorageResult<T> execute(DatabaseWork.Operation<R, T> operation, boolean mutation) throws IOException {
        return enqueue(operation, mutation).await();
    }

    /** The job owns admission through physical execution, including caller cancellation. */
    public <T> CompletionStage<StorageResult<T>> submit(DatabaseWork.Operation<R, T> operation) throws IOException {
        return submitJob(operation).result();
    }

    <T> DatabaseWork.Job<T> submitJob(DatabaseWork.Operation<R, T> operation) throws IOException {
        return enqueue(operation, true);
    }

    private <T> DatabaseWork.Job<T> enqueue(DatabaseWork.Operation<R, T> operation, boolean mutation)
        throws IOException {
        Function<NativeCancellation, StorageResult<T>> task = token -> resource.run((db, active) -> {
            if (mutation) {
                try {
                    cache.guard().verify();
                } catch (IOException | SecurityException failure) {
                    return new StorageResult<T>(StorageResult.Outcome.FAILED, StorageResult.Failure.ACCESS_IO, false,
                        List.of());
                }
            }
            return operation.run(db, active);
        }, token);
        return cache.databaseWork().submitTask(task, cache.coordinator().borrow());
    }
}
