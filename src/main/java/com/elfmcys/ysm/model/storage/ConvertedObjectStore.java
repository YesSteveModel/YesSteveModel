package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.natives.storage.CacheStorageTypes.*;
import java.io.IOException;
import java.util.Objects;

/** Flat converted pool. The caller owns staging through conversion and complete publication. */
public final class ConvertedObjectStore {
    private final AtomicSharedCache cache;

    public ConvertedObjectStore(AtomicSharedCache cache) {
        this.cache = Objects.requireNonNull(cache);
    }

    public AtomicSharedCache.Staging stage() throws IOException {
        return cache.reserve(Pool.CONVERTED);
    }

    /** Requires the cleanup owner's continuous exclusive window through revocation and physical deletion. */
    public boolean delete(Converted object) throws IOException {
        return cache.coordinator().acquire(() -> {
            cache.coordinator().requireCleanup();
            if (cache.coordinator().retained(Pool.CONVERTED, object.location()))
                return false;
            var revoked = cache.catalog().execute((db, token) -> db.revokeConverted(object.location(), token));
            if (revoked.outcome() == com.elfmcys.ysm.natives.storage.StorageResult.Outcome.REJECTED
                && revoked.failure() == com.elfmcys.ysm.natives.storage.StorageResult.Failure.NONE)
                return false;
            StorageIndex.require(revoked);
            if (!revoked.committed())
                return false;
            cache.guard().deleteFileIfPresent(cache.path(Pool.CONVERTED, object.location().fileId()));
            var forgotten = StorageIndex
                .require(cache.catalog().execute((db, token) -> db.forgetConverted(object.location(), token)));
            if (!forgotten.committed())
                throw new IOException("Converted ownership changed during reclamation");
            return true;
        });
    }
}
