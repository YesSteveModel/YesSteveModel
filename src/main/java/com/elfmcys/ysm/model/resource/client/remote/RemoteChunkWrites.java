package com.elfmcys.ysm.model.resource.client.remote;

import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.SharedBuffer;
import com.elfmcys.ysm.format.container.AssetContainerView.ChunkInfo;
import com.elfmcys.ysm.format.container.ChunkDecoding;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.DerivedStorageWork;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool;
import com.elfmcys.ysm.natives.storage.NativeArtifactIndex.ExactKind;

import java.io.IOException;
import java.util.LinkedHashMap;

/** Each queued write owns its bytes independently of the transient handoff and the originating connection. */
final class RemoteChunkWrites {
    record Verified(SharedBuffer encoded, SharedBuffer decoded) {
        static Verified decode(SharedBuffer stored, ChunkInfo chunk) throws IOException {
            if (ChunkDecoding.isZstd(chunk))
                return new Verified(stored,
                    SharedBuffer.adopt(ChunkDecoding.decodeZstd(stored, chunk, BufferType.NATIVE)));
            ChunkDecoding.validateDirectPayload(stored, chunk);
            return new Verified(stored, stored);
        }
    }

    private final AtomicSharedCache cache;
    private final AtomicSharedCache.AtomicMove move;
    private final LinkedHashMap<String, WriteTask> inFlightWrites = new LinkedHashMap<>();
    private static final int MAXIMUM_HANDOFFS = 128;

    RemoteChunkWrites(AtomicSharedCache cache, AtomicSharedCache.AtomicMove move) {
        this.cache = cache;
        this.move = move;
    }

    synchronized Verified find(String key) {
        var task = inFlightWrites.get(key);
        return task == null ? null : task.bytes;
    }

    void offer(String key, Verified bytes) {
        var task = new WriteTask(key, bytes);
        synchronized (this) {
            inFlightWrites.put(key, task);
            if (inFlightWrites.size() > MAXIMUM_HANDOFFS)
                inFlightWrites.remove(inFlightWrites.keySet().iterator().next());
        }
        try {
            if (cache.derivedWork().submit(task) == null)
                task.discarded();
        } catch (RuntimeException failure) {
            task.discarded();
            com.elfmcys.ysm.YesSteveModel.LOGGER.warn("Cannot schedule remote chunk persistence", failure);
        } catch (Error failure) {
            task.discarded();
            throw failure;
        }
    }

    private final class WriteTask implements DerivedStorageWork.Work {
        private final String key;
        private final Verified bytes;

        WriteTask(String key, Verified bytes) {
            this.key = key;
            this.bytes = bytes;
        }

        @Override
        public void discarded() {
            synchronized (RemoteChunkWrites.this) {
                inFlightWrites.remove(key, this);
            }
        }

        @Override
        public void run(AtomicSharedCache.CommitGate gate) throws IOException {
            try (var staging = cache.reserve(Pool.REMOTE)) {
                var input = bytes.encoded.nio();
                while (input.hasRemaining())
                    staging.file().write(input);
                staging.publish(ignored -> true, replace -> gate.commit(() -> {
                    move.move(replace);
                    cache.remoteIndex().publish(ExactKind.CHUNK, key, staging.location());
                }));
            } finally {
                discarded();
            }
        }
    }
}
