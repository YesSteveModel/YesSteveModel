package com.elfmcys.ysm.model.storage;

import java.io.IOException;
import java.util.Base64;

public final class TestPreviews {
    private static final byte[] BLANK_PNG = Base64.getDecoder()
        .decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");

    private TestPreviews() {}

    public static PreviewStore.PendingPreview pending() throws IOException {
        return PreviewStore.pending(com.elfmcys.ysm.buffer.ArrayBuffer.borrow(BLANK_PNG));
    }

    public static PreviewStore.EncodedPreview blank() throws IOException {
        return PreviewStore.decode(BLANK_PNG);
    }

    public static java.nio.file.Path index(java.nio.file.Path root, com.elfmcys.ysm.model.domain.Hash256 id,
        java.nio.file.Path file) throws IOException {
        return index(root, id, java.nio.file.Files.readAllBytes(file));
    }

    /** Fixture bytes can deliberately fail media admission but always have a matching storage digest. */
    public static java.nio.file.Path index(java.nio.file.Path root, com.elfmcys.ysm.model.domain.Hash256 id,
        byte[] bytes) throws IOException {
        try (var cache = new AtomicSharedCache(root);
            var staging = cache.reserve(com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool.CATALOG_PREVIEW)) {
            staging.file().writeBytes(bytes);
            var digest = TestCacheFiles.hash(bytes);
            return staging.publish(file -> true, move -> {
                move.run();
                cache.catalogIndex().publishPreview(id.toString(), staging.location(), digest);
            });
        }
    }
}
