package com.elfmcys.ysm.model.catalog.content;

import com.elfmcys.ysm.format.parser.RawCompileResult;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.util.BufferHash;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.CacheReadFailure;
import com.elfmcys.ysm.model.storage.ConvertedSourceIndex;
import com.elfmcys.ysm.model.storage.ModelHashMismatchException;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Location;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import org.jetbrains.annotations.Nullable;

public final class ConvertedContainerAdmission {
    private ConvertedContainerAdmission() {}

    public static Optional<ModelFileIdentity> findIdentity(AtomicSharedCache cache, ConvertedSourceIndex entry,
        @Nullable String originVer) throws IOException {
        cache.coordinator().retain(Pool.CONVERTED, entry.location());
        try (var representation = ManagedContainer.readConvertedMetadata(entry, cache)) {
            if (originVer != null
                && !originVer.equals(representation.view().getManifest().info().properties().originVer()))
                return Optional.empty();
            return Optional.of(representation.identity());
        } catch (IOException invalid) {
            CacheReadFailure.miss(entry.file(), invalid);
            return Optional.empty();
        }
    }

    public static Stored commit(RawCompileResult compiled, CatalogLocation location, AtomicSharedCache.Staging staging)
        throws IOException {
        if (!compiled.stagedContainer().equals(staging.path()))
            throw new IllegalArgumentException("Compiler did not use caller-owned staging");
        final ModelFileIdentity identity;
        final Hash256 metadataDigest;
        try (var checked = ManagedContainer.verifyCachedFile(staging.file())) {
            identity = checked.identity();
            metadataDigest = new Hash256(BufferHash.blake3(checked.metadataPrefix().orElseThrow()));
        }
        if (!compiled.modelHash().equals(identity.modelId()))
            throw new ModelHashMismatchException(location, compiled.modelHash(), identity.modelId());
        // The same exclusively owned channel has not changed since complete verification.
        var target = staging.publish(file -> true, AtomicSharedCache.AtomicReplacement::run);
        return new Stored(staging.location(), identity, target, metadataDigest);
    }

    public record Stored(Location location, ModelFileIdentity identity, Path file, Hash256 metadataDigest) {
        public java.util.UUID instance() {
            return location.instance();
        }
    }
}
