package com.elfmcys.ysm.model.resource.client.audio;

import com.elfmcys.ysm.buffer.SharedBuffer;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.schema.file.ChunkDataSource;
import com.elfmcys.ysm.format.schema.model.views.SoundMedia;
import com.elfmcys.ysm.model.catalog.RawModelImporter;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.resource.client.TargetSoundResources;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkFetcher;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelContent;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelStore;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.natives.storage.NativeArtifactIndex.ExactKind;
import com.elfmcys.ysm.model.storage.TestCacheFiles;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class SoundResourceAccessIntegrationTest {
    @TempDir
    Path temp;

    @Test
    void targetCloseRevokesAccessButKeepsSharedFirstChunksValid() throws Exception {
        try (var fixture = createFixture("target")) {
            var reads = new java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>();
            var counted = counting(fixture.content, reads);
            var first = fixture.sound.chunkInfos().get(0);
            var sounds = new LinkedHashMap<>(fixture.content.representation().view().getCommon().sounds());
            sounds.put("tone_alias", fixture.sound);

            var resources = TargetSoundResources.prepare(() -> false, fixture.content.representation().identity(),
                sounds, counted.chunks());
            var source = resources.bind(fixture.sound);
            assertEquals(first.size(), resources.retainedBytes());
            assertEquals(1, count(reads, first.type()));
            for (var tail : fixture.sound.chunkInfos().subList(1, fixture.sound.chunkInfos().size())) {
                assertEquals(0, count(reads, tail.type()));
            }
            var retained = source.acquireFirstChunk();
            var expected = fixture.content.chunks().readPayload(first, BufferType.NATIVE);
            try (var acquired = resources.acquire()) {
                assertSame(retained, acquired.bind(fixture.sound).acquireFirstChunk());
            }
            resources.close();
            assertThrows(AssetLoadException.class, source::acquireFirstChunk);
            assertArrayEquals(bytes(expected), bytes(retained));
        }
    }

    @Test
    void verifiedAccessEnforcesOrderWindowAndExactIdentity() throws Exception {
        try (var fixture = createFixture("window")) {
            assertTrue(fixture.sound.chunkInfos().size() >= 3,
                "bundled long audio must exercise more than the first/tail window");
            try (var resources = TargetSoundResources.prepare(() -> false, fixture.content.representation().identity(),
                fixture.content.representation().view().getCommon().sounds(), fixture.content.chunks())) {
                var source = resources.bind(fixture.sound);
                try (var access =
                    VerifiedChunkAccess.create(source, fixture.content, null, Runnable::run, Runnable::run)) {
                    var firstInterest = request(access, 0);
                    var first = firstInterest.join();
                    firstInterest.cancel(false);
                    assertThrows(IllegalArgumentException.class, () -> request(access, 2));
                    var second = request(access, 1).join();
                    assertThrows(IllegalStateException.class, () -> request(access, 2));
                    assertEquals(source.representation(), first.representation());
                    assertEquals(source.media().mediaIdentity(), first.mediaIdentity());

                    first.close();
                    try (second; var third = request(access, 2).join()) {
                        assertEquals(2, third.index());
                    }
                }
                resources.close();
                assertThrows(AssetLoadException.class,
                    () -> VerifiedChunkAccess.create(source, fixture.content, null, Runnable::run, Runnable::run));
            }
        }
    }

    @Test
    void restartKeepsTheAcceptedGrantAndOnlyReacquiresTailChunks() throws Exception {
        try (var fixture = createFixture("restart")) {
            var reads = new java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>();
            var counted = counting(fixture.content, reads);
            try (var resources = TargetSoundResources.prepare(() -> false, fixture.content.representation().identity(),
                fixture.content.representation().view().getCommon().sounds(), counted.chunks())) {
                var source = resources.bind(fixture.sound);
                var first = fixture.sound.chunkInfos().get(0);
                try (var original = VerifiedChunkAccess.create(source, counted, null, Runnable::run, Runnable::run)) {
                    assertThrows(IllegalStateException.class, original::restart);
                    for (int index = 0; index < fixture.sound.chunkInfos().size(); index++) {
                        close(request(original, index).join());
                    }
                    try (var restarted = original.restart()) {
                        resources.close();
                        assertThrows(IllegalStateException.class, () -> request(original, 0));
                        try (var chunk = request(restarted, 0).join()) {
                            assertEquals(source.representation(), chunk.representation());
                            assertEquals(source.media().mediaIdentity(), chunk.mediaIdentity());
                            assertThrows(IllegalArgumentException.class, () -> request(restarted, 0));
                        }
                        for (int index = 1; index < fixture.sound.chunkInfos().size(); index++) {
                            close(request(restarted, index).join());
                        }
                    }
                }
                assertEquals(1, count(reads, first.type()));
                for (var tail : fixture.sound.chunkInfos().subList(1, fixture.sound.chunkInfos().size())) {
                    assertEquals(2, count(reads, tail.type()));
                }
            }
        }
    }

    @Test
    void remoteTargetRequestsEveryFirstChunkAndNoTail() throws Exception {
        try (var fixture = createFixture("target-remote");
            var store = new RemoteModelStore(temp.resolve("target-store"))) {
            var remote = commitMetadata(store, fixture.content);
            var requested = new AtomicReference<List<AssetContainerView.ChunkInfo>>();
            var workers = Executors.newSingleThreadExecutor();
            try {
                var target = remote.representation().view().getRenderTargets().stream().findFirst().orElseThrow();
                var texture = target.getTextureNames().stream().findFirst().orElseThrow();
                var probe = remote.probeTarget(target.id(), target.textureDescriptor(texture), () -> false, true);
                var retained = new CompletableFuture<Integer>();
                probe.fetch(fetchFrom(fixture.content, requested), workers, () -> false, (prepared, error) -> {
                    if (error != null)
                        retained.completeExceptionally(error);
                    else
                        try (var resources =
                            TargetSoundResources.prepare(() -> false, prepared.representation().identity(),
                                prepared.representation().view().getCommon().sounds(), prepared.chunks())) {
                            retained.complete(resources.retainedBytes());
                        } catch (IOException failure) {
                            retained.completeExceptionally(failure);
                        }
                });
                var first = fixture.sound.chunkInfos().get(0);
                assertEquals(first.size(), retained.join().longValue());
                assertTrue(requested.get().stream().anyMatch(chunk -> chunk.type().equals(first.type())));
                for (var tail : fixture.sound.chunkInfos().subList(1, fixture.sound.chunkInfos().size())) {
                    assertFalse(requested.get().stream().anyMatch(chunk -> chunk.type().equals(tail.type())));
                }
            } finally {
                workers.shutdownNow();
                workers.awaitTermination(10, TimeUnit.SECONDS);
                remote.representation().close();
            }
        }
    }

    @Test
    void sharedRemoteFlightCancelsOnlyAfterItsLastInterest() throws Exception {
        try (var fixture = createFixture("cancel"); var store = new RemoteModelStore(temp.resolve("cancel-store"))) {
            var remote = commitMetadata(store, fixture.content);
            var workers = Executors.newSingleThreadExecutor();
            var accepted = new CompletableFuture<Void>();
            var fetches = new AtomicInteger();
            RemoteChunkFetcher fetcher = (identity, chunks, receiver) -> {
                fetches.incrementAndGet();
                return accepted;
            };
            try (var resources = readyRemote(remote, fixture.content);
                var first = access(resources, remote, fetcher, workers);
                var second = access(resources, remote, fetcher, workers)) {
                close(request(first, 0).join());
                close(request(second, 0).join());
                var firstTail = request(first, 1);
                var secondTail = request(second, 1);
                workers.submit(() -> {
                }).get(10, TimeUnit.SECONDS);
                assertEquals(1, fetches.get());

                firstTail.cancel(false);
                assertFalse(accepted.isCancelled());
                secondTail.cancel(false);
                assertTrue(accepted.isCancelled());
            } finally {
                workers.shutdownNow();
                workers.awaitTermination(10, TimeUnit.SECONDS);
                remote.representation().close();
            }
        }
    }

    @Test
    void sharedRemoteFlightPublishesOneVerifiedChunkForLaterCacheHits() throws Exception {
        try (var fixture = createFixture("shared"); var store = new RemoteModelStore(temp.resolve("shared-store"))) {
            var remote = commitMetadata(store, fixture.content);
            var deliveries = new AtomicInteger();
            remote.storageBinding().region().usageObserver((container, timestamp) -> deliveries.incrementAndGet());
            var workers = Executors.newSingleThreadExecutor();
            var accepted = new CompletableFuture<Void>();
            var fetches = new AtomicInteger();
            var receiver = new AtomicReference<RemoteChunkFetcher.ChunkReceiver>();
            var requested = new AtomicReference<AssetContainerView.ChunkInfo>();
            RemoteChunkFetcher fetcher = (identity, chunks, sink) -> {
                fetches.incrementAndGet();
                receiver.set(sink);
                requested.set(chunks.get(0));
                return accepted;
            };
            try (var resources = readyRemote(remote, fixture.content);
                var first = access(resources, remote, fetcher, workers);
                var second = access(resources, remote, fetcher, workers)) {
                close(request(first, 0).join());
                close(request(second, 0).join());
                var firstTail = request(first, 1);
                var secondTail = request(second, 1);
                workers.submit(() -> {
                }).get(10, TimeUnit.SECONDS);
                assertEquals(1, fetches.get());

                {
                    var stored = fixture.content.chunks().readStoredVerified(requested.get(), BufferType.NATIVE);
                    receiver.get().accept(requested.get(), stored);
                }
                accepted.complete(null);
                try (var firstChunk = firstTail.join(); var secondChunk = secondTail.join()) {
                    assertEquals(1, firstChunk.index());
                    assertEquals(1, secondChunk.index());
                    assertSame(firstChunk.acquireBuffer(), secondChunk.acquireBuffer());
                }

                try (var cached = access(resources, remote, (identity, chunks, sink) -> {
                    fetches.incrementAndGet();
                    return CompletableFuture.failedFuture(new AssertionError("cache hit fetched remotely"));
                }, workers)) {
                    close(request(cached, 0).join());
                    close(request(cached, 1).join());
                }
                assertEquals(1, fetches.get());
                workers.submit(() -> {
                }).get(10, TimeUnit.SECONDS);
                assertEquals(6, deliveries.get());
            } finally {
                workers.shutdownNow();
                workers.awaitTermination(10, TimeUnit.SECONDS);
                remote.representation().close();
            }
        }
    }

    @Test
    void delayedAudioDiskDamageReportsEachReadAndPreservesOfflineAndOnlineResults() throws Exception {
        var workers = Executors.newSingleThreadExecutor();
        try (var fixture = createFixture("damaged-audio"); var store = new RemoteModelStore(temp.resolve("cache"));
            var trace = new TraceTestScope(); var ignored = StorageTrace.use(trace.client().context())) {
            var remote = commitMetadata(store, fixture.content);
            try (var metadata = remote.representation(); var resources = readyRemote(remote, fixture.content)) {
                var shown = new CopyOnWriteArrayList<String>();
                trace.client().setDisplay((time, level, scope, content) -> shown.add(content));
                trace.startServer();
                var victim = fixture.sound.chunkInfos().get(1);
                var expected = bytes(fixture.content.chunks().readPayload(victim, BufferType.NATIVE));
                var requested = new AtomicReference<List<AssetContainerView.ChunkInfo>>();
                var fetches = new AtomicInteger();
                var port = fetchFrom(fixture.content, requested);
                RemoteChunkFetcher fetch = (identity, chunks, receiver) -> {
                    assertEquals(metadata.identity(), identity);
                    fetches.incrementAndGet();
                    return port.fetch(identity, chunks, receiver);
                };

                var absent = assertInstanceOf(AssetLoadException.class,
                    assertThrows(CompletionException.class, () -> readDelayedChunk(resources, remote, null, workers))
                        .getCause());
                assertEquals("Remote sound chunk is missing", absent.getMessage());
                assertArrayEquals(expected, readDelayedChunk(resources, remote, fetch, workers));
                assertEquals(List.of(victim), requested.get());
                remote.storageBinding().region().cache().derivedWork().awaitIdle();
                assertArrayEquals(expected, readDelayedChunk(resources, remote, null, workers));
                trace.flush();
                assertEquals(1, fetches.get());
                assertTrue(trace.events().stream().noneMatch(event -> event.getLevel() == Level.ERROR));

                var key = "chunk-v1:%s/%d/%d/%s".formatted(new Hash256(victim.hash()), victim.size(),
                    victim.decodeSize(), victim.encoding());
                var persisted = TestCacheFiles.path(store.root(), ExactKind.CHUNK, key, true);
                var bad = Files.readAllBytes(persisted);
                bad[0] ^= 1;
                Files.write(persisted, bad);
                var damaged = assertInstanceOf(AssetLoadException.class,
                    assertThrows(CompletionException.class, () -> readDelayedChunk(resources, remote, null, workers))
                        .getCause());
                assertEquals(AssetLoadException.Reason.CONTENT, damaged.reason());
                assertArrayEquals(expected, readDelayedChunk(resources, remote, fetch, workers));
                assertEquals(List.of(victim), requested.get());
                assertEquals(2, fetches.get());
                remote.storageBinding().region().cache().derivedWork().awaitIdle();
                assertArrayEquals(expected, readDelayedChunk(resources, remote, null, workers));

                trace.flush();
                var errors = trace.events().stream().filter(event -> event.getLevel() == Level.ERROR)
                    .map(event -> event.getMessage().getFormattedMessage()).toList();
                assertTrue(errors.isEmpty(), errors::toString);
                assertTrue(shown.isEmpty());
                var subject = metadata.containerId() + "/" + victim.type();
                assertTrue(trace.events().stream().noneMatch(event -> event.getLevel() == Level.INFO));

                trace.client().set(TraceCategory.RESOURCE, true);
                try (var access = access(resources, remote, fetch, workers)) {
                    close(request(access, 0).join());
                    close(request(access, 1).join());
                    close(request(access, 2).join());
                }
                assertEquals(3, fetches.get());
                // Recovery published a different backing file for the same logical chunk.
                remote.storageBinding().region().cache().derivedWork().awaitIdle();
                Files.write(TestCacheFiles.path(store.root(), ExactKind.CHUNK, key, true), bad);
                assertThrows(CompletionException.class, () -> readDelayedChunk(resources, remote, null, workers));
                trace.flush();
                assertEquals(1, trace.count(Level.ERROR, "sound-cache-load"));
                assertTrue(trace.events().stream().anyMatch(event -> event.getLevel() == Level.ERROR
                    && event.getMessage().getFormattedMessage().contains(damaged.getMessage())));
                assertEquals(1, trace.count(Level.INFO, "aud-cache-chunk"));
                assertEquals(1, trace.count(Level.INFO, "aud-fetch-chunk"));
                var nextSubject = metadata.containerId() + "/" + fixture.sound.chunkInfos().get(2).type();
                assertTrue(trace.events().stream().filter(event -> event.getLevel() == Level.INFO)
                    .map(event -> event.getMessage().getFormattedMessage()).anyMatch(line -> line.contains(subject)
                        && line.contains(nextSubject) && line.contains("origin=client ")));
            }
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private static byte[] readDelayedChunk(TargetSoundResources resources, RemoteModelContent remote,
        RemoteChunkFetcher fetcher, java.util.concurrent.Executor workers) throws Exception {
        try (var cursor = access(resources, remote, fetcher, workers)) {
            close(request(cursor, 0).join());
            try (var chunk = request(cursor, 1).join()) {
                return bytes(chunk.acquireBuffer());
            }
        }
    }

    @Test
    void playbackReusesAnotherModelsVerifiedTailUnderItsOwnIdentity() throws Exception {
        try (var fixture = createFixture("shared-tail");
            var store = new RemoteModelStore(temp.resolve("shared-tail-store"));
            var wire = new com.elfmcys.ysm.network.forge.ClientSessionWireProbe(); var link = wire.openChunkLink()) {
            var manifest = com.elfmcys.ysm.model.resource.client.remote.RemoteChunkModelFixture
                .rename(fixture.content.modelFile().getManifest(), "cache/audio-b");
            var modelB = com.elfmcys.ysm.model.resource.client.remote.RemoteChunkModelFixture.write(fixture.content,
                temp.resolve("audio-b.ysgp"), manifest, java.util.Map.of());
            var a = commitMetadata(store, fixture.content);
            var b = commitMetadata(store, modelB);
            try (var sourceB = modelB.representation(); var metaA = a.representation(); var metaB = b.representation();
                var prepA = readyRemote(a, fixture.content); var prepB = readyRemote(b, modelB);
                var playingA = access(prepA, a, link, Runnable::run);
                var playingB = access(prepB, b, link, Runnable::run)) {
                assertNotEquals(metaA.identity().modelId(), metaB.identity().modelId());
                assertNotEquals(metaA.containerId(), metaB.containerId());
                var usage = new java.util.ArrayList<com.elfmcys.ysm.model.domain.Hash256>();
                b.storageBinding().region().usageObserver((container, timestamp) -> usage.add(container));
                close(request(playingA, 0).get(2, TimeUnit.SECONDS));
                var tail = request(playingA, 1);
                var chunkA = fixture.sound.chunkInfos().get(1);
                var expect = fixture.content.chunks().readStoredVerifiedBytes(chunkA);
                var id = wire.expectOrdinaryChunkRequest(metaA.identity(), chunkA);
                link.reply(id, chunkA.type(), expect);
                try (var read = tail.get(2, TimeUnit.SECONDS)) {
                    assertArrayEquals(expect, bytes(read.acquireBuffer()));
                }
                b.storageBinding().region().cache().derivedWork().awaitIdle();
                close(request(playingB, 0).get(2, TimeUnit.SECONDS));
                try (var read = request(playingB, 1).get(2, TimeUnit.SECONDS)) {
                    assertEquals(metaB.identity(), read.representation());
                    assertArrayEquals(expect, bytes(read.acquireBuffer()));
                }
                wire.noOutbound();
                assertEquals(
                    List.of(metaA.containerId(), metaA.containerId(), metaB.containerId(), metaB.containerId()), usage);
            }
        }
    }

    @Test
    void replacementConnectionDoesNotJoinTheOldAcceptedFlight() throws Exception {
        try (var fixture = createFixture("connection");
            var store = new RemoteModelStore(temp.resolve("connection-store"))) {
            var remote = commitMetadata(store, fixture.content);
            var workers = Executors.newSingleThreadExecutor();
            var oldAccepted = new CompletableFuture<Void>();
            var newAccepted = new CompletableFuture<Void>();
            var oldReceiver = new AtomicReference<RemoteChunkFetcher.ChunkReceiver>();
            var newReceiver = new AtomicReference<RemoteChunkFetcher.ChunkReceiver>();
            var requested = new AtomicReference<AssetContainerView.ChunkInfo>();
            RemoteChunkFetcher oldConnection = (identity, chunks, sink) -> {
                oldReceiver.set(sink);
                requested.set(chunks.get(0));
                return oldAccepted;
            };
            RemoteChunkFetcher newConnection = (identity, chunks, sink) -> {
                newReceiver.set(sink);
                requested.set(chunks.get(0));
                return newAccepted;
            };
            try (var resources = readyRemote(remote, fixture.content);
                var oldAccess = access(resources, remote, oldConnection, workers);
                var newAccess = access(resources, remote, newConnection, workers)) {
                close(request(oldAccess, 0).join());
                close(request(newAccess, 0).join());
                var oldTail = request(oldAccess, 1);
                var newTail = request(newAccess, 1);
                workers.submit(() -> {
                }).get(10, TimeUnit.SECONDS);
                assertTrue(oldReceiver.get() != null);
                assertTrue(newReceiver.get() != null);

                {
                    var stored = fixture.content.chunks().readStoredVerified(requested.get(), BufferType.NATIVE);
                    oldReceiver.get().accept(requested.get(), stored);
                }
                oldAccepted.complete(null);
                close(oldTail.join());
                assertFalse(newTail.isDone());

                {
                    var stored = fixture.content.chunks().readStoredVerified(requested.get(), BufferType.NATIVE);
                    newReceiver.get().accept(requested.get(), stored);
                }
                newAccepted.complete(null);
                close(newTail.join());
            } finally {
                workers.shutdownNow();
                workers.awaitTermination(10, TimeUnit.SECONDS);
                remote.representation().close();
            }
        }
    }

    @Test
    void residentDefaultSoundSurvivesBackingFileRemoval() throws Exception {
        try (var fixture = createFixture("default")) {
            var encoded = Files.readAllBytes(fixture.container);
            var resident = ManagedContainer.openResidentDefault(encoded,
                new CatalogLocation(CatalogRootKind.BUILTIN, new ModelPath("audio-default")));
            Files.delete(fixture.container);
            try {
                var sound = resident.representation().view().getCommon().sounds().get("tone");
                sound.validateComplete(() -> false, resident.chunks());
                try (
                    var resources = TargetSoundResources.prepare(() -> false, resident.representation().identity(),
                        resident.representation().view().getCommon().sounds(), resident.chunks());
                    var access = VerifiedChunkAccess.create(resources.bind(sound), resident, null, Runnable::run,
                        Runnable::run)) {
                    for (var index = 0; index < sound.chunkInfos().size(); index++) {
                        close(request(access, index).join());
                    }
                }
            } finally {
                resident.representation().close();
            }
        }
    }

    private Fixture createFixture(String name) throws Exception {
        return createFixture(name, "/assets/ysm/builtin/wine_fox/07_jk/sounds/minuet.ogg");
    }

    private Fixture createFixture(String name, String audioResource) throws Exception {
        var source = copyRawFixture(temp.resolve(name + "-raw"), audioResource);
        var importer = new RawModelImporter(DefaultAnimationFilter.keepAll());
        final Path container;
        try (var captured = importer.capture(source)) {
            container =
                importer.convert(captured, Files.createDirectories(temp.resolve(name + "-output"))).stagedContainer();
        }
        var content = ManagedContainer.openDirect(container,
            new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("audio-" + name)));
        var sound = content.representation().view().getCommon().sounds().get("tone");
        return new Fixture(container, content, Objects.requireNonNull(sound));
    }

    private static Path copyRawFixture(Path destination, String audioResource) throws Exception {
        var manifest = SoundResourceAccessIntegrationTest.class.getResource("/assets/ysm/builtin/misc/1_alex/ysm.json");
        var source = Path.of(Objects.requireNonNull(manifest).toURI()).getParent();
        try (var paths = Files.walk(source)) {
            for (var path : paths.toList()) {
                var target = destination.resolve(source.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(path, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        var audio = SoundResourceAccessIntegrationTest.class.getResource(audioResource);
        Files.copy(Path.of(Objects.requireNonNull(audio).toURI()),
            Files.createDirectories(destination.resolve("sounds")).resolve("tone.ogg"),
            StandardCopyOption.REPLACE_EXISTING);
        return destination;
    }

    private static RemoteModelContent commitMetadata(RemoteModelStore store, ManagedContainer content)
        throws Exception {
        {
            var prefix = content.representation().metadataPrefix().orElseThrow();
            return store.commitMetadataPrefix(content.representation().identity(), prefix);
        }
    }

    private static RemoteChunkFetcher fetchFrom(ManagedContainer source,
        AtomicReference<List<AssetContainerView.ChunkInfo>> requested) {
        return (identity, chunks, receiver) -> {
            requested.set(List.copyOf(chunks));
            try {
                for (var chunk : chunks) {
                    {
                        var stored = source.chunks().readStoredVerified(chunk, BufferType.NATIVE);
                        receiver.accept(chunk, stored);
                    }
                }
                return CompletableFuture.completedFuture(null);
            } catch (IOException failure) {
                return CompletableFuture.failedFuture(failure);
            }
        };
    }

    private static TargetSoundResources readyRemote(RemoteModelContent remote, ManagedContainer source)
        throws IOException {
        return TargetSoundResources.prepare(() -> false, remote.representation().identity(),
            remote.representation().view().getCommon().sounds(), source.chunks());
    }

    private static VerifiedChunkAccess access(TargetSoundResources resources, RemoteModelContent remote,
        RemoteChunkFetcher fetcher, java.util.concurrent.Executor workers) throws AssetLoadException {
        var sound = remote.representation().view().getCommon().sounds().get("tone");
        return VerifiedChunkAccess.create(resources.bind(sound), remote, fetcher, workers, Runnable::run);
    }

    private static ModelContent counting(ModelContent source, java.util.Map<String, AtomicInteger> reads) {
        return new ModelContent() {
            @Override
            public com.elfmcys.ysm.model.domain.ModelRepresentation representation() {
                return source.representation();
            }

            @Override
            public ChunkDataSource chunks() {
                return new ChunkDataSource() {
                    @Override
                    public SharedBuffer readPayload(AssetContainerView.ChunkInfo chunk, BufferType bufferType)
                        throws IOException {
                        reads.computeIfAbsent(chunk.type(), ignored -> new AtomicInteger()).incrementAndGet();
                        return source.chunks().readPayload(chunk, bufferType);
                    }

                    @Override
                    public SharedBuffer readStoredVerified(AssetContainerView.ChunkInfo chunk, BufferType bufferType)
                        throws IOException {
                        return source.chunks().readStoredVerified(chunk, bufferType);
                    }
                };
            }
        };
    }

    private static int count(java.util.Map<String, AtomicInteger> reads, String type) {
        var value = reads.get(type);
        return value == null ? 0 : value.get();
    }

    private static byte[] bytes(UniBuffer source) {
        var result = new byte[source.size()];
        source.nio().get(result);
        return result;
    }

    private static CompletableFuture<VerifiedChunkAccess.Chunk> request(VerifiedChunkAccess access, int index) {
        var result = new CompletableFuture<VerifiedChunkAccess.Chunk>();
        var cancel = access.request(index,
            (chunk, failure) -> failure == null ? result.complete(chunk) : result.completeExceptionally(failure));
        result.whenComplete((ignored, failure) -> {
            if (result.isCancelled())
                cancel.run();
        });
        return result;
    }

    private static void close(AutoCloseable closeable) throws Exception {
        closeable.close();
    }

    private record Fixture(Path container, ManagedContainer content, SoundMedia sound) implements AutoCloseable {
        @Override
        public void close() {
            content.representation().close();
        }
    }
}
