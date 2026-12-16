package com.elfmcys.ysm.model.resource.client.remote;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.container.AssetContainerView.ChunkInfo;
import com.elfmcys.ysm.format.container.ChunkDecoding;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.schema.model.RenderTargetChunkPlan;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.format.schema.file.ChunkDataSource;
import com.elfmcys.ysm.model.storage.TestCacheFiles;
import com.elfmcys.ysm.util.BufferHash;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.natives.storage.NativeArtifactIndex.ExactKind;
import com.elfmcys.ysm.network.forge.ClientSessionWireProbe;
import com.elfmcys.ysm.natives.Zstd;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class RemoteChunkRepresentationTest {
    @TempDir
    Path temp;

    @Test
    void exactStoredSizesCanBeReadFromDiskAndHandoffAtTheSameTime() throws Exception {
        var logical = new byte[8192];
        for (int i = 0; i < logical.length; i++)
            logical[i] = (byte)((i * i / 31 + i % 41) % 103);
        var longEncoding = encode(logical, 1);
        var shortEncoding = encode(logical, 19);
        assertTrue(longEncoding.stored.length > shortEncoding.stored.length);
        assertArrayEquals(shortEncoding.chunk.hash(), longEncoding.chunk.hash());
        try (var store = new RemoteModelStore(temp)) {
            var writes = store.storageBinding().region().cache().derivedWork();
            store.publishChunk(longEncoding.chunk, longEncoding.stored);
            writes.awaitIdle();
            var release = new CountDownLatch(1);
            try {
                assertNotNull(writes.submit(gate -> await(release)));
                assertContent(() -> store.publishChunk(shortEncoding.chunk, longEncoding.stored));
                assertNull(store.probeChunk(shortEncoding.chunk));
                var differentDecodedSize = new ChunkInfo(shortEncoding.chunk.type(), shortEncoding.chunk.encoding(), 0,
                    shortEncoding.chunk.size(), logical.length + 1, 0, 0, 0, shortEncoding.chunk.hash());
                store.publishChunk(shortEncoding.chunk, shortEncoding.stored);
                assertFalse(store.indexed(shortEncoding.chunk));
                assertStoredAndLogical(store.chunkSource(), longEncoding, logical);
                assertStoredAndLogical(store.chunkSource(), shortEncoding, logical);
                assertNull(store.probeChunk(differentDecodedSize));
            } finally {
                release.countDown();
            }
            writes.awaitIdle();
        }

        try (var reopened = new RemoteModelStore(temp)) {
            assertStoredAndLogical(reopened.chunkSource(), longEncoding, logical);
            assertStoredAndLogical(reopened.chunkSource(), shortEncoding, logical);
            var differentDecodedSize = new ChunkInfo(shortEncoding.chunk.type(), shortEncoding.chunk.encoding(), 0,
                shortEncoding.chunk.size(), logical.length + 1, 0, 0, 0, shortEncoding.chunk.hash());
            assertNull(reopened.probeChunk(differentDecodedSize));
        }
    }

    private static void assertStoredAndLogical(ChunkDataSource source, Encoded expected, byte[] logical)
        throws IOException {
        assertArrayEquals(expected.stored, source.readStoredVerifiedBytes(expected.chunk));
        assertArrayEquals(logical, source.readPayloadBytes(expected.chunk));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "RGBA"})
    void rgbaTargetsAndPresentationImagesMatchTheRequestingDescriptor(String encodingB) throws Exception {
        var base = fixture();
        try (var baseMetadata = base.representation()) {
            var manifest = base.modelFile().getManifest();
            var player = manifest.renderTargets().stream().filter(target -> target.targetId().equals("player"))
                .findFirst().orElseThrow();
            var name = player.textures().keySet().iterator().next();
            var original = player.textures().get(name);
            var image = original.uv().withFormat("RGBA");
            var pixels = new byte[4 * image.width() * image.height()];
            for (var i = 0; i < pixels.length; i++)
                pixels[i] = (byte)(31 * i + 17);
            var digest = BufferHash.blake3(ArrayBuffer.borrow(pixels));
            var imageType = base.modelFile().getFileView().blobChunkInfo(image.blobId()).type();
            var textures = new Object2ObjectOpenHashMap<>(player.textures());
            textures.put(name, original.withUv(image));
            var targets = new ObjectArrayList<>(manifest.renderTargets());
            targets.set(targets.indexOf(player), player.withTextures(textures));
            var info = manifest.info();
            var both = manifest.withRenderTargets(targets)
                .withInfo(info.withSettings(info.settings().withGuiForeground(image)));
            var dims = (image.width() << 16) | image.height();
            var chunkA = new ChunkInfo(imageType, "", 0, pixels.length, dims, 0, 0, 0, digest);
            var chunkB = new ChunkInfo(imageType, encodingB, 0, pixels.length, dims, 0, 0, 0, digest);
            var modelA = RemoteChunkModelFixture.write(base, temp.resolve("rgba-a.ysgp"),
                RemoteChunkModelFixture.rename(both, "cache/rgba-a"),
                Map.of(imageType, new RemoteChunkModelFixture.StoredChunk(chunkA, ArrayBuffer.borrow(pixels))));
            var modelB = RemoteChunkModelFixture.write(base, temp.resolve("rgba-b.ysgp"),
                RemoteChunkModelFixture.rename(both, "cache/rgba-b"),
                Map.of(imageType, new RemoteChunkModelFixture.StoredChunk(chunkB, ArrayBuffer.borrow(pixels))));
            var root = temp.resolve("shared-region");
            try (var publishedA = modelA.representation(); var publishedB = modelB.representation();
                var store = new RemoteModelStore(root); var wire = new ClientSessionWireProbe();
                var link = wire.openChunkLink()) {
                assertNotEquals(publishedA.identity().modelId(), publishedB.identity().modelId());
                assertNotEquals(publishedA.containerId(), publishedB.containerId());
                var a = store.commitMetadataPrefix(publishedA.identity(), publishedA.metadataPrefix().orElseThrow());
                var b = store.commitMetadataPrefix(publishedB.identity(), publishedB.metadataPrefix().orElseThrow());
                try (var aMetadata = a.representation(); var bMetadata = b.representation()) {
                    var requiredA = aMetadata.view().getFileView().blobChunkInfo(image.blobId());
                    var requiredB = bMetadata.view().getFileView().blobChunkInfo(image.blobId());
                    assertArrayEquals(requiredA.hash(), requiredB.hash());
                    assertEquals(requiredA.size(), requiredB.size());
                    assertEquals(requiredA.decodeSize(), requiredB.decodeSize());
                    assertEquals(encodingB, requiredB.encoding());
                    var target = bMetadata.view().getPlayer();
                    var descriptor = target.textureDescriptor(name);
                    for (var chunk : RenderTargetChunkPlan.chunks(bMetadata.view(), target.id(), name)) {
                        if (!chunk.equals(requiredB))
                            store.publishChunk(chunk, modelB.chunks().readStoredVerifiedBytes(chunk));
                    }
                    var writes = store.storageBinding().region().cache().derivedWork();
                    writes.awaitIdle();
                    var release = new CountDownLatch(1);
                    try {
                        assertNotNull(writes.submit(gate -> await(release)));
                        a.acceptImage(requiredA, modelA.chunks().readStoredVerified(requiredA, BufferType.ARRAY));
                        assertCachedRgba(a, requiredA, pixels);
                        assertEquals(encodingB.isEmpty(), b.cachedImage(requiredB).isPresent());
                        var probe = b.probeTarget(target.id(), descriptor, () -> false, false);
                        assertEquals(encodingB.isEmpty() ? List.of() : List.of(requiredB), probe.missing());
                        assertNull(probe.offlineFailure());
                    } finally {
                        release.countDown();
                    }
                    writes.awaitIdle();
                    var probe = b.probeTarget(target.id(), descriptor, () -> false, true);
                    final RemoteModelContent prepared;
                    if (encodingB.isEmpty()) {
                        prepared = probe.prepared();
                    } else {
                        assertTrue(b.cachedImage(requiredB).isEmpty());
                        var loaded = new CompletableFuture<RemoteModelContent>();
                        probe.fetch(link, Runnable::run, () -> false, (content, failure) -> {
                            if (failure == null)
                                loaded.complete(content);
                            else
                                loaded.completeExceptionally(failure);
                        });
                        var request = wire.expectOrdinaryChunkRequest(publishedB.identity(), requiredB);
                        link.reply(request, requiredB.type(), pixels);
                        prepared = loaded.get(2, TimeUnit.SECONDS);
                    }
                    wire.noOutbound();
                    assertStoredAndLogical(prepared.chunks(), new Encoded(requiredB, pixels), pixels);
                    assertCachedRgba(a, requiredA, pixels);
                    assertCachedRgba(b, requiredB, pixels);

                    var isolatedRoot = temp.resolve("isolated-region");
                    try (var isolated = new RemoteModelStore(isolatedRoot)) {
                        var isolatedB = isolated.commitMetadataPrefix(publishedB.identity(),
                            publishedB.metadataPrefix().orElseThrow());
                        try (var isolatedMetadata = isolatedB.representation()) {
                            assertTrue(isolatedB.cachedImage(requiredB).isEmpty());
                            var legacyKey =
                                publishedB.modelId() + "/" + new Hash256(requiredB.hash()) + "/" + encodingB;
                            var legacyFile = TestCacheFiles.path(isolatedRoot, ExactKind.CHUNK, legacyKey, true);
                            Files.write(legacyFile, pixels);
                            assertTrue(isolatedB.cachedImage(requiredB).isEmpty());
                        }
                    }
                }
            }
        }
    }

    private static void assertCachedRgba(RemoteModelContent remote, ChunkInfo chunk, byte[] pixels) throws IOException {
        var cached = remote.cachedImage(chunk).orElseThrow();
        var view = cached.representation().view();
        var image = view.getManifest().info().settings().guiForegroundUnsafe();
        try (var rgba = view.getFileView().imageBlobSource(cached.chunks(), image).open()) {
            assertEquals(Image.Format.RGBA, rgba.format());
            assertEquals(image.width(), rgba.width());
            assertEquals(image.height(), rgba.height());
            var read = new byte[pixels.length];
            rgba.data().nio().get(read);
            assertArrayEquals(pixels, read);
        }
    }

    @Test
    void anotherStoredSizeIsMissingAndOnlineRequiresTheRequestedBytes() throws Exception {
        var source = fixture();
        try (var representation = source.representation()) {
            var target = source.modelFile().getPlayer();
            var texture = target.getTextureNames().iterator().next();
            var declared = target.textureDescriptor(texture);
            var chunks = RenderTargetChunkPlan.chunks(source.modelFile(), target.id(), texture);
            var required = chunks.stream().filter(ChunkDecoding::isZstd).findFirst().orElseThrow();
            var exact = source.chunks().readStoredVerifiedBytes(required);
            var logical = source.chunks().readPayloadBytes(required);
            var alternate = withSkippableFrame(required, exact);
            var root = temp.resolve("cache");
            var identity = representation.identity();
            try (var store = new RemoteModelStore(root)) {
                store.commitMetadataPrefix(identity, representation.metadataPrefix().orElseThrow()).representation()
                    .close();
                for (var chunk : chunks) {
                    if (!chunk.equals(required))
                        store.publishChunk(chunk, source.chunks().readStoredVerifiedBytes(chunk));
                }
                store.publishChunk(alternate.chunk, alternate.stored);
                store.storageBinding().region().cache().derivedWork().awaitIdle();
            }
            try (var store = new RemoteModelStore(root)) {
                var remote = store.openContent(identity);
                try (var metadata = remote.representation()) {
                    var missing = remote.probeTarget(target.id(), declared, () -> false, false);
                    assertEquals(List.of(required), missing.missing());
                    assertNull(missing.offlineFailure());
                    var rejected =
                        assertThrows(CompletionException.class, () -> fetch(missing, alternate.stored).join());
                    assertEquals(AssetLoadException.Reason.CONTENT,
                        assertInstanceOf(AssetLoadException.class, rejected.getCause()).reason());
                    assertNull(store.probeChunk(required));
                    var prepared = fetch(missing, exact).join();
                    assertStoredAndLogical(prepared.chunks(), new Encoded(required, exact), logical);
                    store.storageBinding().region().cache().derivedWork().awaitIdle();
                }
            }
            try (var store = new RemoteModelStore(root)) {
                var recovered = store.openContent(identity);
                try (var metadata = recovered.representation()) {
                    var prepared = recovered.probeTarget(target.id(), declared, () -> false, false).prepared();
                    assertStoredAndLogical(prepared.chunks(), new Encoded(required, exact), logical);
                    assertStoredAndLogical(store.chunkSource(), alternate, logical);
                }
            }
        }
    }

    private ManagedContainer fixture() throws Exception {
        var manifest = Objects.requireNonNull(getClass().getResource("/assets/ysm/builtin/misc/1_alex/ysm.json"));
        var source = Path.of(manifest.toURI()).getParent();
        try (var vfs = new Directory(source)) {
            var file = ModelParser.parse(vfs, Files.createDirectories(temp.resolve("fixture")),
                DefaultAnimationFilter.keepAll());
            return ManagedContainer.openDirect(file,
                new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("fixture")));
        }
    }

    private static CompletableFuture<RemoteModelContent> fetch(RemoteModelContent.ChunkProbe probe, byte[] stored) {
        var result = new CompletableFuture<RemoteModelContent>();
        probe.fetch((identity, chunks, receiver) -> {
            try {
                assertEquals(1, chunks.size());
                receiver.accept(chunks.get(0), ArrayBuffer.borrow(stored));
                return CompletableFuture.completedFuture(null);
            } catch (IOException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        }, Runnable::run, () -> false, (value, failure) -> {
            if (failure == null)
                result.complete(value);
            else
                result.completeExceptionally(failure);
        });
        assertTrue(result.isDone());
        return result;
    }

    static String indexKey(ChunkInfo chunk) {
        return "chunk-v1:%s/%d/%d/%s".formatted(new Hash256(chunk.hash()), chunk.size(), chunk.decodeSize(),
            chunk.encoding());
    }

    static Encoded encode(byte[] logical, int level) {
        var hash = new byte[Hash256.SIZE];
        try (var source = ArrayBuffer.borrow(logical).copyNative();
            var compressed = Zstd.compressAndHash(source, hash, level)) {
            var stored = new byte[compressed.size()];
            compressed.nio().get(stored);
            var chunk = new ChunkInfo("asset", "zstd", 0, stored.length, logical.length, 0, 0, 0, hash);
            return new Encoded(chunk, stored);
        }
    }

    static Encoded withSkippableFrame(ChunkInfo chunk, byte[] exact) {
        var stored = Arrays.copyOf(exact, exact.length + 8);
        // A legal empty frame changes the stored size while preserving the payload and digest.
        System.arraycopy(new byte[] {0x50, 0x2a, 0x4d, 0x18}, 0, stored, exact.length, 4);
        var descriptor = new ChunkInfo(chunk.type(), chunk.encoding(), 0, stored.length, chunk.decodeSize(),
            chunk.flags(), chunk.alignSize(), chunk.alignmentShift(), chunk.hash());
        return new Encoded(descriptor, stored);
    }

    private static void assertContent(Executable operation) {
        assertEquals(AssetLoadException.Reason.CONTENT, assertThrows(AssetLoadException.class, operation).reason());
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(10, TimeUnit.SECONDS))
                throw new IOException("Timed out waiting for representation checks");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        }
    }

    record Encoded(ChunkInfo chunk, byte[] stored) {
    }
}
