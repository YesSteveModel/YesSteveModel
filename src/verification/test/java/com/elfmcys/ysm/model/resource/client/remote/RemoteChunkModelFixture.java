package com.elfmcys.ysm.model.resource.client.remote;

import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.format.container.AssetContainerConstant;
import com.elfmcys.ysm.format.container.AssetContainerView.ChunkInfo;
import com.elfmcys.ysm.format.schema.model.ModelFileConstant;
import com.elfmcys.ysm.format.schema.model.ModelFileWriter;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.proto.mixel.manifest.ManifestProto;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.Map;

/** Builds another verified container while preserving the chosen payload bytes. */
public final class RemoteChunkModelFixture {
    private RemoteChunkModelFixture() {}

    public static ManifestProto rename(ManifestProto manifest, String modelId) {
        var info = manifest.info();
        return manifest.withInfo(info.withProperties(info.properties().withModelId(modelId)));
    }

    public static ManagedContainer write(ModelContent source, Path path, ManifestProto manifest,
        Map<String, StoredChunk> replacements) throws IOException {
        var original = source.representation().view().getFileView().getAssetView().getChunkTable().values().stream()
            .filter(chunk -> !AssetContainerConstant.VERIFICATION_CHUNK_TYPE.equals(chunk.type()))
            .filter(chunk -> !ModelFileConstant.MANIFEST_CHUNK_NAME.equals(chunk.type()))
            .sorted(Comparator.comparingInt(ChunkInfo::offset)).toList();
        try (var writer = new ModelFileWriter();
            var output = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            writer.setManifest(manifest);
            for (var chunk : original) {
                var replacement = replacements.get(chunk.type());
                if (replacement == null)
                    writer.addStoredChunk(chunk, source.chunks().readStoredVerified(chunk, BufferType.ARRAY));
                else
                    writer.addStoredChunk(replacement.descriptor(), replacement.bytes());
            }
            writer.write(output);
        }
        return ManagedContainer.openDirect(path,
            new CatalogLocation(CatalogRootKind.MODELS, new ModelPath(path.getFileName().toString())));
    }

    public record StoredChunk(ChunkInfo descriptor, UniBuffer bytes) {
    }
}
