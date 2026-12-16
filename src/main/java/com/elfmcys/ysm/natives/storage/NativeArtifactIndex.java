package com.elfmcys.ysm.natives.storage;

import com.elfmcys.ysm.natives.NativeCancellation;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import com.elfmcys.ysm.proto.storage.StorageArtifactKind;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.ExactFile;

/** Integer-file exact index for preview or remote payloads. Bake has an independent authority. */
public interface NativeArtifactIndex extends AutoCloseable {
    enum ExactKind {
        METADATA, CHUNK, PREVIEW;

        int nativeId() {
            return StorageArtifactKind.valueOf(name()).getNumber();
        }
    }

    StorageResult<ExactFile> lookupExact(ExactKind kind, String exactKey, NativeCancellation cancelled);

    /** Results follow input order and retain missing entries and duplicate keys. */
    StorageResult<Optional<ExactFile>> lookupExactMany(ExactKind kind, List<String> keys, NativeCancellation cancelled);

    default StorageResult<Void> publishExact(ExactKind kind, String exactKey, ExactFile file,
        NativeCancellation cancelled) {
        return publishExactMany(kind, Map.of(exactKey, file), cancelled);
    }

    StorageResult<Void> publishExactMany(ExactKind kind, Map<String, ExactFile> files, NativeCancellation cancelled);

    @Override
    void close();
}
