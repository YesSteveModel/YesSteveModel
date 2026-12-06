package com.elfmcys.ysm.model.storage;

import java.util.Objects;
import java.util.Optional;
import org.jetbrains.annotations.Nullable;

/** Storage provenance captured when content is admitted, independent of its publication. */
public record ContentStorageBinding(CacheRegion region, Kind kind, Optional<Converted> converted) {
    public ContentStorageBinding withConverted(ConvertedSourceIndex value, @Nullable ConvertedSourceIndexStore owner) {
        return new ContentStorageBinding(region, kind, Optional.of(new Converted(value.location(), owner)));
    }

    public PreviewStore previews() {
        return region.previews(kind);
    }

    public void reportCorruption(java.util.function.Consumer<java.io.IOException> reporter) {
        if (converted.isEmpty() || converted.get().owner() == null)
            return;
        var value = converted.get();
        value.owner().revokeAsync(value.location()).whenComplete((result, failure) -> {
            if (failure != null)
                reporter.accept(new java.io.IOException("Converted revocation failed", failure));
            else if (!result.succeeded()
                && !(result.outcome() == com.elfmcys.ysm.natives.storage.StorageResult.Outcome.REJECTED
                    && result.failure() == com.elfmcys.ysm.natives.storage.StorageResult.Failure.NONE))
                reporter.accept(new java.io.IOException("Converted revocation failed: " + result));
        });
    }

    public record Converted(com.elfmcys.ysm.natives.storage.CacheStorageTypes.Location location,
        @Nullable ConvertedSourceIndexStore owner) {
    }

    public ContentStorageBinding {
        Objects.requireNonNull(region, "region");
        Objects.requireNonNull(converted, "converted");
        Objects.requireNonNull(kind, "kind");
    }

    public static ContentStorageBinding local(CacheRegion region) {
        return new ContentStorageBinding(region, Kind.LOCAL, Optional.empty());
    }

    public static ContentStorageBinding builtin(CacheRegion region) {
        return new ContentStorageBinding(region, Kind.BUILTIN, Optional.empty());
    }

    public static ContentStorageBinding remote(CacheRegion region) {
        return new ContentStorageBinding(region, Kind.REMOTE, Optional.empty());
    }

    public enum Kind {
        LOCAL, BUILTIN, REMOTE
    }
}
