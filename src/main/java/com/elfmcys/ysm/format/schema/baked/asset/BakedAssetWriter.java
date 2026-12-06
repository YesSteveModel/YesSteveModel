package com.elfmcys.ysm.format.schema.baked.asset;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.SharedBuffer;
import com.elfmcys.ysm.format.schema.file.AssetFileWriter;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.storage.ModelHashing;
import com.elfmcys.ysm.proto.baked.asset.BakedAnimationEntryProto;
import com.elfmcys.ysm.proto.baked.asset.BakedAssetManifestProto;
import com.elfmcys.ysm.util.ProtoBytes;
import com.elfmcys.ysm.util.ProtoUtil;

import java.io.IOException;
import java.util.HashSet;
import java.util.Objects;

/** Writes independent animation input with one self-contained zstd chunk per animation. */
public final class BakedAssetWriter extends AssetFileWriter {
    private static final int PAYLOAD_COMPRESSION_LEVEL = 9;

    public BakedAssetWriter() {
        setSchemaId(BakedAssetConstant.SCHEMA_ID);
        setProperty(BakedAssetConstant.PROP_VERSION, BakedAssetConstant.CURRENT_VERSION.toString());
    }

    public void setData(Hash256 containerId, String renderTargetId, Hash256 inputHash, BakedAnimationSet animations)
        throws IOException {
        Objects.requireNonNull(containerId, "containerId");
        Objects.requireNonNull(inputHash, "inputHash");
        Objects.requireNonNull(animations, "animations");
        if (renderTargetId == null || renderTargetId.isBlank()) {
            throw new IOException("Baked asset render target id is empty");
        }
        var manifest = BakedAssetManifestProto.newBuilder().setRenderTargetId(renderTargetId)
            .setContainerId(ProtoBytes.wrap(containerId)).setInputHash(ProtoBytes.wrap(inputHash));
        var names = new HashSet<BakedAnimationSet.Key>();
        var index = 0;
        for (var file : animations.files().entrySet()) {
            if (file.getKey().isBlank())
                throw new IOException("Baked animation source file is empty");
            for (var name : file.getValue()) {
                var animation = animations.source().load(file.getKey(), name);
                if (animation == null || animation.name().isBlank()
                    || !names.add(new BakedAnimationSet.Key(file.getKey(), animation.name()))) {
                    throw new IOException("Duplicate or empty animation name in render target: "
                        + (animation == null ? "null" : animation.name()));
                }
                var chunkName = BakedAssetConstant.ANIM_CHUNK_PREFIX + "%06d".formatted(index++);
                try (var data = ArrayBuffer.allocateWithScope(animation.getSerializedSize())) {
                    animation.writeTo(ProtoUtil.sink(data.get()));
                    var sourceHash = ModelHashing.blake3(data.get());
                    manifest.addAnimations(
                        BakedAnimationEntryProto.newBuilder().setName(animation.name()).setSourceFile(file.getKey())
                            .setChunkName(chunkName).setSourceHash(ProtoBytes.wrap(sourceHash)).build());
                    addRawChunk(chunkName, SharedBuffer.adopt(data.release()), PAYLOAD_COMPRESSION_LEVEL);
                }
            }
        }
        addProtoChunk(BakedAssetConstant.MANIFEST_CHUNK_NAME, manifest.build(), 0);
    }
}
