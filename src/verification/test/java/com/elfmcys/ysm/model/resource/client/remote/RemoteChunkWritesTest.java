package com.elfmcys.ysm.model.resource.client.remote;

import com.elfmcys.ysm.AssetPaths;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.SharedBuffer;
import com.elfmcys.ysm.format.container.AssetContainerView.ChunkInfo;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.DerivedStorageWork;
import com.elfmcys.ysm.model.storage.ModelStorageInfra;
import com.elfmcys.ysm.model.storage.TestCacheFiles;
import com.elfmcys.ysm.natives.Blake3;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class RemoteChunkWritesTest {
    @TempDir
    Path root;

    @Test
    void evictedWriteCommitsWithoutErasingItsSuccessorAndTheSuccessorCanFail() throws Exception {
        var bytes = new byte[] {1, 2, 3};
        var compressed = RemoteChunkRepresentationTest.encode(bytes, 1);
        var encoded = RemoteChunkRepresentationTest.withSkippableFrame(compressed.chunk(), compressed.stored());
        var alternate = encoded.stored().clone();
        // Another valid skippable frame gives W2 distinguishable bytes under the very same descriptor.
        alternate[compressed.stored().length] = 0x51;
        var key = RemoteChunkRepresentationTest.indexKey(encoded.chunk());
        var first = RemoteChunkWrites.Verified.decode(ArrayBuffer.borrow(encoded.stored()).share(), encoded.chunk());
        var second = RemoteChunkWrites.Verified.decode(ArrayBuffer.borrow(alternate).share(), encoded.chunk());
        var moves = new AtomicInteger();
        try (var work = new DerivedStorageWork(136); var cache = new AtomicSharedCache(root, work)) {
            var writes = new RemoteChunkWrites(cache, replacement -> {
                if (moves.incrementAndGet() == 130)
                    throw new IOException("second write failed");
                replacement.run();
            });
            var paused = new CountDownLatch(1);
            var checkpoint = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            try {
                assertNotNull(work.submit(gate -> await(paused)));
                writes.offer(key, first);
                for (int i = 0; i < 128; i++)
                    writes.offer("unrelated/" + i, first);
                assertNull(writes.find(key));
                assertNotNull(work.submit(gate -> {
                    checkpoint.countDown();
                    await(resume);
                }));
                writes.offer(key, second);
                paused.countDown();
                assertTrue(checkpoint.await(10, TimeUnit.SECONDS));
                assertSame(second, writes.find(key));
                assertArrayEquals(bytes, copy(first.decoded()));
            } finally {
                paused.countDown();
                resume.countDown();
            }
            work.awaitIdle();
            assertNull(writes.find(key));
            assertArrayEquals(bytes, copy(second.decoded()));
        }
        try (var restarted = new RemoteModelStore(root)) {
            var persisted = restarted.probeChunk(encoded.chunk());
            assertArrayEquals(bytes, copy(persisted.decoded()));
            assertArrayEquals(encoded.stored(), copy(persisted.encoded()));
        }
    }

    @Test
    void failingAnotherStoredSizePreservesTheExactPriorCommit() throws Exception {
        var logical = new byte[] {8, 9};
        var first = RemoteChunkRepresentationTest.encode(logical, 1);
        var second = RemoteChunkRepresentationTest.withSkippableFrame(first.chunk(), first.stored());
        var moves = new AtomicInteger();
        try (var store = new RemoteModelStore(root, replacement -> {
            if (moves.incrementAndGet() == 2)
                throw new IOException("second representation failed");
            replacement.run();
        }, ignored -> {
        })) {
            var work = store.storageBinding().region().cache().derivedWork();
            store.publishChunk(first.chunk(), first.stored());
            work.awaitIdle();
            var release = new CountDownLatch(1);
            SharedBuffer borrowed;
            try {
                assertNotNull(work.submit(gate -> {
                    await(release);
                    gate.commit(() -> {
                    });
                }));
                store.publishChunk(second.chunk(), second.stored());
                borrowed = store.probeChunk(second.chunk()).encoded();
                assertArrayEquals(first.stored(), store.chunkSource().readStoredVerifiedBytes(first.chunk()));
            } finally {
                release.countDown();
            }
            work.awaitIdle();
            assertEquals(1, work.snapshot().failed());
            assertNull(store.probeChunk(second.chunk()));
            assertArrayEquals(second.stored(), copy(borrowed));
        }
        try (var restarted = new RemoteModelStore(root)) {
            assertArrayEquals(first.stored(), restarted.chunkSource().readStoredVerifiedBytes(first.chunk()));
            assertNull(restarted.probeChunk(second.chunk()));
        }
    }

    @Test
    void unacceptedFailedAndDiscardedWritesLeaveNoHandoffOrDurableIndex() throws Exception {
        var bytes = new byte[] {8, 9};
        var descriptor = chunk(bytes);
        var key = RemoteChunkRepresentationTest.indexKey(descriptor);
        var verified = RemoteChunkWrites.Verified.decode(SharedBuffer.copyOf(ArrayBuffer.borrow(bytes)), descriptor);
        var refusedBytes = new byte[] {2};
        var refusedDescriptor = chunk(refusedBytes);
        var refusedKey = RemoteChunkRepresentationTest.indexKey(refusedDescriptor);
        var refused =
            RemoteChunkWrites.Verified.decode(SharedBuffer.copyOf(ArrayBuffer.borrow(refusedBytes)), refusedDescriptor);
        var release = new CountDownLatch(1);
        var entered = new CountDownLatch(1);
        try (var work = new DerivedStorageWork(2); var cache = new AtomicSharedCache(root, work)) {
            var writes = new RemoteChunkWrites(cache, replacement -> {
                throw new IOException("replace failed");
            });
            writes.offer(key, verified);
            work.awaitIdle();
            assertEquals(1, work.snapshot().failed());
            assertNull(writes.find(key));
            assertNotNull(work.submit(gate -> {
                entered.countDown();
                await(release);
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            writes.offer(key, verified);
            assertSame(verified, writes.find(key));
            writes.offer(refusedKey, refused);
            assertNull(writes.find(refusedKey));
            assertArrayEquals(refusedBytes, copy(refused.decoded()));
            work.close();
            assertNull(writes.find(key));
            assertArrayEquals(bytes, copy(verified.decoded()));
        } finally {
            release.countDown();
        }
        try (var restarted = new RemoteModelStore(root)) {
            assertNull(restarted.probeChunk(descriptor));
            assertNull(restarted.probeChunk(refusedDescriptor));
        }
    }

    @Test
    void workerStartupFailureWithdrawsTheRegistration() throws Exception {
        var bytes = new byte[] {7, 6};
        var descriptor = chunk(bytes);
        var data = RemoteChunkWrites.Verified.decode(SharedBuffer.copyOf(ArrayBuffer.borrow(bytes)), descriptor);
        var failure = new OutOfMemoryError("Worker startup failed");
        try (var work = TestCacheFiles.workWithFactory(runnable -> {
            throw failure;
        }); var cache = new AtomicSharedCache(root, work)) {
            var writes = new RemoteChunkWrites(cache, AtomicSharedCache.AtomicReplacement::run);
            assertSame(failure, assertThrows(OutOfMemoryError.class, () -> writes.offer("k", data)));
            assertNull(writes.find("k"));
            assertArrayEquals(bytes, copy(data.decoded()));
        }
    }

    @Test
    void closingTheSessionPreservesTheProcessRegionAndItsAcceptedPersistence() throws Exception {
        var paths = AssetPaths.localOnly(root.resolve("game"), root.resolve("config"), root.resolve("builtin"));
        var bytes = new byte[] {3, 1};
        var descriptor = chunk(bytes);
        try (var storage = ModelStorageInfra.open(paths)) {
            var release = new CountDownLatch(1);
            var work = storage.remote().cache().derivedWork();
            try {
                assertNotNull(work.submit(gate -> await(release)));
                try (var session = RemoteModelStore.create(storage)) {
                    session.publishChunk(descriptor, bytes);
                }
            } finally {
                release.countDown();
            }
            work.awaitIdle();
            try (var session = RemoteModelStore.create(storage)) {
                assertArrayEquals(bytes, copy(session.probeChunk(descriptor).decoded()));
                session.publishChunk(descriptor, bytes);
                work.awaitIdle();
            }
        }
    }

    private static ChunkInfo chunk(byte[] input) {
        return new ChunkInfo("test", "", 0, input.length, input.length, 0, 0, 0,
            Blake3.computeHash(ArrayBuffer.borrow(input)));
    }

    private static byte[] copy(SharedBuffer data) {
        var bytes = new byte[data.size()];
        data.nio().get(bytes);
        return bytes;
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(10, TimeUnit.SECONDS))
                throw new IOException("Timed out waiting for write ordering");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        }
    }
}
