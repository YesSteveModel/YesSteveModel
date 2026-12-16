package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.format.parser.RawModelDiagnostic;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelId;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** The only persisted converted-source mapping. */
public record ConvertedSourceIndex(ModelFileIdentity identity, String rawRelativePath, String cacheVersion,
    com.elfmcys.ysm.natives.storage.CacheStorageTypes.Location location, java.nio.file.Path file,
    Optional<Hash256> observation, List<RawModelDiagnostic> diagnostics, Hash256 metadataDigest) {
    public ConvertedSourceIndex {
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(location, "location");
        file = Objects.requireNonNull(file, "file").toAbsolutePath().normalize();
        Objects.requireNonNull(observation, "observation");
        diagnostics = List.copyOf(diagnostics);
        Objects.requireNonNull(metadataDigest, "metadataDigest");
        rawRelativePath = normalizeRawRelativePath(rawRelativePath);
        cacheVersion = Objects.requireNonNull(cacheVersion, "cacheVersion");
        if (cacheVersion.isBlank()) {
            throw new IllegalArgumentException("Cache schema version must not be blank");
        }
    }

    public ModelId modelId() {
        return identity.modelId();
    }

    public java.util.UUID instance() {
        return location.instance();
    }

    public Hash256 containerId() {
        return identity.containerId();
    }

    static String normalizeRawRelativePath(String value) {
        Objects.requireNonNull(value, "rawRelativePath");
        if (value.isEmpty() || value.startsWith("/") || value.endsWith("/") || value.indexOf('\\') >= 0
            || value.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid raw relative path: " + value);
        }
        for (var segment : value.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                throw new IllegalArgumentException("Invalid raw relative path: " + value);
            }
        }
        return value;
    }
}
