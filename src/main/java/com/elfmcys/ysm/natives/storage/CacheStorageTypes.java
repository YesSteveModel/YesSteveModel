package com.elfmcys.ysm.natives.storage;

import com.elfmcys.ysm.format.parser.RawModelDiagnostic;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.proto.storage.DatabaseRole;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

/** Values for the private CACHE/f layout. Index results are candidates, not file or content validation. */
public final class CacheStorageTypes {
    private CacheStorageTypes() {}

    private static native String nDirectory(int role);

    public enum Pool {
        CONVERTED(DatabaseRole.CATALOG, "converted"), CATALOG_PREVIEW(DatabaseRole.CATALOG, "preview"),
        METADATA(DatabaseRole.REMOTE, "metadata"), CHUNK(DatabaseRole.REMOTE, "chunk"),
        REMOTE_PREVIEW(DatabaseRole.REMOTE, "preview"), BAKE(DatabaseRole.BAKE, "objects");

        private final DatabaseRole role;
        private final String name;
        private volatile String directory;

        Pool(DatabaseRole role, String name) {
            this.role = role;
            this.name = name;
        }

        public String directory() {
            // Resolve lazily after JNI initialization. Native owns the epoch and database path.
            var path = directory;
            if (path == null)
                directory = path = Objects.requireNonNull(nDirectory(role.getNumber())) + "/" + name;
            return path;
        }

        public java.nio.file.Path path(java.nio.file.Path cacheRoot) {
            return cacheRoot.resolve("f").resolve(directory());
        }
    }

    /** The long carries all 64 bits; negative Java values are valid IDs. */
    public static String formatFileId(long fileId) {
        return HexFormat.of().toHexDigits(fileId);
    }

    public static long parseFileId(String text) {
        Objects.requireNonNull(text);
        if (text.length() != 16 || !text.chars().allMatch(c -> c >= '0' && c <= '9' || c >= 'a' && c <= 'f'))
            throw new IllegalArgumentException("Invalid cache file ID");
        return Long.parseUnsignedLong(text, 16);
    }

    public record Location(long fileId, UUID instance) {
        public Location {
            Objects.requireNonNull(instance);
        }
    }

    public record ExactFile(Location location, Optional<Hash256> contentHash) {
        public ExactFile {
            Objects.requireNonNull(location);
            Objects.requireNonNull(contentHash);
        }

        public long fileId() {
            return location.fileId();
        }
    }

    public record Converted(Location location, String scope, String cacheVersion, ModelFileIdentity identity,
        boolean reusable) {
        public Converted {
            Objects.requireNonNull(location);
            StorageWire.key(scope);
            StorageWire.key(cacheVersion);
            Objects.requireNonNull(identity);
        }
    }

    public record Source(String source, ModelFileIdentity identity, Optional<Converted> converted,
        Optional<Hash256> observation, List<RawModelDiagnostic> diagnostics, Optional<Hash256> metadataDigest) {
        public Source {
            StorageWire.key(source);
            if (source.isEmpty())
                throw new IllegalArgumentException("Empty source key");
            Objects.requireNonNull(identity);
            Objects.requireNonNull(converted);
            Objects.requireNonNull(observation);
            Objects.requireNonNull(metadataDigest);
            diagnostics = List.copyOf(diagnostics);
            if (converted.isPresent() != metadataDigest.isPresent()
                || converted.isEmpty() && (observation.isPresent() || !diagnostics.isEmpty()))
                throw new IllegalArgumentException("Invalid converted source evidence");
            if (converted.isPresent() && (!converted.get().identity().equals(identity) || !converted.get().reusable()))
                throw new IllegalArgumentException("Converted source identity mismatch");
        }
    }

    public record SourceReference(String source, ModelFileIdentity identity) {
        public SourceReference {
            StorageWire.key(source);
            if (source.isEmpty())
                throw new IllegalArgumentException("Empty source key");
            Objects.requireNonNull(identity);
        }
    }

    public record Scope(String scope, boolean complete) {
        public Scope {
            StorageWire.key(scope);
        }
    }

    public enum ReferenceState {
        REFERENCED, UNREFERENCED, UNKNOWN
    }

    /** Absence is conclusive only within every registered source domain's maintained coverage. */
    public record References(ReferenceState state, long domains, long incompleteDomains) {
        public References {
            Objects.requireNonNull(state);
            if (domains < 0 || incompleteDomains < 0 || incompleteDomains > domains)
                throw new IllegalArgumentException("Invalid reference coverage");
        }
    }

    public record Maintenance(OptionalLong lastSuccessUtc, long resetRevision, boolean pendingAll) {
        public Maintenance {
            Objects.requireNonNull(lastSuccessUtc);
            if (lastSuccessUtc.isPresent() && lastSuccessUtc.getAsLong() < 0)
                throw new IllegalArgumentException("Negative maintenance time");
        }
    }

    public enum BakeKind {
        GEOMETRY, ANIMATION, SHADER_PROGRAM
    }

    public record Partition(BakeKind kind, String cacheVersion, Hash256 container, String binding, String purpose) {
        public Partition {
            Objects.requireNonNull(kind);
            StorageWire.key(cacheVersion);
            Objects.requireNonNull(container);
            StorageWire.key(binding);
            StorageWire.key(purpose);
        }
    }

    /** Identity supplied independently by the consumer; no separate host engine ABI gate is introduced. */
    public record BakeKey(Partition partition, String exact, String abi, String capability, String enginePackage,
        String compilation, String frozen) {
        public BakeKey {
            Objects.requireNonNull(partition);
            StorageWire.key(exact);
            StorageWire.key(abi);
            StorageWire.key(capability);
            StorageWire.key(enginePackage);
            StorageWire.key(compilation);
            StorageWire.key(frozen);
        }
    }

    public record BakeObject(Location location, BakeKey key, boolean retired) {
        public BakeObject(Location location, BakeKey key) {
            this(location, key, false);
        }

        public BakeObject {
            Objects.requireNonNull(location);
            Objects.requireNonNull(key);
        }
    }
}
