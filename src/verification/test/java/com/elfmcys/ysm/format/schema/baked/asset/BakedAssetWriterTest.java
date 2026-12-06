package com.elfmcys.ysm.format.schema.baked.asset;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.format.container.AssetContainerReader;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.format.container.InlineChunkReader;
import com.elfmcys.ysm.format.schema.file.AssetFileWriter;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.ModelHashing;
import com.elfmcys.ysm.proto.baked.asset.BakedAnimationEntryProto;
import com.elfmcys.ysm.proto.baked.asset.BakedAssetManifestProto;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.InstructionKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.LoopType;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.testutil.ProtobufJavaOracle;
import com.elfmcys.ysm.util.ProtoBytes;
import com.elfmcys.ysm.util.ProtoUtil;
import com.google.protobuf.DynamicMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BakedAssetWriterTest {
    private static final Hash256 CONTAINER_ID = hash(1);
    private static final Hash256 INPUT_HASH = hash(2);
    private static final String TARGET_ID = "player";

    @Test
    void keepsAnimationNamesAndSourceFilesSeparateInMemoryAndOnDisk(@TempDir Path temp) throws Exception {
        var first = animation("part\0clip");
        var second = animation("clip");
        var input = BakedAnimationSet.resident(ModelDataProto.newBuilder()
            .putAnimationFiles("source", AnimationFileProto.newBuilder().addAnimations(first).build())
            .putAnimationFiles("source\0part", AnimationFileProto.newBuilder().addAnimations(second).build()).build());
        assertEquals(first, input.source().load("source", first.name()));
        assertEquals(second, input.source().load("source\0part", second.name()));

        var file = temp.resolve("source-names.ysm-cache");
        try (var writer = new BakedAssetWriter();
            var channel = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            writer.setData(CONTAINER_ID, TARGET_ID, INPUT_HASH, input);
            writer.write(channel);
        }
        var source = open(file).animationSet(file).source();
        assertEquals(first.name(), source.load("source", first.name()).name());
        assertEquals(second.name(), source.load("source\0part", second.name()).name());
    }

    @Test
    void writesOneCanonicalZstdChunkPerAnimationInInputOrder(@TempDir Path temp) throws Exception {
        var source = List.of(animation("walk"), animation("idle"), animation("jump"));
        var file = writeAsset(temp.resolve("animations.ysm-cache"), source);

        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            var container = AssetContainerReader.read(channel);
            var manifest = readManifest(channel);
            var protobufManifest = readProtobufJava(channel,
                container.getChunkInfo(BakedAssetConstant.MANIFEST_CHUNK_NAME), "ysm.baked.asset.BakedAssetManifest");
            assertEquals(source.size() + 2, container.getChunkTable().size());
            assertNull(container.getChunkInfo("expression"));
            assertEquals(source.size(), manifest.animations().size());
            assertEquals(source.size(), protobufManifest.getRepeatedFieldCount(
                ProtobufJavaOracle.field(protobufManifest.getDescriptorForType(), "animations")));
            for (var index = 0; index < source.size(); index++) {
                var expectedChunk = BakedAssetConstant.ANIM_CHUNK_PREFIX + "%06d".formatted(index);
                var entry = manifest.animations().get(index);
                var chunk = container.getChunkInfo(expectedChunk);
                assertEquals(source.get(index).name(), entry.name());
                assertEquals(expectedChunk, entry.chunkName());
                assertNotNull(chunk);
                assertEquals("zstd", chunk.encoding());
                assertTrue(chunk.size() > 0);
                assertTrue(chunk.decodeSize() > 0);
            }
            var protobufAnimation =
                readProtobufJava(channel, container.getChunkInfo(BakedAssetConstant.ANIM_CHUNK_PREFIX + "000000"),
                    "mixel.asset.model.data.Animation");
            assertEquals("walk",
                protobufAnimation.getField(ProtobufJavaOracle.field(protobufAnimation.getDescriptorForType(), "name")));
        }

        var view = open(file);
        assertTrue(view.matches(CONTAINER_ID, TARGET_ID, INPUT_HASH));
        assertFalse(view.matches(hash(3), TARGET_ID, INPUT_HASH));
        assertFalse(view.matches(CONTAINER_ID, "vehicle", INPUT_HASH));
        assertFalse(view.matches(CONTAINER_ID, TARGET_ID, hash(3)));
    }

    @Test
    void writesEmptyAnimationSetWithItsManifest(@TempDir Path temp) throws Exception {
        var file = writeAsset(temp.resolve("empty.ysm-cache"), List.of());

        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            var container = AssetContainerReader.read(channel);
            assertEquals(2, container.getChunkTable().size());
            assertEquals(0, readManifest(channel).animations().size());
        }
        var animations = open(file).animationSet(file);
        var store = com.elfmcys.ysm.model.resource.client.AnimationStore.fromIndices(animations.bind(List.of(), null),
            animations.bindBorrowed("fallback/", null));
        assertTrue(store.keySet().isEmpty());
        assertNull(store.state("missing"));
    }

    @Test
    void readsOnlyTheRequestedAnimationChunk(@TempDir Path temp) throws Exception {
        var file = writeAsset(temp.resolve("isolated.ysm-cache"), List.of(animation("walk"), animation("broken")));
        int brokenOffset;
        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            brokenOffset = AssetContainerReader.read(channel)
                .getChunkInfo(BakedAssetConstant.ANIM_CHUNK_PREFIX + "000001").offset();
        }
        corruptByte(file, brokenOffset);

        var view = open(file);
        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            assertEquals("walk", view.readAnimation(channel, "main", "walk").name());
        }
        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            assertThrows(IOException.class, () -> view.readAnimation(channel, "main", "broken"));
        }
    }

    @Test
    void keepsInlineSamplesAndOrderedInstructionsInOneChunk(@TempDir Path temp) throws Exception {
        var sample = ProgramProto.newBuilder().setFormat(1).setBytecode(ByteBuffer.wrap(new byte[] {3})).build();
        var other = ProgramProto.newBuilder().setFormat(1).setBytecode(ByteBuffer.wrap(new byte[] {1})).build();
        var clip = animation("sample").toBuilder()
            .setBlendWeight(ExpressionValueProto.newBuilder().setProgram(sample).build())
            .addInstructionKeyframes(InstructionKeyFrameProto.newBuilder().addPrograms(other, sample, other).build())
            .build();
        var file = writeAsset(temp.resolve("inline.ysm-cache"), List.of(clip));
        try (var channel = FileChannel.open(file)) {
            var index = AssetContainerReader.read(channel).getChunkTable();
            assertEquals(3, index.size());
            var decoded = readProtobufJava(channel, index.get("animation/000000"), "mixel.asset.model.data.Animation");
            var blend = (DynamicMessage)field(decoded, "blend_weight");
            var inline = (DynamicMessage)field(blend, "program");
            assertEquals(1, field(inline, "format"));
            var sampleBytes = com.google.protobuf.ByteString.copyFrom(new byte[] {3});
            var otherBytes = com.google.protobuf.ByteString.copyFrom(new byte[] {1});
            assertEquals(sampleBytes, field(inline, "bytecode"));
            var frames = (List<?>)field(decoded, "instruction_keyframes");
            assertEquals(1, frames.size());
            var bodies = (List<?>)field((DynamicMessage)frames.get(0), "programs");
            assertEquals(List.of(otherBytes, sampleBytes, otherBytes),
                bodies.stream().map(body -> field((DynamicMessage)body, "bytecode")).toList());
        }
        try (var phase = open(file).animationSet(file).source().openReadPhase()) {
            var value = phase.load("main", "sample");
            assertEquals(sample, value.blendWeight().orElseThrow().program());
            assertEquals(List.of(other, sample, other), value.instructionKeyframes().get(0).programs());
        }
    }

    private static Object field(DynamicMessage message, String field) {
        return message.getField(ProtobufJavaOracle.field(message.getDescriptorForType(), field));
    }

    @Test
    void rejectsPreviousAnimationLayouts(@TempDir Path temp) throws Exception {
        var old = temp.resolve("old-combined.ysm-cache");
        try (var writer = new TestAssetWriter("ysm/animation-input-v1-units");
            var channel = FileChannel.open(old, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            writer.manifest(manifest());
            writer.write(channel);
        }
        assertRejected(old);
    }

    @Test
    void rejectsMalformedAnimationIndexesAndIncompleteFiles(@TempDir Path temp) throws Exception {
        var first = animation("first");
        var second = animation("second");

        var missing = manifest(entry("first", "animation/000000", first));
        assertRejected(writeCustom(temp.resolve("missing.ysm-cache"), missing, List.of()));

        var duplicateReference =
            manifest(entry("first", "animation/000000", first), entry("second", "animation/000000", second));
        assertRejected(writeCustom(temp.resolve("duplicate.ysm-cache"), duplicateReference,
            List.of(new Chunk("animation/000000", first, 9))));

        assertRejected(
            writeCustom(temp.resolve("extra.ysm-cache"), manifest(), List.of(new Chunk("animation/000000", first, 9))));

        var raw = manifest(entry("first", "animation/000000", first));
        assertRejected(
            writeCustom(temp.resolve("raw.ysm-cache"), raw, List.of(new Chunk("animation/000000", first, 0))));

        var truncated = writeAsset(temp.resolve("truncated.ysm-cache"), List.of(first));
        try (var channel = FileChannel.open(truncated, StandardOpenOption.WRITE)) {
            channel.truncate(channel.size() - 1);
        }
        assertRejected(truncated);
    }

    @Test
    void rejectsAnimationPayloadWhoseNameDoesNotMatchItsIndex(@TempDir Path temp) throws Exception {
        var payload = animation("payload-name");
        var manifest = manifest(entry("index-name", "animation/000000", payload));
        var file = writeCustom(temp.resolve("name-mismatch.ysm-cache"), manifest,
            List.of(new Chunk("animation/000000", payload, 9)));

        var view = open(file);
        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            assertThrows(IOException.class, () -> view.readAnimation(channel, "main", "index-name"));
        }
    }

    @Test
    void publishesOnlyAfterACompleteCandidateValidates(@TempDir Path temp) throws Exception {
        try (var cache = new AtomicSharedCache(temp.resolve("cache"));
            var staging = cache.reserve(com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool.BAKE)) {
            var target =
                cache.path(com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool.BAKE, staging.location().fileId());
            writeAsset(staging.file(), List.of(animation("walk")));
            assertFalse(Files.exists(target));
            staging.publish(candidate -> new BakedAssetView(candidate).matches(CONTAINER_ID, TARGET_ID, INPUT_HASH),
                AtomicSharedCache.AtomicReplacement::run);
            assertTrue(open(target).matches(CONTAINER_ID, TARGET_ID, INPUT_HASH));
            try (var failed = cache.reserve(com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool.BAKE)) {
                writeAsset(failed.file(), List.of(animation("walk")));
                assertThrows(IOException.class,
                    () -> failed.publish(ignored -> false, AtomicSharedCache.AtomicReplacement::run));
                assertFalse(Files.exists(cache.path(com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool.BAKE,
                    failed.location().fileId())));
            }
        }
    }

    @Test
    void rejectsEmptyAndDuplicateAnimationNames(@TempDir Path temp) {
        assertThrows(IOException.class, () -> writeAsset(temp.resolve("empty-name.ysm-cache"), List.of(animation(""))));
        assertThrows(IOException.class,
            () -> writeAsset(temp.resolve("duplicate-name.ysm-cache"), List.of(animation("walk"), animation("walk"))));
    }

    private static void writeAsset(com.elfmcys.ysm.model.storage.CacheFile file, List<AnimationProto> animations)
        throws IOException {
        try (var writer = new BakedAssetWriter()) {
            writer.setData(CONTAINER_ID, TARGET_ID, INPUT_HASH, input(animations));
            writer.write(file);
        }
    }

    private static Path writeAsset(Path file, List<AnimationProto> animations) throws IOException {
        Files.createDirectories(file.getParent());
        try (var writer = new BakedAssetWriter(); var channel = FileChannel.open(file, StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            writer.setData(CONTAINER_ID, TARGET_ID, INPUT_HASH, input(animations));
            writer.write(channel);
        }
        return file;
    }

    private static Path writeCustom(Path file, BakedAssetManifestProto manifest, List<Chunk> chunks)
        throws IOException {
        try (var writer = new TestAssetWriter(); var channel = FileChannel.open(file, StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
            for (var chunk : chunks) {
                writer.animation(chunk.name(), chunk.animation(), chunk.compression());
            }
            writer.manifest(manifest);
            writer.write(channel);
        }
        return file;
    }

    private static BakedAssetView open(Path file) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            return new BakedAssetView(channel);
        }
    }

    private static BakedAssetManifestProto readManifest(FileChannel channel) throws IOException {
        var chunk = AssetContainerReader.read(channel).getChunkInfo(BakedAssetConstant.MANIFEST_CHUNK_NAME);
        try (var data = InlineChunkReader.readPayload(channel, chunk, BufferType.ARRAY)) {
            return BakedAssetManifestProto.parseFrom(ProtoUtil.source((ArrayBuffer)data));
        }
    }

    private static DynamicMessage readProtobufJava(FileChannel channel, AssetContainerView.ChunkInfo chunk,
        String messageName) throws IOException {
        try (var data = InlineChunkReader.readPayload(channel, chunk, BufferType.ARRAY)) {
            return ProtobufJavaOracle.parse(messageName, ProtoBytes.copy(data.nio()));
        }
    }

    private static BakedAssetManifestProto manifest(BakedAnimationEntryProto... entries) {
        var manifest = BakedAssetManifestProto.newBuilder().setRenderTargetId(TARGET_ID)
            .setContainerId(ProtoBytes.wrap(CONTAINER_ID)).setInputHash(ProtoBytes.wrap(INPUT_HASH));
        for (var entry : entries) {
            manifest.addAnimations(entry);
        }
        return manifest.build();
    }

    private static BakedAnimationEntryProto entry(String name, String chunkName, AnimationProto source)
        throws IOException {
        var entry = BakedAnimationEntryProto.newBuilder().setName(name).setSourceFile("main").setChunkName(chunkName)
            .setSourceHash(ProtoBytes.wrap(ModelHashing.blake3(ProtoUtil.serializeToArray(source))));
        return entry.build();
    }

    private static AnimationProto animation(String name) {
        return AnimationProto.newBuilder().setName(name).setLength(0).setLoop(LoopType.UNSPECIFIED).build();
    }

    private static BakedAnimationSet input(List<AnimationProto> animations) {
        return new BakedAnimationSet(Map.of("main", animations.stream().map(AnimationProto::name).toList()),
            (file, name) -> animations.stream().filter(value -> value.name().equals(name)).findFirst().orElseThrow());
    }

    private static Hash256 hash(int value) {
        var bytes = new byte[Hash256.SIZE];
        Arrays.fill(bytes, (byte)value);
        return new Hash256(bytes);
    }

    private static void corruptByte(Path file, int offset) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            var value = ByteBuffer.allocate(1);
            channel.position(offset);
            channel.read(value);
            value.flip();
            var corrupted = (byte)(value.get() ^ 0x7f);
            value.clear().put(corrupted).flip();
            channel.position(offset);
            channel.write(value);
        }
    }

    private static void assertRejected(Path file) {
        assertThrows(IOException.class, () -> open(file));
    }

    private record Chunk(String name, AnimationProto animation, int compression) {
    }

    private static final class TestAssetWriter extends AssetFileWriter {
        private TestAssetWriter() {
            this(BakedAssetConstant.SCHEMA_ID);
        }

        private TestAssetWriter(String schema) {
            setSchemaId(schema);
            setProperty(BakedAssetConstant.PROP_VERSION, BakedAssetConstant.CURRENT_VERSION.toString());
        }

        private void animation(String name, AnimationProto animation, int compression) throws IOException {
            addProtoChunk(name, animation, compression);
        }

        private void manifest(BakedAssetManifestProto manifest) throws IOException {
            addProtoChunk(BakedAssetConstant.MANIFEST_CHUNK_NAME, manifest, 0);
        }
    }
}
