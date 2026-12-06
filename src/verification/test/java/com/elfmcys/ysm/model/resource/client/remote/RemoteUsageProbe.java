package com.elfmcys.ysm.model.resource.client.remote;

import com.elfmcys.ysm.AssetPaths;
import com.elfmcys.ysm.format.container.AssetContainerView.ChunkInfo;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.storage.ModelStorageInfra;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool;
import com.elfmcys.ysm.natives.storage.NativeArtifactIndex.ExactKind;
import java.io.IOException;
import java.io.Closeable;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

/** Supplies a deterministic delivery clock while keeping the production usage sink and SQLite index. */
public final class RemoteUsageProbe implements AutoCloseable {
    private final ModelStorageInfra storage;
    private final AtomicLong utcSeconds = new AtomicLong(100);
    private long ticks;

    public RemoteUsageProbe(Path root) throws IOException {
        storage = ModelStorageInfra.open(paths(root));
    }

    public RemoteModelStore openStore() throws IOException {
        var store = RemoteModelStore.create(storage);
        store.deliveryClock(utcSeconds::get);
        return store;
    }

    public void setClock(long seconds) {
        utcSeconds.set(seconds);
    }

    public void seed(Hash256 container, long seconds) throws IOException {
        var result =
            storage.remote().cache().remoteIndex().execute((db, token) -> db.maxUsage(container, seconds, token));
        assertTrue(result.succeeded(), result::toString);
    }

    public void awaitWrites() throws InterruptedException {
        storage.remote().cache().derivedWork().awaitIdle();
    }

    public Path committedChunkPath(ChunkInfo chunk) throws IOException {
        var cache = storage.remote().cache();
        var file =
            cache.remoteIndex().find(ExactKind.CHUNK, RemoteChunkRepresentationTest.indexKey(chunk)).orElseThrow();
        return cache.path(Pool.REMOTE, file.location().fileId());
    }

    public Closeable holdWrites() {
        var release = new CountDownLatch(1);
        assertNotNull(storage.remote().cache().derivedWork().submit(gate -> {
            try {
                if (!release.await(10, TimeUnit.SECONDS))
                    throw new IOException("Timed out waiting for the remote write observation");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
        }));
        return release::countDown;
    }

    public List<Long> usage(Hash256 container) throws IOException {
        storage.tick(TimeUnit.SECONDS.toNanos(++ticks));
        return readUsage(storage, container);
    }

    public static List<Long> reopenedUsage(Path root, Hash256 container) throws IOException {
        try (var storage = ModelStorageInfra.open(paths(root))) {
            return readUsage(storage, container);
        }
    }

    private static List<Long> readUsage(ModelStorageInfra storage, Hash256 container) throws IOException {
        var result = storage.remote().cache().remoteIndex().execute((db, token) -> db.readUsage(container, token));
        assertTrue(result.succeeded(), result::toString);
        return result.rows();
    }

    private static AssetPaths paths(Path root) {
        return AssetPaths.localOnly(root, root.resolve("config"), root.resolve("builtin"));
    }

    @Override
    public void close() {
        storage.close();
    }
}
