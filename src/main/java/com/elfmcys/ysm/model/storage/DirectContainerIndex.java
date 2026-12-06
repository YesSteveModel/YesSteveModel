package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.natives.storage.StorageResult;
import java.io.IOException;
import java.util.Optional;

/** Retains validated direct-container metadata and preview declarations by exact container digest. */
public final class DirectContainerIndex {
    private static final String PROFILE = "direct-inline-2/";
    private final AtomicSharedCache cache;
    private final CacheDatabase<com.elfmcys.ysm.natives.storage.NativeCacheCatalog> index;

    DirectContainerIndex(AtomicSharedCache cache) {
        this.cache = cache;
        index = cache.catalog();
    }

    public Optional<UniBuffer> find(Hash256 container) throws IOException {
        try {
            var result =
                StorageIndex.require(index.read((db, cancelled) -> db.lookupDirectory(PROFILE + container, cancelled)));
            return result.outcome() == StorageResult.Outcome.MISSING ? Optional.empty()
                : Optional.of(result.rows().get(0));
        } catch (IOException failure) {
            CacheReadFailure.miss(container, failure);
            com.elfmcys.ysm.YesSteveModel.LOGGER.warn("Direct metadata lookup failed: {}", container, failure);
            return Optional.empty();
        }
    }

    public void publish(Hash256 container, UniBuffer prefix) throws IOException {
        try {
            cache.coordinator().acquire(() -> {
                StorageIndex.require(
                    index.execute((db, cancelled) -> db.publishDirectory(PROFILE + container, prefix, cancelled)));
                return null;
            });
        } catch (IOException failure) {
            CacheReadFailure.miss(container, failure);
            com.elfmcys.ysm.YesSteveModel.LOGGER.warn("Direct metadata was not persisted: {}", container, failure);
        }
    }
}
