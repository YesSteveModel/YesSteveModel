package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.natives.storage.CacheStorageTypes.*;
import com.elfmcys.ysm.natives.storage.NativeBakeIndex;
import com.elfmcys.ysm.natives.storage.StorageResult;
import java.io.IOException;
import java.util.List;
import java.util.Optional;

/** Region-owned bake qualifications. Reads never create the bake database; candidates are retained before delivery. */
public final class BakeIndexStore {
    private final AtomicSharedCache cache;
    private final CacheDatabase<NativeBakeIndex> reads;
    private final CacheDatabase<NativeBakeIndex> writes;

    BakeIndexStore(AtomicSharedCache cache) {
        this.cache = cache;
        reads = new CacheDatabase<>(cache,
            (root, token) -> NativeBakeIndex.openReadOnly(root, token)
                .orElseThrow(() -> new StorageResult.OpenException(
                    new StorageResult<>(StorageResult.Outcome.MISSING, StorageResult.Failure.NONE, false, List.of()))));
        writes = new CacheDatabase<>(cache, NativeBakeIndex::open);
    }

    List<Long> allocate(int count) throws IOException {
        return StorageIndex.require(writes.execute((db, token) -> db.allocate(count, token))).rows();
    }

    public Optional<Location> find(BakeKey key) throws IOException {
        return cache.coordinator().acquire(() -> {
            var result = StorageIndex.require(reads.read((db, token) -> db.lookupExact(key, token)));
            if (result.outcome() == StorageResult.Outcome.MISSING)
                return Optional.empty();
            var location = result.rows().get(0);
            cache.coordinator().retainUnderAccess(Pool.BAKE, location);
            return Optional.of(location);
        });
    }

    public void publish(BakeKey key, Location location) throws IOException {
        cache.coordinator().acquire(() -> {
            StorageIndex.require(writes.execute((db, token) -> db.publish(new BakeObject(location, key), token)));
            return null;
        });
    }

    /** Revokes only the physical instance that failed after lookup. */
    public void revoke(Location location) throws IOException {
        cache.coordinator().acquire(() -> {
            StorageIndex.require(writes.execute((db, token) -> db.revoke(location, token)));
            return null;
        });
    }
}
