package com.elfmcys.ysm.natives.legacy;

import com.elfmcys.ysm.buffer.SharedNativeBuffer;
import com.elfmcys.ysm.expression.inventory.ProgramSourcePath;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.expression.inventory.RoamingFieldsClosure;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.container.AssetContainerConstant;
import com.elfmcys.ysm.format.container.InlineChunkReader;
import com.elfmcys.ysm.format.parser.RawCompileResult;
import com.elfmcys.ysm.format.schema.file.AssetFileConstant;
import com.elfmcys.ysm.format.schema.model.ModelFileConstant;
import com.elfmcys.ysm.format.schema.model.ModelFileView;
import com.elfmcys.ysm.format.schema.model.ModelFileWriter;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.CacheFile;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.manifest.ManifestProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.CommonProto;
import com.elfmcys.ysm.util.DirectoryAccess;
import com.elfmcys.ysm.util.ProtoUtil;

import java.io.IOException;
import java.lang.ref.Reference;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

/** Owns native result validation and the mandatory staged legacy representation. */
public final class LegacyModelImporter {
    /**
     * Stages a legacy container for import/export tools in the admitted physical output directory.
     *
     * <p>
     * Ensures: normal return transfers ownership of the completed staging entry to the caller for publication.
     *
     * <p>
     * Failure: closes the channel and attempts to remove only this call's identified entry. Reports output I/O failures
     * as {@code PUBLICATION_FAILED} and retains cleanup failures as suppressed exceptions.
     */
    public RawCompileResult stage(Path source, Path outputDirectory) {
        var name = UUID.randomUUID() + ".mxc";
        try {
            var output = DirectoryAccess.createFile(outputDirectory, name);
            try (output) {
                var channel = output.channel();
                var result = stage(source, CacheFile.borrow(channel), output.path());
                channel.force(true);
                return result;
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    output.parent().delete(name, output.identity());
                } catch (IOException | RuntimeException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        } catch (IOException failure) {
            throw LegacyModelImportException.publicationFailure("Failed to open legacy output", failure);
        }
    }

    public RawCompileResult stage(Path source, AtomicSharedCache.Staging output) {
        return stage(source, output.file(), output.path());
    }

    private RawCompileResult stage(Path source, CacheFile output, Path label) {
        final NativeLegacyProtocol.Response response;
        try {
            response = NativeLegacyImporter.invoke(source);
        } catch (NativeLegacyProtocol.ProtocolException failure) {
            throw new LegacyModelImportException(NativeLegacyStatus.RESULT_PROTOCOL, failure.getMessage(), failure);
        }
        try (response) {
            if (response instanceof NativeLegacyProtocol.Failure failure)
                throw new LegacyModelImportException(failure.status(), failure.diagnostic());
            return stageSuccess((NativeLegacyProtocol.Success)response, output, label);
        }
    }

    private static RawCompileResult stageSuccess(NativeLegacyProtocol.Success success, CacheFile stagedChannel,
        Path output) {
        try {
            var descriptor = success.descriptor();
            var records = descriptor.records();
            var payloads = success.payloads();
            var mapper = new LegacyFormalModelMapper();
            var manifest = mapper.manifest(parseManifest(payloads.get(0)));
            var translatedPayloads = new SharedNativeBuffer[records.size()];
            var modelId = ModelId.fromHash(new Hash256(descriptor.modelId()));
            validateManifestIdentity(manifest, modelId);
            validateSoundChunks(manifest.commonAssets(), records);

            try (var writer = new ModelFileWriter()) {
                var definitions = new HashMap<Integer, ModelDataProto>();
                StringDataProto strings = null;
                for (var index = 1; index < records.size(); index++) {
                    var record = records.get(index);
                    var payload = payloads.get(index);
                    switch (record.kind()) {
                        case STRING_DATA -> {
                            var translated = mapper.strings(parseStringData(payload));
                            if (record.logicalId() == manifest.commonAssets().stringsBlobId())
                                strings = translated;
                            translatedPayloads[index] = SharedNativeBuffer.adopt(ProtoUtil.serializeToNative(translated));
                            requireBlobId(writer.addBlob(translatedPayloads[index], 16), record);
                        }
                        case MODEL_DATA -> {
                            var translated = mapper.model(parseModelData(payload),
                                "legacy/target/" + ProgramSourcePath.segment(record.name()));
                            definitions.put(record.logicalId(), translated);
                            translatedPayloads[index] = SharedNativeBuffer.adopt(ProtoUtil.serializeToNative(translated));
                            requireBlobId(writer.addBlob(translatedPayloads[index], 16), record);
                        }
                        case BLOB_IMAGE -> {
                            try (var image = image(record, payload)) {
                                requireBlobId(writer.addImageBlob(image), record);
                            }
                        }
                        case NAMED_IMAGE -> {
                            try (var image = image(record, payload)) {
                                if (record.name().equals(ModelFileConstant.THUMB_BUTTON_CHUNK_NAME)) {
                                    writer.setThumbnail(image);
                                } else {
                                    writer.setIcon(image);
                                }
                            }
                        }
                        case SOUND_CHUNK -> requireBlobId(writer.addBlob(payload, 0), record);
                        case MANIFEST ->
                            throw new IOException("Legacy manifest is not the first and only manifest record");
                    }
                }
                var withRoaming = manifest.toBuilder().clearRenderTargets();
                for (var target : manifest.renderTargets()) {
                    var definition = definitions.get(target.blobId());
                    if (definition == null)
                        throw new NativeLegacyProtocol.ProtocolException(
                            "Legacy target definition is missing: " + target.targetId());
                    var fields = RoamingFieldsClosure.selfMain(target.targetId(), definition, strings,
                        manifest.info().settings());
                    withRoaming
                        .addRenderTargets(target.toBuilder().clearRoamingFields().addAllRoamingFields(fields).build());
                }
                manifest = withRoaming.build();
                translatedPayloads[0] = SharedNativeBuffer.adopt(ProtoUtil.serializeToNative(manifest));
                writer.setManifestExact(manifest, translatedPayloads[0]);
                writer.write(stagedChannel);
            }
            if (stagedChannel.size() > AssetContainerConstant.MAX_FILE_SIZE) {
                throw new IOException("Legacy staged container exceeds the file limit");
            }
            stagedChannel.position(0);
            try {
                reopen(stagedChannel, modelId, success, translatedPayloads);
            } finally {
                java.lang.ref.Reference.reachabilityFence(translatedPayloads);
            }
            return new RawCompileResult(modelId, output, mapper.diagnostics());
        } catch (LegacyModelImportException failure) {
            throw failure;
        } catch (NativeLegacyProtocol.ProtocolException failure) {
            throw new LegacyModelImportException(NativeLegacyStatus.RESULT_PROTOCOL, failure.getMessage(), failure);
        } catch (AssetLoadException failure) {
            var status = failure.reason() == AssetLoadException.Reason.CONTENT ? NativeLegacyStatus.INVALID_CONTENT
                : NativeLegacyStatus.PUBLICATION_FAILED;
            throw new LegacyModelImportException(status, failure.getMessage(), failure);
        } catch (java.util.concurrent.CancellationException failure) {
            throw failure;
        } catch (IOException | RuntimeException failure) {
            throw new LegacyModelImportException(NativeLegacyStatus.PUBLICATION_FAILED, "Failed to stage legacy model",
                failure);
        }
    }

    private static ManifestProto parseManifest(LegacyPayloadBuffer payload) {
        try {
            return ManifestProto.parseFrom(ProtoUtil.source(payload));
        } catch (IOException failure) {
            throw new NativeLegacyProtocol.ProtocolException("Legacy manifest payload is invalid", failure);
        } finally {
            Reference.reachabilityFence(payload);
        }
    }

    private static StringDataProto parseStringData(LegacyPayloadBuffer payload) {
        try {
            return StringDataProto.parseFrom(ProtoUtil.source(payload));
        } catch (IOException failure) {
            throw new NativeLegacyProtocol.ProtocolException("Legacy StringData payload is invalid", failure);
        } finally {
            Reference.reachabilityFence(payload);
        }
    }

    private static ModelDataProto parseModelData(LegacyPayloadBuffer payload) {
        try {
            return ModelDataProto.parseFrom(ProtoUtil.source(payload));
        } catch (IOException failure) {
            throw new NativeLegacyProtocol.ProtocolException("Legacy ModelData payload is invalid", failure);
        } finally {
            Reference.reachabilityFence(payload);
        }
    }

    private static void validateManifestIdentity(ManifestProto manifest, ModelId modelId) {
        var properties = manifest.info().properties();
        if (!modelId.toString().equals(properties.modelId())) {
            throw new NativeLegacyProtocol.ProtocolException("Legacy manifest identity does not match the descriptor");
        }
    }

    private static Image image(NativeLegacyProtocol.PayloadRecord record, LegacyPayloadBuffer payload)
        throws IOException {
        var expected = switch (record.encoding()) {
            case PNG -> Image.Format.PNG;
            case JPEG -> Image.Format.JPEG;
            case WEBP -> Image.Format.WEBP;
            case AVIF -> Image.Format.AVIF;
            case ZTX -> Image.Format.ZTX;
            default -> throw new NativeLegacyProtocol.ProtocolException("Legacy image uses a non-image encoding");
        };
        try (var probed = Image.probe(payload)) {
            if (probed.format() != expected || probed.width() != record.meta0() || probed.height() != record.meta1()) {
                throw new NativeLegacyProtocol.ProtocolException("Legacy image descriptor does not match its bytes");
            }
            return probed.share();
        } catch (Image.MediaRejection failure) {
            throw new NativeLegacyProtocol.ProtocolException("Legacy image payload is invalid", failure);
        }
    }

    static void validateSoundChunks(CommonProto common, List<NativeLegacyProtocol.PayloadRecord> records) {
        int nextChunk = records.size();
        while (nextChunk > 0 && records.get(nextChunk - 1).kind() == NativeLegacyProtocol.PayloadKind.SOUND_CHUNK) {
            --nextChunk;
        }
        for (var sound : common.sounds()) {
            var ids = sound.chunkIds();
            if (ids.isEmpty()) {
                throw new NativeLegacyProtocol.ProtocolException("Legacy sound has no chunks: " + sound.name());
            }
            for (int index = 0; index < ids.size(); ++index) {
                if (nextChunk == records.size() || records.get(nextChunk).logicalId() != ids.getInt(index)) {
                    throw new NativeLegacyProtocol.ProtocolException(
                        "Legacy sound references a missing or out-of-order chunk: " + sound.name());
                }
                ++nextChunk;
            }
        }
        if (nextChunk != records.size()) {
            throw new NativeLegacyProtocol.ProtocolException("Legacy sound chunks are not referenced by the manifest");
        }
    }

    private static void requireBlobId(int actual, NativeLegacyProtocol.PayloadRecord record) throws IOException {
        if (actual != record.logicalId()) {
            throw new IOException("Legacy blob id does not match canonical order");
        }
    }

    private static void reopen(CacheFile channel, ModelId modelId, NativeLegacyProtocol.Success success,
        SharedNativeBuffer[] translatedPayloads) throws IOException {
        {
            var view = new ModelFileView(channel);
            if (!view.getModelHash().equals(modelId)) {
                throw new IOException("Legacy staged model identity changed");
            }
            view.getCommon().validateSoundContent(() -> false,
                new com.elfmcys.ysm.format.schema.file.FileChunkDataSource(Path.of("legacy-staging"), channel.size(),
                    () -> channel));
            var asset = view.getFileView().getAssetView();
            var records = success.descriptor().records();
            var payloads = success.payloads();
            var manifestChunk = asset.getChunkInfo(ModelFileConstant.MANIFEST_CHUNK_NAME);
            try (var stored = InlineChunkReader.readPayload(channel, manifestChunk, BufferType.NATIVE)) {
                if (!equal(stored.nio(), translatedPayloads[0].nio())) {
                    throw new IOException("Translated manifest logical bytes changed");
                }
            }
            for (var index = 1; index < records.size(); index++) {
                var record = records.get(index);
                var chunkType = switch (record.kind()) {
                    case STRING_DATA, MODEL_DATA, BLOB_IMAGE, SOUND_CHUNK ->
                        AssetFileConstant.BLOB_CHUNK_PREFIX + Integer.toUnsignedLong(record.logicalId());
                    case NAMED_IMAGE -> record.name();
                    case MANIFEST -> throw new IOException("Legacy result contains an extra manifest record");
                };
                var chunk = asset.getChunkInfo(chunkType);
                if (chunk == null) {
                    throw new IOException("Legacy staged chunk is missing: " + chunkType);
                }
                if (record.kind() == NativeLegacyProtocol.PayloadKind.STRING_DATA
                    || record.kind() == NativeLegacyProtocol.PayloadKind.MODEL_DATA) {
                    if (!chunk.encoding().equals("zstd") || chunk.decodeSize() != translatedPayloads[index].size()) {
                        throw new IOException("Legacy protobuf blob storage is not mandatory zstd");
                    }
                } else if (record.kind() == NativeLegacyProtocol.PayloadKind.SOUND_CHUNK) {
                    if (!chunk.encoding().isEmpty() || chunk.decodeSize() != 0 || chunk.flags() != 0
                        || chunk.size() != record.payloadSize()) {
                        throw new IOException("Legacy sound chunk storage metadata changed");
                    }
                } else if (!chunk.encoding().equals(record.encoding().name())
                    || chunk.decodeSize() != packedImageSize(record) || chunk.size() != record.payloadSize()) {
                    throw new IOException("Legacy image storage metadata changed");
                }
                try (var logical = InlineChunkReader.readPayload(channel, chunk, BufferType.NATIVE)) {
                    var expected = translatedPayloads[index] == null ? payloads.get(index).nio()
                        : translatedPayloads[index].nio();
                    if (!equal(logical.nio(), expected)) {
                        throw new IOException("Legacy staged logical payload changed: " + chunkType);
                    }
                }
            }
        }
    }

    private static boolean equal(ByteBuffer left, ByteBuffer right) {
        return left.duplicate().equals(right.duplicate());
    }

    private static int packedImageSize(NativeLegacyProtocol.PayloadRecord record) {
        return (record.meta0() << 16) | (record.meta1() & 0xffff);
    }
}
