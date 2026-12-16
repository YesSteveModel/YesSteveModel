package com.elfmcys.ysm.model.resource.client.remote;

import com.elfmcys.ysm.testutil.StorageFiles;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.SharedBuffer;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.client.demand.ModelResourceDemand;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.format.container.ChunkDecoding;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.schema.file.ChunkDataSource;
import com.elfmcys.ysm.format.schema.model.ModelFileConstant;
import com.elfmcys.ysm.format.schema.model.ModelFileIdentityReader;
import com.elfmcys.ysm.format.schema.model.ModelManifestLookup;
import com.elfmcys.ysm.format.schema.model.RenderTargetChunkPlan;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexEntry;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.domain.ModelRepresentation;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.model.resource.client.BakeProfile;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.render.ModelRenderTargetCache;
import com.elfmcys.ysm.model.resource.client.render.ModelRenderTargetLoader;
import com.elfmcys.ysm.model.resource.client.render.ModelRenderTargetLoader.LoadResult;
import com.elfmcys.ysm.model.resource.client.render.RenderTargetKey;
import com.elfmcys.ysm.model.resource.client.render.FlightTestLoads;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.model.session.server.state.Selection;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.util.BufferHash;
import com.elfmcys.ysm.network.forge.ClientSessionWireProbe;
import com.elfmcys.ysm.proto.mixel.manifest.asset.PBRTextureSetProto;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.elfmcys.ysm.config.ClientConfig;
import com.electronwill.nightconfig.core.CommentedConfig;
import org.junit.jupiter.params.provider.CsvSource;

class RemoteModelStoreTest {
    @TempDir
    static Path fixtureRoot;

    @TempDir
    Path temp;

    private static ModelRepresentation representation;
    private static ManagedContainer sourceContent;

    @BeforeAll
    static void createMetadataFixture() throws Exception {
        var manifest = RemoteModelStoreTest.class.getResource("/assets/ysm/builtin/misc/1_alex/ysm.json");
        var source = Path.of(Objects.requireNonNull(manifest).toURI()).getParent();
        final Path file;
        try (var vfs = new Directory(source)) {
            file = ModelParser.parse(vfs, Files.createDirectories(fixtureRoot.resolve("model")),
                DefaultAnimationFilter.keepAll());
        }
        final ModelFileIdentity identity;
        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            identity = ModelFileIdentityReader.read(channel);
        }
        sourceContent = ManagedContainer.openIndexed(new CatalogIndexEntry(identity,
            new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("fixture")), file));
        representation = sourceContent.representation();
    }

    @Test
    void durableUsageAdvancesOnlyAtDeliveryAndSurvivesAClockRollback() throws Exception {
        var paths = com.elfmcys.ysm.AssetPaths.localOnly(temp, temp.resolve("config"), temp.resolve("builtin"));
        var id = representation.containerId();
        try (var storage = com.elfmcys.ysm.model.storage.ModelStorageInfra.open(paths);
            var store = RemoteModelStore.create(storage)) {
            var clock = new java.util.concurrent.atomic.AtomicLong(100);
            store.deliveryClock(clock::get);
            var index = storage.remote().cache().remoteIndex();
            var chunk = lazyChunks().get(0);
            store.publishChunk(chunk, storedBytes(chunk));
            var content = commitMetadata(store);
            try (var metadata = content.representation()) {
                store.probeMetadata(metadata.identity()).orElseThrow().representation().close();
                assertTrue(content.chunks().readStoredVerified(chunk, BufferType.ARRAY).size() > 0);
                storage.tick(TimeUnit.SECONDS.toNanos(1));
                assertEquals(com.elfmcys.ysm.natives.storage.StorageResult.Outcome.MISSING,
                    index.execute((db, token) -> db.readUsage(id, token)).outcome());
                var scheduler = new ClientResourceScheduler(2);
                ClientConfig.init().setConfig(CommentedConfig.inMemory());
                try (var cache = new ModelRenderTargetCache(scheduler)) {
                    var selected = selection();
                    var request = new ResourceRequest(content.modelId(), selected.targetId(), selected.texture(),
                        new BakeProfile("test"));
                    var key =
                        new RenderTargetKey(request.targetId(), request.requestedTexture(), request.bakeProfile());
                    ModelRenderTargetCache.CurrentLookup current = (identity, target, use) -> true;
                    var owner = new Object();
                    var cancelled = cache.getOrStart(request, content, key,
                        (work, done) -> done.accept(FlightTestLoads.candidate(content), null), current, owner,
                        WorkPriority.BACKGROUND);
                    cancelled.close();
                    var invalid = cache.getOrStart(request, content, key,
                        (work, done) -> done.accept(null, AssetLoadException.content("Invalid model")), current, owner,
                        WorkPriority.BACKGROUND);
                    cache.tick();
                    assertInstanceOf(AcquireResult.Failed.class, invalid.poll());
                    invalid.close();
                    try (var lease = cache.getOrStart(request, content, key,
                        (work, done) -> done.accept(FlightTestLoads.candidate(content), null), current, owner,
                        WorkPriority.BACKGROUND)) {
                        cache.tick();
                        assertTrue(cache.hasReady(request, content, key, current));
                        assertFalse(cache.hasReady(request, content, key, (identity, target, use) -> false));
                        storage.tick(TimeUnit.SECONDS.toNanos(2));
                        assertEquals(com.elfmcys.ysm.natives.storage.StorageResult.Outcome.MISSING,
                            index.execute((db, token) -> db.readUsage(id, token)).outcome());
                        assertInstanceOf(AcquireResult.Ready.class, lease.poll());
                        lease.recordDelivery();
                        storage.tick(TimeUnit.SECONDS.toNanos(3));
                        assertEquals(List.of(100L), index.execute((db, token) -> db.readUsage(id, token)).rows());
                        clock.set(150);
                        try (var reuse = cache.findReady(request, content, key, current).orElseThrow()) {
                            assertInstanceOf(AcquireResult.Ready.class, reuse.poll());
                            reuse.recordDelivery();
                        }
                        storage.tick(TimeUnit.SECONDS.toNanos(4));
                        assertEquals(List.of(150L), index.execute((db, token) -> db.readUsage(id, token)).rows());
                        clock.set(60);
                        try (var reuse = cache.findReady(request, content, key, current).orElseThrow()) {
                            assertInstanceOf(AcquireResult.Ready.class, reuse.poll());
                            reuse.recordDelivery();
                        }
                        storage.tick(TimeUnit.SECONDS.toNanos(5));
                    }
                } finally {
                    scheduler.shutdown();
                    scheduler.awaitTermination();
                }
            }
        }
        try (var reopened = com.elfmcys.ysm.model.storage.ModelStorageInfra.open(paths)) {
            assertEquals(List.of(150L),
                reopened.remote().cache().remoteIndex().execute((db, token) -> db.readUsage(id, token)).rows());
        }
    }

    @ParameterizedTest
    @CsvSource({"COMPLETE,false", "MISSING,false", "OTHER_SIZE,false", "DAMAGED,false", "COMPLETE,true",
        "OTHER_ENCODING,true", "OTHER_SIZE,true", "DAMAGED,true"})
    void offlineDiskProbeUsesLiveOnlineInterests(ProbeCacheState cacheState, boolean withdrawOnline) throws Exception {
        ClientConfig.init().setConfig(CommentedConfig.inMemory());
        var scheduler = new ClientResourceScheduler(2);
        var queue = new java.util.ArrayDeque<Runnable>();
        var allOnDisk = cacheState == ProbeCacheState.COMPLETE;
        try (var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp));
            var cache = new ModelRenderTargetCache(scheduler); var wire = new ClientSessionWireProbe();
            var transfer = wire.openChunkLink()) {
            var remote = commitMetadata(store);
            try (var metadata = remote.representation()) {
                var selected = selection();
                var chunks = RenderTargetChunkPlan.chunks(metadata.view(), selected.targetId(), selected.texture());
                var affected = chunks.stream().filter(ChunkDecoding::isZstd).findFirst().orElseThrow();
                for (var chunk : chunks) {
                    if (!chunk.equals(affected) || allOnDisk || cacheState == ProbeCacheState.DAMAGED) {
                        store.publishChunk(chunk, storedBytes(chunk));
                    } else if (cacheState == ProbeCacheState.OTHER_SIZE) {
                        var alternate = RemoteChunkRepresentationTest.withSkippableFrame(chunk, storedBytes(chunk));
                        store.publishChunk(alternate.chunk(), alternate.stored());
                    } else if (cacheState == ProbeCacheState.OTHER_ENCODING) {
                        var decoded = sourceContent.chunks().readPayloadBytes(chunk);
                        var alternate = new AssetContainerView.ChunkInfo(chunk.type(), "", 0, decoded.length, 0, 0, 0,
                            0, chunk.hash());
                        store.publishChunk(alternate, decoded);
                    }
                }
                var affectedRead = chunks.indexOf(affected) + 1;
                awaitWrites(store);
                if (cacheState == ProbeCacheState.DAMAGED)
                    Files.write(fixtureChunkPath(store, affected), new byte[] {1});
                var request = new ResourceRequest(remote.modelId(), selected.targetId(), selected.texture(),
                    new BakeProfile("test"));
                var key = new RenderTargetKey(request.targetId(), request.requestedTexture(), request.bakeProfile());
                var builds = new AtomicInteger();
                var context = new java.util.concurrent.atomic.AtomicReference<ModelRenderTargetCache.FlightWork>();
                ModelRenderTargetCache.CurrentLookup current = (identity, target, use) -> true;
                var owner = new Object();
                var probePaused = new CountDownLatch(1);
                var resume = new CompletableFuture<Void>();
                var probeChecks = new AtomicInteger();
                var declared = selected.declaredTexture();
                var offline = cache.getOrStartOffline(request, remote, key, (work, done) -> {
                    context.set(work);
                    work.onCancel(remote.prepareTarget(() -> {
                        if (probeChecks.incrementAndGet() == affectedRead) {
                            probePaused.countDown();
                            resume.orTimeout(10, TimeUnit.SECONDS).join();
                        }
                        return work.cancelled().getAsBoolean();
                    }, selected.targetId(), declared, () -> transfer, work, queue::add, (prepared, error) -> {
                        if (error != null)
                            done.accept(null, error);
                        else if (prepared == null)
                            done.accept(LoadResult.Missing.INSTANCE, null);
                        else {
                            verifyChunks(prepared, chunks);
                            builds.incrementAndGet();
                            done.accept(FlightTestLoads.candidate(prepared), null);
                        }
                    }));
                }, current, owner, WorkPriority.BACKGROUND);
                assertEquals(1, queue.size());
                var probing = CompletableFuture.runAsync(queue.remove());
                assertTrue(probePaused.await(5, TimeUnit.SECONDS));
                var online = cache.getOrStart(request, remote, key, (work, done) -> {
                    throw new AssertionError("Promotion started a second producer");
                }, current, owner, WorkPriority.LOCAL_PLAYER);
                assertEquals(WorkPriority.LOCAL_PLAYER, context.get().dispatch().priority());
                if (withdrawOnline && allOnDisk)
                    online.close();
                resume.complete(null);
                probing.get(5, TimeUnit.SECONDS);
                transfer.tick();
                if (!allOnDisk) {
                    var transferId = wire.expectOrdinaryChunkRequest(metadata.identity(), affected);
                    if (withdrawOnline) {
                        online.close();
                        wire.expectTransferCancel(transferId);
                    } else {
                        transfer.reply(transferId, affected.type(), storedBytes(affected));
                        queue.remove().run();
                    }
                }
                wire.noOutbound();
                cache.tick();
                if (!allOnDisk && withdrawOnline) {
                    if (cacheState == ProbeCacheState.DAMAGED) {
                        var failed = assertInstanceOf(AcquireResult.Failed.class, offline.poll());
                        var failure = assertInstanceOf(AssetLoadException.class, failed.failure().cause());
                        assertEquals(AssetLoadException.Reason.CONTENT, failure.reason());
                    } else {
                        assertInstanceOf(AcquireResult.Missing.class, offline.poll());
                    }
                    assertEquals(0, builds.get());
                } else {
                    assertInstanceOf(AcquireResult.Ready.class, offline.poll());
                    assertEquals(1, builds.get());
                }
                assertTrue(queue.isEmpty());
                online.close();
                offline.close();
            }
        } finally {
            scheduler.shutdown();
            scheduler.awaitTermination();
        }
    }

    private enum ProbeCacheState {
        COMPLETE, MISSING, OTHER_ENCODING, OTHER_SIZE, DAMAGED
    }

    @Test
    void promotionStartsRepairBeforeTheCorruptDiskProbeIsPublished() throws Exception {
        ClientConfig.init().setConfig(CommentedConfig.inMemory());
        var scheduler = new ClientResourceScheduler(2);
        var queue = new ArrayDeque<Runnable>();
        try (var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp));
            var cache = new ModelRenderTargetCache(scheduler); var wire = new ClientSessionWireProbe();
            var transfer = wire.openChunkLink()) {
            var remote = commitMetadata(store);
            try (var metadata = remote.representation()) {
                var selected = selection();
                var chunks = RenderTargetChunkPlan.chunks(metadata.view(), selected.targetId(), selected.texture());
                var damaged = chunks.stream().filter(ChunkDecoding::isZstd).findFirst().orElseThrow();
                for (var chunk : chunks)
                    store.publishChunk(chunk, storedBytes(chunk));
                awaitWrites(store);
                Files.write(fixtureChunkPath(store, damaged), new byte[] {1});

                var request = new ResourceRequest(remote.modelId(), selected.targetId(), selected.texture(),
                    new BakeProfile("test"), com.elfmcys.ysm.expression.host.ExpressionBinding.standalone(),
                    ModelResourcePurpose.GUI);
                var key = new RenderTargetKey(request.targetId(), selected.texture(), request.bakeProfile(),
                    request.expressionBinding(), request.purpose(), request.modelId().role());
                ModelRenderTargetCache.CurrentLookup current = (identity, target, use) -> true;
                var owner = new Object();
                ModelRenderTargetCache.Loader loader =
                    (work, done) -> work.onCancel(remote.prepareTarget(work.cancelled(), selected.targetId(),
                        selected.declaredTexture(), () -> transfer, work, queue::add, (prepared, error) -> {
                            if (error != null)
                                done.accept(ModelRenderTargetLoader.failure(error), null);
                            else if (prepared == null)
                                done.accept(LoadResult.Missing.INSTANCE, null);
                            else {
                                verifyChunks(prepared, chunks);
                                done.accept(FlightTestLoads.candidate(prepared), null);
                            }
                        }));
                var access = new ModelResourceDemand.Access() {
                    public boolean permitsAcquisition(ResourceRequest use) {
                        return true;
                    }

                    public Optional<ResourceLease> findReady(ResourceRequest use) {
                        return cache.findReady(use, remote, key, current);
                    }

                    public ResourceLease getOrStartOffline(ResourceRequest use, WorkPriority priority) {
                        return cache.getOrStartOffline(use, remote, key, loader, current, owner, priority);
                    }

                    public ResourceLease getOrStart(ResourceRequest use, WorkPriority priority) {
                        return cache.getOrStart(use, remote, key, loader, current, owner, priority);
                    }
                };
                try (var demand = new ModelResourceDemand(access, request);
                    var observer = access.getOrStartOffline(request, WorkPriority.BACKGROUND)) {
                    assertNull(demand.advance(ModelResourceDemand.Mode.OFFLINE));
                    queue.remove().run();
                    assertInstanceOf(AcquireResult.Pending.class, observer.poll());
                    assertNull(demand.advance(ModelResourceDemand.Mode.ONLINE));
                    var offline = assertInstanceOf(AcquireResult.Failed.class, observer.poll());
                    assertTrue(offline.failure().offlineCorruption());
                    assertEquals(1, queue.size());
                    wire.noOutbound();
                    queue.remove().run();
                    transfer.tick();
                    var transferId = wire.expectOrdinaryChunkRequest(metadata.identity(), damaged);
                    transfer.reply(transferId, damaged.type(), storedBytes(damaged));
                    queue.remove().run();
                    cache.tick();
                    try (var ready = demand.advance(ModelResourceDemand.Mode.ONLINE)) {
                        assertNotNull(ready);
                        assertInstanceOf(AcquireResult.Ready.class, ready.poll());
                    }
                    awaitWrites(store);
                    verifyChunks(remote, chunks);
                    assertTrue(queue.isEmpty());
                    wire.noOutbound();
                }
            }
        } finally {
            scheduler.shutdown();
            scheduler.awaitTermination();
        }
    }

    @Test
    void warmedTargetsNeedNoTransferWhileTheOtherStoredSizeIsPending() throws Exception {
        var selected = selection();
        var originalChunks =
            RenderTargetChunkPlan.chunks(representation.view(), selected.targetId(), selected.texture());
        var firstChunk = originalChunks.stream().filter(ChunkDecoding::isZstd).findFirst().orElseThrow();
        var firstBytes = storedBytes(firstChunk);
        var logical = sourceContent.chunks().readPayloadBytes(firstChunk);
        var alternate = RemoteChunkRepresentationTest.withSkippableFrame(firstChunk, firstBytes);
        var secondModel = RemoteChunkModelFixture.write(sourceContent, temp.resolve("other-size.ysgp"),
            RemoteChunkModelFixture.rename(sourceContent.modelFile().getManifest(), "cache/other-size"),
            Map.of(firstChunk.type(),
                new RemoteChunkModelFixture.StoredChunk(alternate.chunk(), ArrayBuffer.borrow(alternate.stored()))));
        try (var secondRepresentation = secondModel.representation();
            var store = new RemoteModelStore(temp.resolve("cache")); var wire = new ClientSessionWireProbe();
            var link = wire.openChunkLink()) {
            assertNotEquals(representation.identity().modelId(), secondRepresentation.identity().modelId());
            assertNotEquals(representation.containerId(), secondRepresentation.containerId());
            var first = commitMetadata(store);
            var second = store.commitMetadataPrefix(secondRepresentation.identity(),
                secondRepresentation.metadataPrefix().orElseThrow());
            try (var firstMetadata = first.representation(); var secondMetadata = second.representation()) {
                var secondChunk =
                    RenderTargetChunkPlan.chunks(secondMetadata.view(), selected.targetId(), selected.texture())
                        .stream().filter(chunk -> chunk.type().equals(firstChunk.type())).findFirst().orElseThrow();
                assertEquals(alternate.stored().length, secondChunk.size());
                assertEquals(firstChunk.encoding(), secondChunk.encoding());
                assertEquals(firstChunk.decodeSize(), secondChunk.decodeSize());
                assertArrayEquals(firstChunk.hash(), secondChunk.hash());
                for (var chunk : originalChunks)
                    store.publishChunk(chunk, storedBytes(chunk));
                awaitWrites(store);
                var work = store.storageBinding().region().cache().derivedWork();
                var release = new CountDownLatch(1);
                try {
                    assertNotNull(work.submit(gate -> {
                        try {
                            assertTrue(release.await(10, TimeUnit.SECONDS));
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IOException(interrupted);
                        }
                        gate.commit(() -> {
                        });
                    }));
                    store.publishChunk(secondChunk, alternate.stored());
                    assertTrue(store.indexed(firstChunk));
                    assertFalse(store.indexed(secondChunk));
                    for (var fetcher : Arrays.asList(null, link)) {
                        var preparedA = loadTarget(first, () -> false, selected.targetId(), selected.texture(), fetcher,
                            Runnable::run, ModelContent::chunks).get(2, TimeUnit.SECONDS);
                        var preparedB = loadTarget(second, () -> false, selected.targetId(), selected.texture(),
                            fetcher, Runnable::run, ModelContent::chunks).get(2, TimeUnit.SECONDS);
                        assertArrayEquals(firstBytes, preparedA.readStoredVerifiedBytes(firstChunk));
                        assertArrayEquals(alternate.stored(), preparedB.readStoredVerifiedBytes(secondChunk));
                        assertArrayEquals(logical, preparedA.readPayloadBytes(firstChunk));
                        assertArrayEquals(logical, preparedB.readPayloadBytes(secondChunk));
                        link.tick();
                        wire.noOutbound();
                    }
                } finally {
                    release.countDown();
                }
                awaitWrites(store);
            }
        }
    }

    @Test
    void replacingTheRootBeforeTheFirstWriteCannotRepinTheWriter() throws Exception {
        var root = temp.resolve("remote");
        var retired = temp.resolve("retired");
        var valid = new byte[] {4, 5, 6};
        try (var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(root))) {
            org.junit.jupiter.api.Assumptions.assumeTrue(
                Files.readAttributes(root, java.nio.file.attribute.BasicFileAttributes.class).fileKey() != null,
                "Same-path replacement requires a directory file key");
            Files.writeString(root.resolve("original"), "owned root");
            Files.move(root, retired);
            Files.createDirectory(root);
            Files.writeString(root.resolve("replacement"), "new root");

            store.publishChunk(chunk(valid), valid);
            awaitWrites(store);
            assertEquals(1, store.storageBinding().region().cache().derivedWork().snapshot().failed());
            assertEquals("owned root", Files.readString(retired.resolve("original")));
            assertEquals("new root", Files.readString(root.resolve("replacement")));
            try (var files = Files.list(root)) {
                assertEquals(List.of("replacement"), files.map(path -> path.getFileName().toString()).toList());
            }
        }
    }

    @Test
    void corruptCachedContentIsAMissWithoutDeletionOrNetwork() throws Exception {
        var valid = new byte[] {1, 2, 3};
        var chunk = chunk(valid);
        var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp));
        var path = fixtureChunkPath(store, chunk);
        Files.createDirectories(path.getParent());
        Files.write(path, new byte[] {9, 9, 9});

        var source = store.chunkSource();
        var failure = assertThrows(AssetLoadException.class, () -> source.readStoredVerified(chunk, BufferType.ARRAY));

        assertEquals(AssetLoadException.Reason.CONTENT, failure.reason());
        assertArrayEquals(new byte[] {9, 9, 9}, Files.readAllBytes(path));
    }

    @Test
    void staleBadReadCannotDeleteANewerValidObject() throws Exception {
        var valid = new byte[] {1, 2, 3};
        var corrupt = new byte[] {9, 9, 9};
        var chunk = chunk(valid);
        var replaced = new AtomicBoolean();
        try (var writer = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp));
            var reader = com.elfmcys.ysm.testutil.DerivedStorageTestScope
                .track(new RemoteModelStore(temp, AtomicSharedCache.AtomicReplacement::run, ignored -> {
                    if (replaced.compareAndSet(false, true)) {
                        writer.publishChunk(chunk, valid);
                        awaitWrites(writer);
                    }
                }))) {
            var path = fixtureChunkPath(reader, chunk);
            Files.createDirectories(path.getParent());
            Files.write(path, corrupt);

            var failure = assertThrows(AssetLoadException.class,
                () -> reader.chunkSource().readStoredVerified(chunk, BufferType.ARRAY));

            assertEquals(AssetLoadException.Reason.CONTENT, failure.reason());
            assertArrayEquals(corrupt, Files.readAllBytes(path));
            assertArrayEquals(valid, Files.readAllBytes(fixtureChunkPath(writer, chunk)));
            {
                var stored = writer.chunkSource().readStoredVerified(chunk, BufferType.ARRAY);
                assertArrayEquals(valid, bytes(stored));
            }
        }
    }

    @Test
    void atomicPublishFailureKeepsThePreviousObjectAndCleansItsTemporary() throws Exception {
        var valid = new byte[] {4, 5, 6};
        var previous = new byte[] {9, 8, 7};
        var chunk = chunk(valid);
        try (var store =
            com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp, replacement -> {
                throw new IOException("injected atomic move failure");
            }, ignored -> {
            }))) {
            var path = fixtureChunkPath(store, chunk);
            Files.createDirectories(path.getParent());
            Files.write(path, previous);

            store.publishChunk(chunk, valid);
            awaitWrites(store);
            assertEquals(1, store.storageBinding().region().cache().derivedWork().snapshot().failed());

            assertArrayEquals(previous, Files.readAllBytes(path));
            try (var files = Files.list(path.getParent())) {
                assertTrue(files.noneMatch(
                    candidate -> candidate.getFileName().toString().startsWith(path.getFileName() + ".tmp-")));
            }
        }
    }

    @Test
    void twoQualifiedWritersLeaveAValidExactObject() throws Exception {
        var valid = new byte[] {7, 8, 9};
        var chunk = chunk(valid);
        try (var firstStore = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp));
            var secondStore = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp))) {
            firstStore.publishChunk(chunk, valid);
            secondStore.publishChunk(chunk, valid);
            awaitWrites(firstStore);
            awaitWrites(secondStore);

            {
                var stored = firstStore.chunkSource().readStoredVerified(chunk, BufferType.ARRAY);
                assertArrayEquals(valid, bytes(stored));
            }
        }
    }

    @Test
    void remoteCacheKeepsFullIdentityInSqlite() throws Exception {
        try (var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp))) {
            var first = fixtureMetadataPath(store, new ModelFileIdentity(ModelId.parse("owner/model@1.0.0"), hash(42)));
            var second =
                fixtureMetadataPath(store, new ModelFileIdentity(ModelId.parse("owner/model@2.0.0"), hash(42)));
            assertNotEquals(first, second);
            assertTrue(Files.isRegularFile(store.root().resolve("f").resolve(StorageFiles.REMOTE)));
        }
    }

    @Test
    void remoteDescriptorFieldsCannotSelectAPathOutsideTheOwnerRoot() throws Exception {
        var modelId = ModelId.fromHash(hash(1));
        var identity = new ModelFileIdentity(modelId, hash(2));
        try (var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp))) {
            assertEquals(temp.toRealPath(), store.root());
            assertTrue(fixtureMetadataPath(store, identity).startsWith(store.root()));

            var direct = fixtureChunkPath(store, new AssetContainerView.ChunkInfo("test", "../../outside/native.dll", 0,
                1, 0, 0, 0, 0, hash(3).bytes()));
            assertTrue(direct.startsWith(store.root()));
            assertTrue(direct.getFileName().toString().matches("[0-9a-f]{16}"));
            assertFalse(direct.getFileName().toString().contains("native"));

            var compressed = fixtureChunkPath(store,
                new AssetContainerView.ChunkInfo("test", "zstd", 0, 1, 0, 0, 0, 0, hash(3).bytes()));
            assertTrue(compressed.startsWith(store.root()));
            assertTrue(compressed.getFileName().toString().matches("[0-9a-f]{16}"));
            assertNotEquals(direct, compressed);
        }
    }

    @Test
    void remoteCacheSymlinkCannotEscapeItsOwnerRoot() throws Exception {
        var cache = temp.resolve("cache");
        var outside = Files.createDirectories(temp.resolve("outside"));
        var valid = new byte[] {1, 2, 3};
        var chunk = chunk(valid);
        try (var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(cache))) {
            var target = fixtureChunkPath(store, chunk);
            Files.move(target.getParent(), store.root().resolve("f/retired-r"));
            Files.createSymbolicLink(target.getParent(), outside);
            Files.write(outside.resolve(target.getFileName()), valid);

            assertThrows(AssetLoadException.class, () -> {
                {
                    var ignored = store.chunkSource().readStoredVerified(chunk, BufferType.ARRAY);
                    // A physical path outside the cache root must never become a cache hit.
                }
            });
        }
    }

    @Test
    void escapingCachePathCannotInvalidateOrPublishOutsideItsOwnerRoot() throws Exception {
        var cache = temp.resolve("cache-write");
        var outside = Files.createDirectories(temp.resolve("outside-write"));
        var valid = new byte[] {4, 5, 6};
        var corrupt = new byte[] {9, 9, 9};
        var chunk = chunk(valid);
        var outsideFile = outside.resolve(new Hash256(chunk.hash()) + ".bin");
        try (var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(cache))) {
            var target = fixtureChunkPath(store, chunk);
            Files.move(target.getParent(), store.root().resolve("f/retired-r"));
            Files.createSymbolicLink(target.getParent(), outside);
            Files.write(outsideFile, corrupt);

            assertThrows(AssetLoadException.class,
                () -> store.chunkSource().readStoredVerified(chunk, BufferType.ARRAY));
            assertArrayEquals(corrupt, Files.readAllBytes(outsideFile));

            store.publishChunk(chunk, valid);
            awaitWrites(store);
            assertEquals(1, store.storageBinding().region().cache().derivedWork().snapshot().failed());
            assertArrayEquals(corrupt, Files.readAllBytes(outsideFile));
        }
    }

    @Test
    void accessFailureIsNotRetriedInternally() throws Exception {
        var valid = new byte[] {4, 5, 6};
        var chunk = chunk(valid);
        var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp));
        var source = store.chunkSource();

        var failure = assertThrows(AssetLoadException.class, () -> source.readStoredVerified(chunk, BufferType.ARRAY));

        assertEquals(AssetLoadException.Reason.ACCESS, failure.reason());
        assertFalse(Files.exists(fixtureChunkPath(store, chunk)));
    }

    @Test
    void metadataProbeRequiresTheExactSingleFileAndIgnoresTheOldLayout() throws Exception {
        var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp));
        var identity = representation.identity();
        var metadata = fixtureMetadataPath(store, identity);
        Files.createDirectories(metadata.getParent());
        Files.write(metadata.getParent().resolve("preamble.bin"), preamble());
        Files.write(metadata.getParent().resolve("manifest.bin"), manifest());
        Files.write(metadata.getParent().resolve("ready"), new byte[] {1});
        assertTrue(store.probeMetadata(identity).isEmpty(), "the old pair and marker must not be a cache hit");

        Files.write(metadata, metadataPrefix());
        assertTrue(store.probeMetadata(identity).isPresent());
        Files.delete(metadata);
        assertTrue(store.probeMetadata(identity).isEmpty());
    }

    @Test
    void prefixCommitPublishesOneFileWithoutAMarker() throws Exception {
        var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp));
        var identity = representation.identity();
        store.commitMetadataPrefix(identity, ArrayBuffer.borrow(metadataPrefix()));

        assertTrue(Files.exists(fixtureMetadataPath(store, identity)));
        assertFalse(Files.exists(fixtureMetadataPath(store, identity).getParent().resolve("ready")));
        assertFalse(Files.exists(fixtureMetadataPath(store, identity).getParent().resolve("preamble.bin")));
        assertFalse(Files.exists(fixtureMetadataPath(store, identity).getParent().resolve("manifest.bin")));
        var cached = store.probeMetadata(identity).orElseThrow();
        {
            var encoded = cached.representation().metadataPrefix().orElseThrow();
            try (var prefix = encoded.copyArray()) {
                assertArrayEquals(metadataPrefix(),
                    Arrays.copyOfRange(prefix.array(), prefix.arrayOffset(), prefix.arrayOffset() + prefix.size()));

            }
        }
    }

    @Test
    void corruptSingleFileBecomesAMissWithoutFetching() throws Exception {
        var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp));
        var identity = representation.identity();
        Files.createDirectories(fixtureMetadataPath(store, identity).getParent());
        Files.write(fixtureMetadataPath(store, identity), new byte[] {1, 2, 3});

        assertTrue(store.probeMetadata(identity).isEmpty());
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(fixtureMetadataPath(store, identity)));
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "ysm.cacheReadProbe", matches = "true")
    void metadataAndLaterChunkFailuresKeepTheirPhaseBoundaries() throws Exception {
        try (var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp))) {
            var remote = commitMetadata(store);
            var identity = remote.representation().identity();
            var chunk = lazyChunks().get(0);
            store.publishChunk(chunk, storedBytes(chunk));
            awaitWrites(store);
            var metadata = fixtureMetadataPath(store, identity);
            var payload = fixtureChunkPath(store, chunk);
            for (var target : List.of(metadata, payload)) {
                for (var failure : List.of("missing", "access", "io", "interrupted", "closed", "close", "cancelled",
                    "oom", "defect")) {
                    com.elfmcys.ysm.testutil.CacheReadFaults.set(target, failure);
                    org.junit.jupiter.api.function.Executable read =
                        target.equals(metadata) ? () -> store.probeMetadata(identity)
                            : () -> remote.chunks().readStoredVerified(chunk, BufferType.ARRAY);
                    try {
                        switch (failure) {
                            case "missing", "access", "io" -> {
                                if (target.equals(metadata))
                                    assertTrue(store.probeMetadata(identity).isEmpty());
                                else
                                    assertThrows(IOException.class, read);
                            }
                            case "cancelled" -> assertThrows(CancellationException.class, read);
                            case "oom" -> assertThrows(OutOfMemoryError.class, read);
                            case "defect" -> assertThrows(IllegalStateException.class, read);
                            default -> assertThrows(IOException.class, read);
                        }
                        assertEquals(identity, remote.representation().identity());
                    } finally {
                        com.elfmcys.ysm.testutil.CacheReadFaults.set(target, null);
                    }
                }
            }
            assertArrayEquals(storedBytes(chunk), bytes(remote.chunks().readStoredVerified(chunk, BufferType.ARRAY)));
        }
    }

    @Test
    void truncatedOrTrailingMetadataPrefixBecomesAMiss() throws Exception {
        var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp));
        var identity = representation.identity();
        var path = fixtureMetadataPath(store, identity);
        Files.createDirectories(path.getParent());
        var valid = metadataPrefix();

        Files.write(path, Arrays.copyOf(valid, valid.length - 1));
        assertTrue(store.probeMetadata(identity).isEmpty());
        Files.write(path, Arrays.copyOf(valid, valid.length + 1));
        assertTrue(store.probeMetadata(identity).isEmpty());
        assertArrayEquals(Arrays.copyOf(valid, valid.length + 1), Files.readAllBytes(path));
    }

    @Test
    void invalidReplacementDoesNotOverwriteThePreviousPrefix() throws Exception {
        var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp));
        var identity = representation.identity();
        var expected = metadataPrefix();
        store.commitMetadataPrefix(identity, ArrayBuffer.borrow(expected));
        var invalid = ArrayBuffer.borrow(new byte[] {1, 2, 3});
        assertThrows(AssetLoadException.class, () -> store.commitMetadataPrefix(identity, invalid));
        assertArrayEquals(expected, Files.readAllBytes(fixtureMetadataPath(store, identity)));
    }

    @Test
    void offlineProbeRetainsOnlyTheSelectedTargetBytesAcrossLaterDiskLoss() throws Exception {
        try (var store = new RemoteModelStore(temp)) {
            var remote = commitMetadata(store);
            var selected = selection();
            var required = RenderTargetChunkPlan.chunks(representation.view(), selected.targetId(), selected.texture());
            assertTrue(lazyChunks().size() > required.size());
            for (var chunk : required)
                store.publishChunk(chunk, storedBytes(chunk));
            awaitWrites(store);
            var cached = remote.probeTarget(selected.targetId(), selected.declaredTexture(), () -> false, false);
            assertTrue(cached.missing().isEmpty());
            var prepared = cached.prepared();
            for (var chunk : required)
                Files.delete(fixtureChunkPath(store, chunk));
            verifyChunks(prepared, required);
            var target = representation.view().requireRenderTarget(selected.targetId());
            assertArrayEquals(
                com.elfmcys.ysm.util.ProtoUtil
                    .serializeToArray(target.readDefinition(() -> false, sourceContent.chunks())),
                com.elfmcys.ysm.util.ProtoUtil.serializeToArray(target.readDefinition(() -> false, prepared.chunks())));
            try (var image = target.textureSources(() -> false, prepared.chunks(), selected.texture()).uv().open()) {
                assertTrue(image.width() > 0);
            }
        }
    }

    @Test
    void selectedTargetBorrowsTheValidatedRepresentationForDecodeAndStoredReads() throws Exception {
        var selected = selection();
        var required = RenderTargetChunkPlan.chunks(representation.view(), selected.targetId(), selected.texture());
        var encoded = new java.util.HashMap<String, byte[]>();
        var decoded = new java.util.HashMap<String, byte[]>();
        for (var chunk : required) {
            encoded.put(chunk.type(), storedBytes(chunk));
            decoded.put(chunk.type(), bytes(sourceContent.chunks().readPayload(chunk, BufferType.ARRAY)));
        }
        int compressed = (int)required.stream().filter(com.elfmcys.ysm.format.container.ChunkDecoding::isZstd).count();
        assertTrue(compressed > 0);
        RemoteChunkFetcher transfer = (identity, chunks, receiver) -> {
            try {
                for (var chunk : chunks)
                    receiver.accept(chunk, ArrayBuffer.borrow(encoded.get(chunk.type())));
                return CompletableFuture.completedFuture(null);
            } catch (IOException error) {
                return CompletableFuture.failedFuture(error);
            }
        };
        try (var store = new RemoteModelStore(temp)) {
            var remote = commitMetadata(store);
            exerciseVerifiedTarget(compressed, remote, selected, required, encoded, decoded, transfer);
            awaitWrites(store);
            assertTrue(required.size() > 1);
            assertEquals(1, store.storageBinding().region().cache().derivedWork().snapshot().succeeded());
            try (var trace = new TraceTestScope(); var ignored = StorageTrace.batch(trace.client().context())) {
                trace.client().set(TraceCategory.STORAGE, true);
                exerciseVerifiedTarget(compressed, remote, selected, required, encoded, decoded, null);
                trace.flush();
                assertEquals(1, trace.count(Level.INFO, "db-found"));
            }
        }
    }

    private static void exerciseVerifiedTarget(int compressed, RemoteModelContent remote, Selection selected,
        List<AssetContainerView.ChunkInfo> required, Map<String, byte[]> encoded, Map<String, byte[]> decoded,
        RemoteChunkFetcher fetcher) {
        var loaded = loadTarget(remote, () -> false, selected.targetId(), selected.texture(), fetcher, Runnable::run,
            prepared -> {
                try {
                    var target = prepared.modelFile().requireRenderTarget(selected.targetId());
                    target.readDefinition(() -> false, prepared.chunks());
                    try (var image =
                        target.textureSources(() -> false, prepared.chunks(), selected.texture()).uv().open()) {
                        assertTrue(image.width() > 0);
                    }
                    for (var chunk : required) {
                        assertArrayEquals(encoded.get(chunk.type()),
                            bytes(prepared.chunks().readStoredVerified(chunk, BufferType.ARRAY)));
                        assertArrayEquals(decoded.get(chunk.type()),
                            bytes(prepared.chunks().readPayload(chunk, BufferType.ARRAY)));
                    }
                } catch (IOException error) {
                    throw new CompletionException(error);
                }
                return true;
            });
        verifyTargetResult(loaded);
    }

    private static void verifyTargetResult(CompletableFuture<Boolean> loaded) {
        assertTrue(loaded.join());
    }

    @Test
    void requiredChunkAbsenceIsDistinctFromReadFailureCorruptionCancellationAndMemoryFailure() throws Exception {
        var fail = new AtomicBoolean();
        var oom = new OutOfMemoryError("Injected read failure");
        try (var store = new RemoteModelStore(temp, AtomicSharedCache.AtomicReplacement::run, ignored -> {
            if (fail.get())
                throw oom;
        })) {
            var deliveries = new AtomicInteger();
            store.storageBinding().region().usageObserver((cid, utc) -> deliveries.incrementAndGet());
            var remote = commitMetadata(store);
            var selected = selection();
            var declared = selected.declaredTexture();
            var initial = remote.probeTarget(selected.targetId(), declared, () -> false, false);
            var victim = initial.missing().get(0);
            for (var chunk : initial.missing())
                store.publishChunk(chunk, storedBytes(chunk));
            awaitWrites(store);
            var path = fixtureChunkPath(store, victim);
            assertThrows(CancellationException.class,
                () -> remote.probeTarget(selected.targetId(), declared, () -> true, false));
            fail.set(true);
            assertSame(oom, assertThrows(OutOfMemoryError.class,
                () -> remote.probeTarget(selected.targetId(), declared, () -> false, false)));
            fail.set(false);
            Files.write(path, new byte[] {1, 2, 3});
            var invalid = assertThrows(AssetLoadException.class,
                () -> remote.probeTarget(selected.targetId(), declared, () -> false, false));
            assertEquals(AssetLoadException.Reason.CONTENT, invalid.reason());
            assertTrue(remote.probeTarget(selected.targetId(), declared, () -> false, true).missing().contains(victim));
            Files.delete(path);
            assertThrows(IOException.class,
                () -> remote.probeTarget(selected.targetId(), declared, () -> false, false));
            assertEquals(0, deliveries.get());
        }
    }

    @Test
    void networkWaitReleasesWorkersAndPromotedContinuationUsesLocalWorker() throws Exception {
        var scheduler = new ClientResourceScheduler(2);
        var backgroundRelease = new CountDownLatch(1);
        var backgroundEntered = new CountDownLatch(1);
        var persistedOn = new AtomicReference<Thread>();
        try (var store =
            com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp, replacement -> {
                persistedOn.set(Thread.currentThread());
                replacement.run();
            }, ignored -> {
            }))) {
            var remote = commitMetadata(store);
            persistedOn.set(null);
            var transfer = new PendingTransfer();
            var dispatch = scheduler.dispatch(WorkPriority.BACKGROUND);
            var loadedOn = new AtomicReference<Thread>();
            var selected = selection();
            var loading = loadTarget(remote, () -> false, selected.targetId(), selected.texture(), transfer, dispatch,
                prepared -> {
                    loadedOn.set(Thread.currentThread());
                    verifyChunks(prepared, transfer.input.join().chunks());
                    return true;
                });
            var input = transfer.input.get(5, TimeUnit.SECONDS);

            dispatch.promoteLocalPlayer();
            var unrelated = new CompletableFuture<Thread>();
            scheduler.dispatch(WorkPriority.LOCAL_PLAYER).execute(() -> unrelated.complete(Thread.currentThread()));
            var localWorker = unrelated.get(5, TimeUnit.SECONDS);
            assertEquals(Thread.NORM_PRIORITY, localWorker.getPriority());
            assertFalse(loading.isDone());
            scheduler.backgroundExecutor().execute(() -> {
                backgroundEntered.countDown();
                try {
                    backgroundRelease.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            });
            assertTrue(backgroundEntered.await(5, TimeUnit.SECONDS));

            input.receive(new CopyOnWriteArrayList<>());
            transfer.finished.complete(null);

            assertTrue(loading.get(5, TimeUnit.SECONDS));
            awaitWrites(store);
            assertNotEquals(localWorker, persistedOn.get());
            assertSame(localWorker, loadedOn.get());
            assertEquals(1, backgroundRelease.getCount());
        } finally {
            backgroundRelease.countDown();
            scheduler.shutdown();
            scheduler.awaitTermination();
        }
    }

    @Test
    void rejectedContinuationPreservesSharedInputsAndRemainsTransient() throws Exception {
        var scheduler = new ClientResourceScheduler(2);
        try (var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp))) {
            var remote = commitMetadata(store);
            var transfer = new PendingTransfer();
            var references = new CopyOnWriteArrayList<SharedBuffer>();
            var selected = selection();
            var loading = loadTarget(remote, () -> false, selected.targetId(), selected.texture(), transfer,
                scheduler.dispatch(WorkPriority.BACKGROUND), prepared -> true);
            var input = transfer.input.get(5, TimeUnit.SECONDS);
            input.receive(references);
            scheduler.shutdown();
            scheduler.awaitTermination();
            assertFalse(loading.isDone());
            assertFalse(transfer.finished.isCancelled());
            assertFalse(references.isEmpty());
            assertRetainedInputsValid(references);

            transfer.finished.complete(null);

            var rejected =
                assertThrows(java.util.concurrent.ExecutionException.class, () -> loading.get(5, TimeUnit.SECONDS));
            assertInstanceOf(RejectedExecutionException.class, rejected.getCause());
            assertTrue(loading.isDone());
            assertFalse(transfer.finished.isCancelled());
            assertRetainedInputsValid(references);
        } finally {
            scheduler.shutdown();
            scheduler.awaitTermination();
        }
    }

    @Test
    void transferRejectionUsesOnlyTransferFailureCleanup() throws Exception {
        var scheduler = new ClientResourceScheduler(2);
        try (var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp))) {
            var remote = commitMetadata(store);
            var transfer = new PendingTransfer();
            var references = new CopyOnWriteArrayList<SharedBuffer>();
            var selected = selection();
            var loading = loadTarget(remote, () -> false, selected.targetId(), selected.texture(), transfer,
                scheduler.dispatch(WorkPriority.BACKGROUND), prepared -> true);
            transfer.input.get(5, TimeUnit.SECONDS).receive(references);
            var rejected = new RejectedExecutionException("Transport failed before continuation admission");

            transfer.finished.completeExceptionally(rejected);

            var failure = assertThrows(CompletionException.class, loading::join);
            assertSame(rejected, failure.getCause());
            assertRetainedInputsValid(references);
        } finally {
            scheduler.shutdown();
            scheduler.awaitTermination();
        }
    }

    @Test
    void queuedRemotePreparationRetainsMetadataBeforeItsSourceEnds() throws Exception {
        var queued = new java.util.ArrayDeque<Runnable>();
        try (var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp))) {
            var remote = commitMetadata(store);
            var selected = selection();
            var transfer = new PendingTransfer();
            var targetChunks = com.elfmcys.ysm.format.schema.model.RenderTargetChunkPlan.chunks(representation.view(),
                selected.targetId(), selected.texture());
            var loading = loadTarget(remote, () -> false, selected.targetId(), selected.texture(), transfer,
                queued::addLast, prepared -> {
                    try (var adopted = prepared.retainPreparationInputs()) {
                        assertTrue(adopted.content().representation().metadataPrefix().isPresent());
                        verifyChunks(adopted.content(), targetChunks);
                        return true;
                    } catch (IOException failure) {
                        throw new CompletionException(failure);
                    }
                });

            remote.representation().close();
            queued.removeFirst().run();
            var input = transfer.input.get(5, TimeUnit.SECONDS);
            input.receive(new CopyOnWriteArrayList<>());
            transfer.finished.complete(null);
            queued.removeFirst().run();

            assertTrue(loading.get(5, TimeUnit.SECONDS));
            assertTrue(queued.isEmpty());
        }
    }

    @Test
    void cancellationOfAClaimedRemoteContinuationDoesNotCloseItsMetadataBeforeExit() throws Exception {
        var scheduler = new ClientResourceScheduler(2);
        var active = new CompletableFuture<ModelContent>();
        var release = new CountDownLatch(1);
        var read = new CompletableFuture<Boolean>();
        try (var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp))) {
            var remote = commitMetadata(store);
            var selected = selection();
            var transfer = new PendingTransfer();
            var targetChunks = com.elfmcys.ysm.format.schema.model.RenderTargetChunkPlan.chunks(representation.view(),
                selected.targetId(), selected.texture());
            var loading = loadTarget(remote, () -> false, selected.targetId(), selected.texture(), transfer,
                scheduler.backgroundExecutor(), prepared -> {
                    active.complete(prepared);
                    try {
                        assertTrue(release.await(5, TimeUnit.SECONDS));
                        assertTrue(prepared.representation().metadataPrefix().isPresent());
                        verifyChunks(prepared, targetChunks);
                        read.complete(true);
                        return true;
                    } catch (InterruptedException failure) {
                        Thread.currentThread().interrupt();
                        read.completeExceptionally(failure);
                        throw new AssertionError(failure);
                    } catch (RuntimeException | Error failure) {
                        read.completeExceptionally(failure);
                        throw failure;
                    }
                });
            transfer.input.get(5, TimeUnit.SECONDS).receive(new CopyOnWriteArrayList<>());
            transfer.finished.complete(null);
            var prepared = active.get(5, TimeUnit.SECONDS);

            remote.representation().close();
            assertTrue(loading.cancel(false));
            assertTrue(prepared.representation().metadataPrefix().isPresent());
            release.countDown();
            assertTrue(read.get(5, TimeUnit.SECONDS));
            CompletableFuture.runAsync(() -> {
            }, scheduler.backgroundExecutor()).get(5, TimeUnit.SECONDS);
            assertThrows(IllegalStateException.class, () -> prepared.representation().metadataPrefix());
        } finally {
            release.countDown();
            scheduler.shutdown();
            scheduler.awaitTermination();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void asyncCompletedTextureSourceCanReopenAfterReceivedInputsAreReleased(boolean persisted) throws Exception {
        var scheduler = new ClientResourceScheduler(2);
        var rejectPersistence = new AtomicBoolean();
        try (var store =
            com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp, replacement -> {
                if (rejectPersistence.get())
                    throw new IOException("Chunk persistence rejected by fixture");
                replacement.run();
            }, ignored -> {
            }))) {
            var remote = commitMetadata(store);
            rejectPersistence.set(!persisted);
            var transfer = new PendingTransfer();
            var references = new CopyOnWriteArrayList<SharedBuffer>();
            var selected = selection();
            var loading = loadTarget(remote, () -> false, selected.targetId(), selected.texture(), transfer,
                scheduler.backgroundExecutor(), ModelContent::chunks);
            var input = transfer.input.get(5, TimeUnit.SECONDS);
            input.receive(references);
            transfer.finished.complete(null);
            var chunks = loading.get(5, TimeUnit.SECONDS);
            var frontierPassed = new CompletableFuture<Void>();
            scheduler.backgroundExecutor().execute(() -> frontierPassed.complete(null));
            frontierPassed.get(5, TimeUnit.SECONDS);
            assertRetainedInputsValid(references);
            remote.representation().close();
            awaitWrites(store);
            if (!persisted)
                assertThrows(IOException.class,
                    () -> remote.chunks().readStoredVerified(input.chunks().get(0), BufferType.ARRAY));

            var source = representation.view().requireRenderTarget(selected.targetId())
                .textureSources(() -> false, chunks, selected.texture()).uv();
            for (var reload = 0; reload < 2; reload++) {
                try (var image = source.open()) {
                    assertTrue(image.width() > 0);
                    assertTrue(image.height() > 0);
                    assertTrue(image.data().size() > 0);
                }
            }
            assertRetainedInputsValid(references);
        } finally {
            scheduler.shutdown();
            scheduler.awaitTermination();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void asyncCancellationDoesNotInvalidateASharedReceivedRead(boolean batch) throws Exception {
        var scheduler = new ClientResourceScheduler(2);
        try (var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp))) {
            var remote = commitMetadata(store);
            var transfer = new PendingTransfer();
            var references = new CopyOnWriteArrayList<SharedBuffer>();
            var selected = selection();
            var loading = loadTarget(remote, () -> false, selected.targetId(), selected.texture(), transfer,
                scheduler.backgroundExecutor(), ModelContent::chunks);
            var input = transfer.input.get(5, TimeUnit.SECONDS);
            input.receive(references);
            transfer.finished.complete(null);
            var chunks = loading.get(5, TimeUnit.SECONDS);
            var chunk = input.chunks().get(0);
            var expected = storedBytes(chunk);
            if (batch && com.elfmcys.ysm.format.container.ChunkDecoding.isZstd(chunk)) {
                try (var stored = ArrayBuffer.move(expected); var decoded =
                    com.elfmcys.ysm.format.container.ChunkDecoding.decodeZstd(stored, chunk, BufferType.ARRAY)) {
                    expected = bytes(decoded);
                }
            }
            Map<String, SharedBuffer> payloads =
                batch ? chunks.readPayloads(() -> false, input.chunks(), BufferType.ARRAY)
                    : Map.of(chunk.type(), chunks.readStoredVerified(chunk, BufferType.ARRAY));
            remote.representation().close();
            assertArrayEquals(expected, bytes(payloads.get(chunk.type())));
            assertRetainedInputsValid(references);
        } finally {
            scheduler.shutdown();
            scheduler.awaitTermination();
        }
    }

    @Test
    void loadRejectionUsesOnlyClaimedContinuationCleanup() throws Exception {
        var scheduler = new ClientResourceScheduler(2);
        try (var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp))) {
            var remote = commitMetadata(store);
            var transfer = new PendingTransfer();
            var references = new CopyOnWriteArrayList<SharedBuffer>();
            var rejected = new RejectedExecutionException("Load failed after continuation was claimed");
            var selected = selection();
            var loading = loadTarget(remote, () -> false, selected.targetId(), selected.texture(), transfer,
                scheduler.dispatch(WorkPriority.BACKGROUND), prepared -> {
                    throw rejected;
                });
            transfer.input.get(5, TimeUnit.SECONDS).receive(references);

            transfer.finished.complete(null);

            var failure = assertThrows(CompletionException.class, loading::join);
            assertSame(rejected, failure.getCause());
            assertRetainedInputsValid(references);
        } finally {
            scheduler.shutdown();
            scheduler.awaitTermination();
        }
    }

    @Test
    void cachedTargetProbeAndLoadAreOneWorkerTask() throws Exception {
        try (var writer = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp))) {
            commitMetadata(writer);
            publishLazyChunks(writer);
        }
        var cacheReadThread = new AtomicReference<String>();
        try (var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope
            .track(new RemoteModelStore(temp, AtomicSharedCache.AtomicReplacement::run,
                ignored -> cacheReadThread.set(Thread.currentThread().getName())))) {
            var remote = store.probeMetadata(representation.identity()).orElseThrow();
            cacheReadThread.set(null);
            var submitted = new AtomicInteger();
            var loadThread = new AtomicReference<String>();
            var worker = Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "remote-load-worker"));
            Executor executor = command -> {
                submitted.incrementAndGet();
                worker.execute(command);
            };
            try {
                var selection = selection();
                var result =
                    loadTarget(remote, () -> false, selection.targetId, selection.texture, null, executor, prepared -> {
                        loadThread.set(Thread.currentThread().getName());
                        return prepared.representation().identity();
                    }).join();

                assertEquals(remote.representation().identity(), result);
                assertEquals(1, submitted.get());
                assertEquals("remote-load-worker", cacheReadThread.get());
                assertEquals("remote-load-worker", loadThread.get());
            } finally {
                worker.shutdownNow();
            }
        }
    }

    @Test
    void corruptRequiredChunksAreRefetchedBeforeOneWorkerLoad() throws Exception {
        var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp));
        var remote = commitMetadata(store);
        for (var chunk : lazyChunks()) {
            var path = fixtureChunkPath(store, chunk);
            Files.createDirectories(path.getParent());
            Files.write(path, new byte[] {1, 2, 3});
        }
        var submitted = new AtomicInteger();
        var fetchThread = new AtomicReference<String>();
        var loadThread = new AtomicReference<String>();
        var requested = new AtomicReference<List<AssetContainerView.ChunkInfo>>();
        var worker = Executors.newSingleThreadExecutor(runnable -> new Thread(runnable, "remote-refetch-worker"));
        Executor executor = command -> {
            submitted.incrementAndGet();
            worker.execute(command);
        };
        try {
            var selection = selection();
            var result =
                loadTarget(remote, () -> false, selection.targetId, selection.texture, (identity, chunks, receiver) -> {
                    fetchThread.set(Thread.currentThread().getName());
                    requested.set(chunks);
                    try {
                        for (var chunk : chunks) {
                            receiver.accept(chunk, ArrayBuffer.borrow(storedBytes(chunk)));
                        }
                        return CompletableFuture.completedFuture(null);
                    } catch (Exception failure) {
                        return CompletableFuture.failedFuture(failure);
                    }
                }, executor, prepared -> {
                    loadThread.set(Thread.currentThread().getName());
                    verifyChunks(prepared, requested.get());
                    return true;
                }).join();

            assertTrue(result);
            assertEquals(2, submitted.get());
            assertEquals("remote-refetch-worker", fetchThread.get());
            assertEquals("remote-refetch-worker", loadThread.get());
            assertFalse(requested.get().isEmpty());
            awaitWrites(store);
            verifyChunks(remote, requested.get());
        } finally {
            worker.shutdownNow();
            store.close();
        }
    }

    @Test
    void requiredDiskDamageReportsEachReadAcrossOfflineFailureAndOnlineRecovery() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try (var store = new RemoteModelStore(temp); var trace = new TraceTestScope();
            var ignored = StorageTrace.use(trace.client().context())) {
            var remote = commitMetadata(store);
            try (var metadata = remote.representation()) {
                var displayed = new CopyOnWriteArrayList<String>();
                trace.client().setDisplay((time, level, scope, content) -> {
                    if (level == Level.ERROR)
                        displayed.add(content);
                });
                trace.client().set(TraceCategory.RESOURCE, true);
                trace.startServer();
                var selected = selection();
                var required = RenderTargetChunkPlan.chunks(metadata.view(), selected.targetId(), selected.texture());
                var absent = loadTarget(remote, () -> false, selected.targetId(), selected.texture(), null, worker,
                    ignoredContent -> false);
                var missing = assertThrows(CompletionException.class, absent::join).getCause();
                assertEquals("Target absent", missing.getMessage());
                for (var chunk : required)
                    store.publishChunk(chunk, storedBytes(chunk));
                awaitWrites(store);

                var warmed =
                    loadTarget(remote, () -> false, selected.targetId(), selected.texture(), null, worker, prepared -> {
                        verifyChunks(prepared, required);
                        return true;
                    });
                assertTrue(warmed.join());
                trace.flush();
                var healthyErrors = targetErrors(trace, "global:sample.ysm");
                assertTrue(healthyErrors.isEmpty(), healthyErrors::toString);

                var victims = required.subList(0, 2);
                for (var chunk : victims)
                    Files.write(fixtureChunkPath(store, chunk), new byte[] {1});
                var failed = loadTarget(remote, () -> false, selected.targetId(), selected.texture(), null, worker,
                    ignoredContent -> false);
                var offline = assertInstanceOf(AssetLoadException.class,
                    assertThrows(CompletionException.class, failed::join).getCause());
                assertEquals(AssetLoadException.Reason.CONTENT, offline.reason());

                var transferred = new AtomicReference<List<AssetContainerView.ChunkInfo>>();
                var recovered = loadTarget(remote, () -> false, selected.targetId(), selected.texture(),
                    (identity, chunks, receiver) -> {
                        assertEquals(metadata.identity(), identity);
                        transferred.set(List.copyOf(chunks));
                        try {
                            for (var chunk : chunks)
                                receiver.accept(chunk, ArrayBuffer.borrow(storedBytes(chunk)));
                            return CompletableFuture.completedFuture(null);
                        } catch (IOException failure) {
                            return CompletableFuture.failedFuture(failure);
                        }
                    }, worker, prepared -> {
                        verifyChunks(prepared, required);
                        return true;
                    });
                assertTrue(recovered.join());
                assertEquals(victims, transferred.get());
                awaitWrites(store);
                verifyChunks(remote, victims);

                trace.flush();
                var errors = targetErrors(trace, "global:sample.ysm");
                var subject = "global:sample.ysm/" + selected.targetId() + "/" + victims.get(0).type();
                assertEquals(1,
                    errors.stream().filter(line -> line.contains("remote_target_cache_load resource=" + subject))
                        .filter(line -> line.contains(offline.getMessage())).count(),
                    errors::toString);
                var recoveryCount = Pattern.compile(" resource\\.target-cache-err=([0-9]+)");
                assertEquals(2, errors.stream().flatMap(line -> recoveryCount.matcher(line).results())
                    .mapToLong(match -> Long.parseLong(match.group(1))).sum(), errors::toString);
                assertTrue(errors.stream().anyMatch(line -> line.contains("sample-resource.target-cache-err")
                    && line.contains(subject) && line.contains(offline.getMessage())), errors::toString);
                assertEquals(errors.stream().map(line -> line.substring("[RESOURCE] ".length())).toList(), displayed);
                assertTrue(trace.events().stream().filter(event -> event.getLevel() == Level.INFO)
                    .noneMatch(event -> event.getMessage().getFormattedMessage().contains(subject)));
            }
        } finally {
            worker.shutdownNow();
        }
    }

    private static List<String> targetErrors(TraceTestScope trace, String modelPath) {
        return trace.events().stream().filter(event -> event.getLevel() == Level.ERROR)
            .map(event -> event.getMessage().getFormattedMessage())
            .filter(line -> line.startsWith("[RESOURCE] origin=client ") && line.contains(modelPath)).toList();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void cacheCommitFailureDoesNotWithdrawVerifiedNetworkContent(int failedMove) throws Exception {
        try (var writer = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp))) {
            commitMetadata(writer);
        }
        var moves = new AtomicInteger();
        try (var store =
            com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp, replacement -> {
                if (moves.incrementAndGet() == failedMove)
                    throw new IOException("injected atomic move failure");
                replacement.run();
            }, ignored -> {
            }))) {
            var remote = store.probeMetadata(representation.identity()).orElseThrow();
            var requested = new AtomicReference<List<AssetContainerView.ChunkInfo>>();
            var worker = Executors.newSingleThreadExecutor();
            try {
                var selection = selection();
                assertTrue(loadTarget(remote, () -> false, selection.targetId, selection.texture,
                    (identity, chunks, receiver) -> {
                        requested.set(chunks);
                        try {
                            for (var chunk : chunks) {
                                receiver.accept(chunk, ArrayBuffer.borrow(storedBytes(chunk)));
                            }
                            return CompletableFuture.completedFuture(null);
                        } catch (Exception failure) {
                            return CompletableFuture.failedFuture(failure);
                        }
                    }, worker, prepared -> {
                        verifyChunks(prepared, requested.get());
                        return true;
                    }).join());
                awaitWrites(store);
                assertEquals(failedMove, moves.get());
                for (var chunk : requested.get()) {
                    assertFalse(store.indexed(chunk));
                    assertNull(store.handoff(chunk));
                }
            } finally {
                worker.shutdownNow();
            }
        }
    }

    @Test
    void cancelledReadRejectsBeforeCacheAccess() throws Exception {
        var valid = new byte[] {7, 8, 9};
        var chunk = chunk(valid);
        var store = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(temp));
        try {
            var source = store.chunkSource();

            assertThrows(CancellationException.class, () -> source.readPayload(() -> true, chunk, BufferType.ARRAY));
            assertFalse(Files.exists(fixtureChunkPath(store, chunk)));
        } finally {
            store.close();
        }
    }

    private static void assertRetainedInputsValid(List<SharedBuffer> references) {
        assertFalse(references.isEmpty());
        for (var reference : references) {
            assertTrue(reference.size() > 0);
            assertEquals(reference.size(), reference.nio().remaining());
        }
    }

    private static final class PendingTransfer implements RemoteChunkFetcher {
        private final CompletableFuture<TransferInput> input = new CompletableFuture<>();
        private final CompletableFuture<Void> finished = new CompletableFuture<>();

        @Override
        public CompletableFuture<Void> fetch(ModelFileIdentity identity, List<AssetContainerView.ChunkInfo> chunks,
            ChunkReceiver receiver) {
            input.complete(new TransferInput(chunks, receiver));
            return finished;
        }
    }

    private record TransferInput(List<AssetContainerView.ChunkInfo> chunks, RemoteChunkFetcher.ChunkReceiver receiver) {
        private void receive(List<SharedBuffer> references) throws IOException {
            assertFalse(chunks.isEmpty());
            for (var chunk : chunks) {
                var source = SharedBuffer.adopt(ArrayBuffer.move(storedBytes(chunk)));
                references.add(source);
                receiver.accept(chunk, source);
            }
        }
    }

    private static RemoteModelContent commitMetadata(RemoteModelStore store) throws Exception {
        return store.commitMetadataPrefix(representation.identity(), ArrayBuffer.borrow(metadataPrefix()),
            "global:sample.ysm");
    }

    private static void publishLazyChunks(RemoteModelStore store) throws IOException {
        for (var chunk : lazyChunks()) {
            store.publishChunk(chunk, storedBytes(chunk));
        }
        awaitWrites(store);
    }

    private static <T> CompletableFuture<T> loadTarget(RemoteModelContent remote, BooleanSupplier stopped,
        String targetId, String texture, RemoteChunkFetcher fetcher, Executor workers,
        java.util.function.Function<ModelContent, T> build) {
        var result = new CompletableFuture<T>();
        var manifest = remote.modelFile().getManifest();
        var target = ModelManifestLookup.target(manifest, targetId);
        var declared = target.textures().get(ModelManifestLookup.chooseTexture(manifest, target, texture));
        var cancel = remote.prepareTarget(() -> stopped.getAsBoolean() || result.isCancelled(), targetId, declared,
            () -> fetcher, new RemoteModelContent.NetworkAuthority() {
                public boolean canRecoverCorruption(AssetLoadException failure) {
                    return fetcher != null;
                }

                public void startNetwork(java.util.function.Supplier<Runnable> start, Runnable missing) {
                    if (fetcher != null)
                        start.get();
                    else
                        missing.run();
                }
            }, workers, (prepared, error) -> {
                if (error != null)
                    result.completeExceptionally(error);
                else if (prepared == null)
                    result.completeExceptionally(AssetLoadException.access("Target absent"));
                else
                    try {
                        result.complete(build.apply(prepared));
                    } catch (Throwable failure) {
                        result.completeExceptionally(failure);
                    }
            });
        result.whenComplete((ignored, error) -> {
            if (result.isCancelled())
                cancel.run();
        });
        return result;
    }

    private static void awaitWrites(RemoteModelStore store) throws IOException {
        try {
            store.storageBinding().region().cache().derivedWork().awaitIdle();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        }
    }

    private static List<AssetContainerView.ChunkInfo> lazyChunks() {
        var asset = representation.view().getFileView().getAssetView();
        var manifest = asset.getChunkInfo(ModelFileConstant.MANIFEST_CHUNK_NAME);
        var metadataEnd = manifest.offset() + manifest.size();
        return asset
            .getChunkTable().values().stream().filter(chunk -> chunk.offset() >= metadataEnd).sorted(Comparator
                .comparingInt(AssetContainerView.ChunkInfo::offset).thenComparing(AssetContainerView.ChunkInfo::type))
            .toList();
    }

    private static Selection selection() {
        var target = representation.view().getRenderTargets().stream().findFirst().orElseThrow();
        return new Selection(target.id(), target.getTextureNames().stream().findFirst().orElseThrow());
    }

    private static void verifyChunks(ModelContent content, List<AssetContainerView.ChunkInfo> chunks) {
        try {
            for (var chunk : chunks) {
                {
                    var stored = content.chunks().readStoredVerified(chunk, BufferType.ARRAY);
                    assertArrayEquals(storedBytes(chunk), bytes(stored));
                }
            }
        } catch (Exception failure) {
            throw new CompletionException(failure);
        }
    }

    private static byte[] storedBytes(AssetContainerView.ChunkInfo chunk) throws IOException {
        {
            var stored = sourceContent.chunks().readStoredVerified(chunk, BufferType.ARRAY);
            return bytes(stored);
        }
    }

    private static byte[] bytes(UniBuffer source) {
        var result = new byte[source.size()];
        source.nio().get(result);
        return result;
    }

    private static byte[] preamble() {
        return prefixRange(0, representation.view().getFileView().getAssetView().getContainerPreambleSize());
    }

    private static byte[] manifest() {
        var chunk =
            representation.view().getFileView().getAssetView().getChunkInfo(ModelFileConstant.MANIFEST_CHUNK_NAME);
        return prefixRange(chunk.offset(), chunk.size());
    }

    private static byte[] prefixRange(int offset, int size) {
        {
            var encoded = representation.metadataPrefix().orElseThrow();
            try (var prefix = encoded.copyArray()) {
                return Arrays.copyOfRange(prefix.array(), prefix.arrayOffset() + offset,
                    prefix.arrayOffset() + offset + size);

            }
        }
    }

    private static byte[] metadataPrefix() {
        {
            var prefix = representation.metadataPrefix().orElseThrow();
            return prefixRange(0, prefix.size());
        }
    }

    private static AssetContainerView.ChunkInfo chunk(byte[] bytes) {
        var hash = BufferHash.blake3(ArrayBuffer.borrow(bytes));
        return new AssetContainerView.ChunkInfo("test", "", 0, bytes.length, bytes.length, 0, 0, 0, hash);
    }

    private static Path fixtureMetadataPath(RemoteModelStore store, ModelFileIdentity identity) throws IOException {
        return fixturePath(store, com.elfmcys.ysm.natives.storage.NativeArtifactIndex.ExactKind.METADATA,
            identity.modelId() + "/" + identity.containerId());
    }

    private static Path fixtureChunkPath(RemoteModelStore store, AssetContainerView.ChunkInfo chunk)
        throws IOException {
        return fixturePath(store, com.elfmcys.ysm.natives.storage.NativeArtifactIndex.ExactKind.CHUNK,
            RemoteChunkRepresentationTest.indexKey(chunk));
    }

    private static Path fixturePath(RemoteModelStore store,
        com.elfmcys.ysm.natives.storage.NativeArtifactIndex.ExactKind kind, String key) throws IOException {
        return com.elfmcys.ysm.model.storage.TestCacheFiles.path(store.storageBinding().region().root(), kind, key,
            true);
    }

    private static Hash256 hash(int marker) {
        var bytes = new byte[Hash256.SIZE];
        bytes[0] = (byte)marker;
        return new Hash256(bytes);
    }

    private record Selection(String targetId, String texture) {
        PBRTextureSetProto declaredTexture() {
            return ModelManifestLookup.target(representation.view().getManifest(), targetId).textures().get(texture);
        }
    }

}
