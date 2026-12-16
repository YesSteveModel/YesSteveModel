package com.elfmcys.ysm.format.schema.file;

import com.elfmcys.ysm.buffer.SharedBuffer;
import com.elfmcys.ysm.buffer.SharedNativeBuffer;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.format.container.AssetContainerConstant;
import com.elfmcys.ysm.format.container.ChunkDecoding;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Retains encoded chunks. Consumers must not modify shared read results. */
public final class ResidentChunkDataSource implements ChunkDataSource {
    private final Map<String, SharedNativeBuffer> chunks;

    private ResidentChunkDataSource(Map<String, SharedNativeBuffer> chunks) {
        this.chunks = Map.copyOf(chunks);
    }

    public static ResidentChunkDataSource copyOf(ChunkDataSource source, AssetContainerView view,
        Set<String> retainedTypes) throws IOException {
        var result = new LinkedHashMap<String, SharedNativeBuffer>();
        for (var type : retainedTypes.stream().sorted().toList()) {
            var chunk = view.getChunkInfo(type);
            if (chunk == null) {
                throw AssetLoadException.content("Resident chunk is missing: " + type);
            }
            result.put(type, source.readStoredVerified(chunk, BufferType.NATIVE).shareNative());
        }
        return new ResidentChunkDataSource(result);
    }

    /** Retains stored chunks from a structurally verified container. Borrowed input is copied. */
    public static ResidentChunkDataSource fromContainer(byte[] container, AssetContainerView view) throws IOException {
        return fromContainer(ArrayBuffer.borrow(container), view);
    }

    /** Retains stored chunks from a structurally verified container. Payloads are validated on consumption. */
    public static ResidentChunkDataSource fromContainer(UniBuffer container, AssetContainerView view)
        throws IOException {
        var shared = container.shareNative();
        var result = new LinkedHashMap<String, SharedNativeBuffer>();
        for (var chunk : view.getChunkTable().values()) {
            var end = Math.addExact(chunk.offset(), chunk.size());
            if (chunk.offset() < 0 || end > shared.size()) {
                throw AssetLoadException.content("Resident chunk range exceeds the container: " + chunk.type());
            }
            result.put(chunk.type(), shared.ownedSlice(chunk.offset(), chunk.size()));
        }
        return new ResidentChunkDataSource(result);
    }

    @Override
    public SharedBuffer readPayload(AssetContainerView.ChunkInfo chunk, BufferType bufferType) throws IOException {
        if (!ChunkDecoding.isZstd(chunk)) {
            return readStoredVerified(chunk, bufferType);
        }
        var stored = require(chunk);
        return SharedBuffer.adopt(ChunkDecoding.decodeZstd(stored, chunk, bufferType));
    }

    @Override
    public SharedBuffer readStoredVerified(AssetContainerView.ChunkInfo chunk, BufferType bufferType)
        throws IOException {
        var stored = require(chunk);
        if (!chunk.type().equals(AssetContainerConstant.VERIFICATION_CHUNK_TYPE)) {
            ChunkDecoding.validateStored(stored, chunk);
        }
        return bufferType == BufferType.ARRAY ? stored.shareArray() : stored;
    }

    public Set<String> retainedTypes() {
        return chunks.keySet();
    }

    private SharedNativeBuffer require(AssetContainerView.ChunkInfo chunk) throws AssetLoadException {
        var bytes = chunks.get(chunk.type());
        if (bytes == null) {
            throw AssetLoadException
                .content("Chunk was preprocessed and its raw payload was discarded: " + chunk.type());
        }
        if (bytes.size() != chunk.size()) {
            throw AssetLoadException.content("Resident chunk has an unexpected stored size: " + chunk.type());
        }
        return bytes;
    }
}
