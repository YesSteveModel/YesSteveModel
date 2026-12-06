package com.elfmcys.ysm.format.schema.baked.asset;

import com.elfmcys.ysm.model.storage.StorageFileChannel;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.format.container.AssetContainerConstant;
import com.elfmcys.ysm.format.container.AssetContainerReader;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.format.container.ChunkDecoding;
import com.elfmcys.ysm.format.container.InlineChunkReader;
import com.elfmcys.ysm.format.schema.file.ChannelReadPhase;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.storage.ModelHashing;
import com.elfmcys.ysm.proto.baked.asset.BakedAnimationEntryProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.baked.asset.BakedAssetManifestProto;
import com.elfmcys.ysm.util.ProtoBytes;
import com.elfmcys.ysm.util.ProtoUtil;
import com.elfmcys.ysm.version.VersionCompatibility;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UnsupportedEncodingException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.maven.artifact.versioning.DefaultArtifactVersion;
import org.jetbrains.annotations.Nullable;

/** Metadata view for independent animation input. Payloads remain unopened until the named animation is requested. */
public final class BakedAssetView {
    private final AssetContainerView assetView;
    private final BakedAssetManifestProto manifest;
    private final Map<BakedAnimationSet.Key, BakedAnimationEntryProto> animations;
    private final long fileSize;

    public BakedAssetView(SeekableByteChannel file) throws IOException {
        fileSize = file.size();
        assetView = AssetContainerReader.read(file);
        validateCompleteFile(file, assetView);
        if (!BakedAssetConstant.SCHEMA_ID.equals(assetView.getSchema())) {
            throw new IOException("Schema ID mismatch: " + assetView.getSchema());
        }
        var version = assetView.getSchemaProperty(BakedAssetConstant.PROP_VERSION);
        if (version == null)
            throw new IOException("Version property not found");
        if (!VersionCompatibility.isCompatible(BakedAssetConstant.CURRENT_VERSION.toString(), version, (current,
            candidate) -> new DefaultArtifactVersion(current).equals(new DefaultArtifactVersion(candidate)))) {
            throw new UnsupportedEncodingException("Unsupported baked asset version: \"" + version + "\"");
        }
        var manifestChunk = assetView.getChunkInfo(BakedAssetConstant.MANIFEST_CHUNK_NAME);
        if (manifestChunk == null) {
            throw new IOException("Baked asset contains no manifest");
        }
        if (!manifestChunk.encoding().isEmpty() || manifestChunk.decodeSize() != 0 || manifestChunk.size() == 0) {
            throw new IOException("Invalid baked asset manifest chunk");
        }
        try (var data = InlineChunkReader.readPayload(file, manifestChunk, BufferType.ARRAY)) {
            if (data.size() == 0) {
                throw new IOException("Baked asset contains no manifest");
            }
            if (!(data instanceof ArrayBuffer arrayBuffer)) {
                throw new IOException("Baked asset manifest is not array-backed");
            }
            manifest = BakedAssetManifestProto.parseFrom(ProtoUtil.source(arrayBuffer));
        }
        validateHash(manifest.containerId(), "container id");
        validateHash(manifest.inputHash(), "input hash");
        if (manifest.renderTargetId().isBlank()) {
            throw new IOException("Baked asset contains no render target id");
        }
        var index = new LinkedHashMap<BakedAnimationSet.Key, BakedAnimationEntryProto>();
        var expectedChunks = new HashSet<String>();
        expectedChunks.add(AssetContainerConstant.VERIFICATION_CHUNK_TYPE);
        expectedChunks.add(BakedAssetConstant.MANIFEST_CHUNK_NAME);
        var animationIndex = 0;
        for (var entry : manifest.animations()) {
            validateHash(entry.sourceHash(), "animation source hash");
            var expectedChunkName = BakedAssetConstant.ANIM_CHUNK_PREFIX + "%06d".formatted(animationIndex++);
            var chunk = assetView.getChunkInfo(entry.chunkName());
            if (entry.name().isBlank() || entry.sourceFile().isBlank() || !entry.chunkName().equals(expectedChunkName)
                || chunk == null || !ChunkDecoding.isZstd(chunk) || chunk.size() == 0 || chunk.decodeSize() == 0
                || !expectedChunks.add(entry.chunkName())
                || index.putIfAbsent(new BakedAnimationSet.Key(entry.sourceFile(), entry.name()), entry) != null) {
                throw new IOException("Invalid baked animation index entry: " + entry.name());
            }
        }
        if (assetView.getChunkTable().size() != expectedChunks.size()
            || !assetView.getChunkTable().keySet().containsAll(expectedChunks)) {
            throw new IOException("Baked asset chunk table does not match its animation index");
        }
        animations = Map.copyOf(index);
    }

    public boolean matches(Hash256 containerId, String targetId, Hash256 inputHash) {
        return ProtoBytes.equals(containerId, manifest.containerId()) && targetId.equals(manifest.renderTargetId())
            && ProtoBytes.equals(inputHash, manifest.inputHash());
    }

    @Nullable
    public AnimationProto readAnimation(SeekableByteChannel file, String sourceFile, String animationName)
        throws IOException {
        var entry = animations.get(new BakedAnimationSet.Key(sourceFile, animationName));
        if (entry == null) {
            return null;
        }
        var chunk = assetView.getChunkInfo(entry.chunkName());
        if (chunk == null) {
            throw new IOException("Baked animation chunk is missing: " + entry.chunkName());
        }
        try (var data = InlineChunkReader.readPayload(file, chunk, BufferType.ARRAY)) {
            if (data.size() == 0) {
                throw new IOException("Baked animation chunk is missing: " + entry.chunkName());
            }
            if (!(data instanceof ArrayBuffer arrayBuffer)) {
                throw new IOException("Baked animation is not array-backed");
            }
            if (!ProtoBytes.equals(ModelHashing.blake3(arrayBuffer), entry.sourceHash())) {
                throw new IOException("Baked animation source hash mismatch: " + animationName);
            }
            var animation = AnimationProto.parseFrom(ProtoUtil.source(arrayBuffer));
            if (!animationName.equals(animation.name())) {
                throw new IOException("Baked animation name mismatch: " + animationName);
            }
            return animation;
        }
    }

    public BakedAnimationSet animationSet(Path path) {
        return animationSet(() -> StorageFileChannel.open(path, StandardOpenOption.READ));
    }

    public BakedAnimationSet animationSet(ChannelOpener opener) {
        var files = new LinkedHashMap<String, List<String>>();
        for (var entry : manifest.animations()) {
            files.computeIfAbsent(entry.sourceFile(), ignored -> new ArrayList<>()).add(entry.name());
        }
        files.replaceAll((file, names) -> List.copyOf(names));
        return new BakedAnimationSet(files, new BakedAnimationSet.Source() {
            @Override
            public AnimationProto load(String sourceFile, String name) throws IOException {
                try (var phase = openReadPhase()) {
                    return phase.load(sourceFile, name);
                }
            }

            @Override
            public BakedAnimationSet.ReadSource openReadPhase() {
                return new BakedAnimationSet.ReadSource() {
                    private ChannelReadPhase phase;
                    private boolean closed;
                    private boolean opening;

                    @Override
                    public AnimationProto load(String sourceFile, String name) throws IOException {
                        return channel().read(channel -> readAnimation(channel, sourceFile, name));
                    }

                    private ChannelReadPhase channel() throws IOException {
                        synchronized (this) {
                            while (opening && !closed) {
                                try {
                                    wait();
                                } catch (InterruptedException failure) {
                                    Thread.currentThread().interrupt();
                                    throw new InterruptedIOException("Animation channel admission interrupted");
                                }
                            }
                            if (closed)
                                throw new ClosedChannelException();
                            if (phase != null)
                                return phase;
                            opening = true;
                        }
                        final ChannelReadPhase admitted;
                        try {
                            admitted = ChannelReadPhase.open(opener::open, channel -> {
                                if (channel.size() != fileSize)
                                    throw new IOException("Baked animation file length changed after admission");
                            });
                        } catch (IOException | RuntimeException | Error failure) {
                            synchronized (this) {
                                opening = false;
                                closed = true;
                                notifyAll();
                            }
                            throw failure;
                        }
                        synchronized (this) {
                            opening = false;
                            notifyAll();
                            if (!closed) {
                                phase = admitted;
                                return phase;
                            }
                        }
                        admitted.close();
                        throw new ClosedChannelException();
                    }

                    @Override
                    public void close() throws IOException {
                        final ChannelReadPhase released;
                        synchronized (this) {
                            closed = true;
                            released = phase;
                            notifyAll();
                        }
                        if (released != null)
                            released.close();
                    }
                };
            }
        });
    }

    @FunctionalInterface
    public interface ChannelOpener {
        java.nio.channels.SeekableByteChannel open() throws IOException;
    }

    private static void validateHash(ByteBuffer value, String name) throws IOException {
        if (value.remaining() != Hash256.SIZE) {
            throw new IOException("Invalid baked asset " + name);
        }
    }

    private static void validateCompleteFile(SeekableByteChannel file, AssetContainerView view) throws IOException {
        var fileSize = file.size();
        long lastByte = 0;
        for (var chunk : view.getChunkTable().values()) {
            var end = (long)chunk.offset() + chunk.size();
            if (end > fileSize) {
                throw new IOException("Baked asset chunk exceeds file boundary: " + chunk.type());
            }
            lastByte = Math.max(lastByte, end);
        }
        if (lastByte != fileSize) {
            throw new IOException("Baked asset contains trailing or missing chunk data");
        }
    }
}
