package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.SharedArrayBuffer;
import com.elfmcys.ysm.buffer.SharedBuffer;

import static com.elfmcys.ysm.testutil.DerivedStorageTestScope.track;

import com.elfmcys.ysm.model.storage.ModelStorageInfra;
import com.elfmcys.ysm.model.storage.ContentStorageBinding;

import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.expression.aot.ExpressionArtifactStore;
import com.elfmcys.ysm.expression.aot.ExpressionEngineMetrics;
import com.elfmcys.ysm.expression.aot.RenderTargetExpressionModuleFactory;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.HostAvailability;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.schema.file.ChunkDataSource;
import com.elfmcys.ysm.format.schema.model.ModelFileWriter;
import com.elfmcys.ysm.format.schema.model.RenderTargetChunkPlan;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexEntry;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRoot;
import com.elfmcys.ysm.model.domain.CatalogRootIdentity;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.domain.ModelRepresentation;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailures;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ResourceFailure;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.natives.render.GeometryBakeOptions;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.common.ImageProto;
import com.elfmcys.ysm.proto.mixel.manifest.ManifestProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.CommonProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.PBRTextureSetProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.InfoProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.ModelSettingsProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.ModelStatsProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.PropertiesProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;
import com.elfmcys.ysm.testutil.LogCapture;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.imageio.ImageIO;
import net.minecraft.client.player.AbstractClientPlayer;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.*;

class ModelRenderTargetLoaderAdmissionTest {
    private final ClientResourceScheduler scheduler = new ClientResourceScheduler(2);

    @AfterEach
    void stopWorkers() throws InterruptedException {
        scheduler.shutdown();
        scheduler.awaitTermination();
    }

    @Test
    void textureDemandRetainsUvAndKeepsTheStrictServerPlan(@TempDir Path root) throws Exception {
        var file = root.resolve("pbr.mxc");
        writeTextureFixture(file);
        var location = new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("pbr"));
        var content = ManagedContainer.openDirect(file, location);
        try (var representation = content.representation(); var uvOnly = loader(root.resolve("uv"));
            var pbr = loader(root.resolve("pbr"), true)) {
            var view = representation.view();
            var target = view.getPlayer();
            var assets = view.getFileView();
            var selected = uvOnly.selectTexture(view, new RenderTargetKey("player", "", uvOnly.bakeProfile()));
            var supported = pbr.selectTexture(view, new RenderTargetKey("player", "", pbr.bakeProfile()));
            assertEquals("first", target.descriptor().textures().keySet().iterator().next());
            assertEquals("configured", selected.name());
            assertEquals(target.textureDescriptor("configured"), selected.declared());
            assertEquals(selected.declared(), supported.components());
            assertEquals(selected.declared().uv(), selected.components().uv());

            var uvPlan = RenderTargetChunkPlan.chunksForTexture(view, target, selected.components());
            var fullPlan = RenderTargetChunkPlan.chunks(view, "player", "");
            var uv = assets.blobChunkInfo(selected.declared().uv().blobId());
            var emission = assets.blobChunkInfo(selected.declared().emissiveUnsafe().blobId());
            var definition = assets.blobChunkInfo(target.descriptor().blobId());
            assertEquals(List.of(uv, emission, definition), uvPlan);
            assertEquals(RenderTargetChunkPlan.chunksForTexture(view, target, supported.components()), fullPlan);
            assertEquals(
                List.of(uv, assets.blobChunkInfo(selected.declared().normalUnsafe().blobId()),
                    assets.blobChunkInfo(selected.declared().specularUnsafe().blobId()), emission, definition),
                fullPlan);
            var images = assets.textureSources(content.chunks(), selected.components());
            assertNotNull(images.emissive());
            var admitted = target.admitEffectImages(() -> false, content.chunks(), images);
            assertNotNull(EffectImages.bind(EffectParameterPlan.EMPTY.plan(), admitted).emissive());
            var options = GeometryBakeOptions.forModel(view.getMetadata(), target.descriptor(), selected.declared(),
                "builtin:misc/2_steve");
            assertTrue(options.hasPbr());
            assertTrue(options.forceTranslucent());
            assertFalse(GeometryBakeOptions
                .forModel(view.getMetadata(), target.descriptor(), selected.declared(), "local:misc/2_steve")
                .forceTranslucent());
            assertNull(images.normal());
            assertNull(images.specular());
            var pbrImages = assets.textureSources(content.chunks(), supported.components());
            assertNotNull(pbrImages.normal());
            assertNotNull(pbrImages.specular());

            var shared = uvOnly.selectTexture(view, new RenderTargetKey("player", "first", uvOnly.bakeProfile()));
            assertEquals(shared.declared().uv(), shared.declared().normalUnsafe());
            assertFalse(shared.components().hasEmissive());
            assertEquals(List.of(uv, definition),
                RenderTargetChunkPlan.chunksForTexture(view, target, shared.components()));
            assertEquals(List.of(uv, definition), RenderTargetChunkPlan.chunks(view, "player", "first"));
            assertThrows(IllegalArgumentException.class, () -> RenderTargetChunkPlan.chunks(view, "player", "unknown"));
            assertThrows(IllegalArgumentException.class,
                () -> uvOnly.selectTexture(view, new RenderTargetKey("player", "unknown", uvOnly.bakeProfile())));
        }
    }

    @Test
    void rejectedPreparationCompletesWithTransientFailure(@TempDir Path root) throws Exception {
        var content = content();
        var inputs = new AtomicReference<ModelContent.PreparationInputs>();
        try (var representation = content.representation(); var loader = loader(root)) {
            scheduler.shutdown();
            var failed = assertInstanceOf(ModelRenderTargetLoader.LoadResult.Failed.class,
                load(loader, () -> false, scheduler.dispatch(WorkPriority.LOCAL_PLAYER), retained(content, inputs),
                    key(loader), true, ModelResourceFailures.none()).get(10, TimeUnit.SECONDS));
            assertRejected(failed);
            assertNull(inputs.get().content());
        }
    }

    @Test
    void cancellationKeepsClaimedConsumerInputsUntilItsActualExit(@TempDir Path root) throws Exception {
        var content = content();
        var inputs = new AtomicReference<ModelContent.PreparationInputs>();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var read = new CompletableFuture<Integer>();
        try (var representation = content.representation(); var loader = loader(root)) {
            var consumerType = Class.forName(ModelRenderTargetLoader.class.getName() + "$ConsumerStage");
            var consumer = java.lang.reflect.Proxy.newProxyInstance(consumerType.getClassLoader(),
                new Class<?>[] {consumerType}, (proxy, method, args) -> {
                    var request = (ModelRenderTargetLoader.LoadRequest)args[1];
                    entered.countDown();
                    await(release);
                    try {
                        assertTrue(request.content().representation().metadataPrefix().isPresent());
                        var definition = request.target().readDefinition(() -> false, request.content().chunks());
                        read.complete(definition.getSerializedSize());
                    } catch (Throwable failure) {
                        read.completeExceptionally(failure);
                        throw failure;
                    }
                    throw new java.util.concurrent.CancellationException("Claimed consumer exited after reading");
                });
            var field = ModelRenderTargetLoader.class.getDeclaredField("consumerStage");
            field.setAccessible(true);
            field.set(loader, consumer);
            var result = load(loader, () -> false, scheduler.dispatch(WorkPriority.BACKGROUND),
                retained(content, inputs), key(loader), true, ModelResourceFailures.none());
            try {
                assertTrue(entered.await(30, TimeUnit.SECONDS));
                representation.close();
                assertTrue(result.cancel(false));
                assertNotNull(inputs.get().content());
                release.countDown();
                assertTrue(read.get(10, TimeUnit.SECONDS) > 0);
                CompletableFuture.runAsync(() -> {
                }, scheduler.backgroundExecutor()).get(10, TimeUnit.SECONDS);
                assertNull(inputs.get().content());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void rejectedConsumerAfterPreparationSettlesWithoutHostProgress(@TempDir Path root) throws Exception {
        var content = content();
        var chunks = new ObservedChunks(content.chunks(), true);
        try (var representation = content.representation(); var loader = loader(root)) {
            var result = load(loader, () -> false, scheduler.dispatch(WorkPriority.BACKGROUND),
                observed(content, chunks), key(loader), true, ModelResourceFailures.none());
            try {
                assertTrue(chunks.entered.await(10, TimeUnit.SECONDS));
                scheduler.shutdown();
            } finally {
                chunks.release.countDown();
            }
            assertRejected(
                assertInstanceOf(ModelRenderTargetLoader.LoadResult.Failed.class, result.get(10, TimeUnit.SECONDS)));
        }
    }

    @Test
    void claimedBackgroundProducerLeavesThePromotedContinuationOnTheLocalWorker(@TempDir Path root) throws Exception {
        var content = content();
        var chunks = new ObservedChunks(content.chunks(), true);
        var localEntered = new CountDownLatch(1);
        var localRelease = new CountDownLatch(1);
        var localWorker = new AtomicReference<Thread>();
        scheduler.dispatch(WorkPriority.LOCAL_PLAYER).execute(() -> {
            localWorker.set(Thread.currentThread());
            localEntered.countDown();
            await(localRelease);
        });
        try (var representation = content.representation(); var loader = loader(root)) {
            assertTrue(localEntered.await(10, TimeUnit.SECONDS));
            var dispatch = scheduler.dispatch(WorkPriority.BACKGROUND);
            var cancelled = new AtomicBoolean();
            var completedOn = new AtomicReference<Thread>();
            var result = load(loader, cancelled::get, dispatch, observed(content, chunks), key(loader), true,
                ModelResourceFailures.none());
            var observedResult = result.whenComplete((outcome, failure) -> completedOn.set(Thread.currentThread()));
            try {
                assertTrue(chunks.entered.await(10, TimeUnit.SECONDS));
                dispatch.promoteLocalPlayer();
                chunks.release.countDown();
                CompletableFuture.runAsync(() -> {
                }, scheduler.backgroundExecutor()).get(10, TimeUnit.SECONDS);
                assertFalse(result.isDone());
                cancelled.set(true);
                localRelease.countDown();
                var failed = assertInstanceOf(ModelRenderTargetLoader.LoadResult.Failed.class,
                    observedResult.get(10, TimeUnit.SECONDS));
                assertEquals(ResourceFailure.Kind.TRANSIENT, failed.failure().kind());
                assertInstanceOf(java.util.concurrent.CancellationException.class, failed.failure().cause());
                assertNotSame(localWorker.get(), chunks.producerThread.get());
                assertSame(localWorker.get(), completedOn.get());
            } finally {
                chunks.release.countDown();
                localRelease.countDown();
            }
        } finally {
            localRelease.countDown();
        }
    }

    @Test
    void contentFailureFromThePreparationWorkerRemainsDeterministic(@TempDir Path root) throws Exception {
        var content = content();
        var chunks = new ObservedChunks(content.chunks(), false);
        var failure = AssetLoadException.content("Invalid model definition payload");
        chunks.consumerFailure = failure;
        try (var representation = content.representation(); var loader = loader(root)) {
            var failed = assertInstanceOf(ModelRenderTargetLoader.LoadResult.Failed.class,
                load(loader, () -> false, scheduler.dispatch(WorkPriority.BACKGROUND), observed(content, chunks),
                    key(loader), true, ModelResourceFailures.none()).get(10, TimeUnit.SECONDS));
            assertEquals(1, chunks.reads.get());
            assertEquals(ResourceFailure.Kind.DETERMINISTIC, failed.failure().kind());
            assertSame(failure, failed.failure().cause());
        }
    }

    @ParameterizedTest
    @EnumSource(value = AssetLoadException.Reason.class, names = {"ACCESS", "CONTENT"})
    void coldTargetReadPhaseReportsItsBackingFailureOnlyWithResourceTrace(AssetLoadException.Reason reason,
        @TempDir Path root) throws Exception {
        var file = root.resolve("admitted.mxc");
        var bytes = defaultContainerBytes();
        try (var output = Files.newOutputStream(file)) {
            output.write(bytes.array(), bytes.arrayOffset(), bytes.size());
        }
        var content = ManagedContainer.openDirect(file,
            new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("admitted.mxc")));
        if (reason == AssetLoadException.Reason.ACCESS)
            Files.delete(file);
        else
            Files.write(file, new byte[1]);

        var client = RuntimeTrace.client();
        var previous = new EnumMap<TraceCategory, Boolean>(TraceCategory.class);
        for (var category : EnumSet.complementOf(EnumSet.of(TraceCategory.DEBUG))) {
            previous.put(category, client.setting(category));
            client.set(category, false);
        }
        var displayed = new CopyOnWriteArrayList<String>();
        client.setDisplay((time, level, scope, message) -> {
            if (level == Level.ERROR && scope.equals("RESOURCE"))
                displayed.add(message);
        });
        try (var representation = content.representation(); var loader = loader(root.resolve("cache"));
            var capture = new LogCapture(YesSteveModel.LOGGER); var binding = StorageTrace.use(client.context())) {
            var key = key(loader);
            var dispatch = scheduler.dispatch(WorkPriority.BACKGROUND);
            var failure = assertInstanceOf(ModelRenderTargetLoader.LoadResult.Failed.class,
                load(loader, () -> false, dispatch, content, key, true, ModelResourceFailures.none()).get(10,
                    TimeUnit.SECONDS))
                .failure();
            assertEquals(reason == AssetLoadException.Reason.ACCESS ? ResourceFailure.Kind.TRANSIENT
                : ResourceFailure.Kind.DETERMINISTIC, failure.kind());
            var cause = assertInstanceOf(AssetLoadException.class, failure.cause());
            assertEquals(reason, cause.reason());
            if (reason == AssetLoadException.Reason.ACCESS)
                assertInstanceOf(java.nio.file.NoSuchFileException.class, cause.getCause());
            else
                assertTrue(cause.getMessage().contains("length changed"));

            assertTrue(displayed.isEmpty());
            client.set(TraceCategory.RESOURCE, true);
            assertInstanceOf(ModelRenderTargetLoader.LoadResult.Failed.class,
                load(loader, () -> false, dispatch, content, key, true, ModelResourceFailures.none()).get(10,
                    TimeUnit.SECONDS));
            var cancelled = assertInstanceOf(ModelRenderTargetLoader.LoadResult.Failed.class,
                load(loader, () -> true, dispatch, content, key, true, ModelResourceFailures.none()).get(10,
                    TimeUnit.SECONDS))
                .failure();
            assertInstanceOf(CancellationException.class, cancelled.cause());

            var errors = capture.events().stream().filter(event -> event.getLevel() == Level.ERROR)
                .filter(event -> event.getMessage().getFormattedMessage().contains("origin=client Failed to prepare"))
                .toList();
            assertEquals(1, errors.size());
            var message = errors.get(0).getMessage().getFormattedMessage();
            assertTrue(message.contains("local:admitted.mxc (player, texture ")
                && !message.contains(representation.containerId().toString()), message);
            var operation = reason == AssetLoadException.Reason.ACCESS ? "Failed to open model read phase"
                : "Model file length changed after source admission";
            assertTrue(message.contains(operation) && message.contains(file.getFileName().toString()), message);
            assertEquals(1, displayed.size());
            assertTrue(message.endsWith(displayed.get(0)), displayed.toString());
        } finally {
            client.setDisplay(null);
            previous.forEach(client::set);
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
    void sourceSwitchKeepsTheOldPreparationInItsCapturedRegion(@TempDir Path root) throws Exception {
        if (!com.mojang.blaze3d.systems.RenderSystem.isOnRenderThread())
            com.mojang.blaze3d.systems.RenderSystem.initRenderThread();
        var paths = com.elfmcys.ysm.AssetPaths.discover(root.resolve("game"), root.resolve("config"), root,
            java.util.Map.of("YSM_HOME", root.resolve("global").toString()),
            com.elfmcys.ysm.AssetDirectoryPlatform.Kind.WINDOWS, null);
        assertTrue(paths.globalEnabled(), paths.diagnostics().toString());
        var instanceRoot = new CatalogRootIdentity(CatalogRootKind.MODELS, paths.modelsRoot());
        var globalRoot = new CatalogRootIdentity(CatalogRoot.GLOBAL, paths.global().orElseThrow().modelsRoot());
        var container = defaultContainerBytes();
        try (var storage = ModelStorageInfra.open(paths)) {
            var oldContent = cachedContent(storage, instanceRoot, container);
            try (var oldRepresentation = oldContent.representation()) {
                var newContent = cachedContent(storage, globalRoot, container);
                try (var newRepresentation = newContent.representation()) {
                    assertSame(storage.local(), oldContent.storageBinding().region());
                    assertSame(storage.remote(), newContent.storageBinding().region());
                    assertEquals(oldRepresentation.identity(), newRepresentation.identity());
                    assertIndependentRegionalPreparation(storage, oldContent, newContent);
                }
            }
        }
    }

    private void assertIndependentRegionalPreparation(ModelStorageInfra storage, ManagedContainer oldContent,
        ManagedContainer newContent) throws Exception {
        var defaults = new DefaultAnimationRuntime();
        var empty = com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto.newBuilder().build();
        var main = com.elfmcys.ysm.expression.inventory.ExpressionSet.MAIN;
        var arm = com.elfmcys.ysm.expression.inventory.ExpressionSet.FP_ARM;
        var containerId = oldContent.representation().containerId();
        defaults.publishSources(java.util.Map.of("player/main",
            new DefaultAnimationRuntime.Source(containerId, "player", main, empty, null), "player/first-person",
            new DefaultAnimationRuntime.Source(containerId, "player", arm, empty, null)), java.util.List.of());
        var chunks = new ObservedChunks(oldContent.chunks(), true);
        try (var stores = new RegionalBakeStores(storage, ExpressionHost.create(HostAvailability.none()),
            new ExpressionEngineMetrics()); var loader = new ModelRenderTargetLoader(stores, scheduler, defaults)) {
            RenderTargetPreparationFixture.initializeHost();
            var oldWork = load(loader, () -> false, scheduler.dispatch(WorkPriority.BACKGROUND),
                observed(oldContent, chunks), key(loader), false, ModelResourceFailures.none());
            try {
                assertTrue(chunks.entered.await(10, TimeUnit.SECONDS));
                var newResult = load(loader, () -> false, scheduler.dispatch(WorkPriority.LOCAL_PLAYER), newContent,
                    key(loader), false, ModelResourceFailures.none()).get(30, TimeUnit.SECONDS);
                if (newResult instanceof ModelRenderTargetLoader.LoadResult.Failed failure)
                    fail("New regional preparation failed", failure.failure().cause());
                try (var ready =
                    assertInstanceOf(ModelRenderTargetLoader.LoadResult.Ready.class, newResult).candidate()) {
                    storage.remote().cache().derivedWork().awaitIdle();
                    assertBakeProducts(storage.remote().root());
                    assertEquals(0, artifacts(storage.local().root(),
                        com.elfmcys.ysm.natives.storage.CacheStorageTypes.BakeKind.ANIMATION));
                    assertEquals(0, artifacts(storage.local().root(),
                        com.elfmcys.ysm.natives.storage.CacheStorageTypes.BakeKind.GEOMETRY));
                    assertFalse(oldWork.isDone());
                }
                chunks.release.countDown();
                try (var ready =
                    assertInstanceOf(ModelRenderTargetLoader.LoadResult.Ready.class, oldWork.get(30, TimeUnit.SECONDS))
                        .candidate()) {
                    storage.local().cache().derivedWork().awaitIdle();
                    assertBakeProducts(storage.local().root());
                }
            } finally {
                chunks.release.countDown();
            }
        }
    }

    static CompletableFuture<ModelRenderTargetLoader.LoadResult> load(ModelRenderTargetLoader loader,
        java.util.function.BooleanSupplier cancelled, ClientResourceScheduler.Dispatch dispatch, ModelContent content,
        RenderTargetKey key, boolean builtin, ModelResourceFailures failures) {
        var result = new CompletableFuture<ModelRenderTargetLoader.LoadResult>();
        var stop = loader.load(cancelled, dispatch, content, key, builtin, loader, null, failures, (outcome, error) -> {
            if (error != null)
                result.completeExceptionally(error);
            else if (!result.complete(outcome) && outcome instanceof ModelRenderTargetLoader.LoadResult.Ready ready)
                ready.candidate().close();
        });
        result.whenComplete((outcome, error) -> {
            if (result.isCancelled())
                stop.run();
        });
        return result;
    }

    private static void assertBakeProducts(Path root) throws IOException {
        try (var token = com.elfmcys.ysm.natives.NativeCancellation.create(); var db =
            com.elfmcys.ysm.natives.storage.NativeBakeIndex.openReadOnly(root.resolve("f"), token).orElseThrow()) {
            var rows = com.elfmcys.ysm.model.storage.StorageIndex
                .require(db.pageObjects(java.util.OptionalLong.empty(), token)).rows();
            assertTrue(rows.stream().anyMatch(row -> row.key().partition()
                .kind() == com.elfmcys.ysm.natives.storage.CacheStorageTypes.BakeKind.GEOMETRY));
            var partitions = rows.stream().map(row -> row.key().partition()).filter(
                partition -> partition.kind() == com.elfmcys.ysm.natives.storage.CacheStorageTypes.BakeKind.ANIMATION)
                .toList();
            assertTrue(partitions.stream().anyMatch(partition -> partition.binding().equals("unbound")));
            assertTrue(partitions.stream().anyMatch(partition -> partition.purpose().equals("aot-only-v2")));
        }
    }

    private static long artifacts(Path root, com.elfmcys.ysm.natives.storage.CacheStorageTypes.BakeKind kind)
        throws IOException {
        return com.elfmcys.ysm.model.storage.TestCacheFiles.bakeCount(root, kind);
    }

    private static void assertRejected(ModelRenderTargetLoader.LoadResult.Failed failed) {
        assertEquals(ResourceFailure.Kind.TRANSIENT, failed.failure().kind());
        var cause = assertInstanceOf(AssetLoadException.class, failed.failure().cause());
        assertEquals(AssetLoadException.Reason.ACCESS, cause.reason());
        assertInstanceOf(RejectedExecutionException.class, cause.getCause());
    }

    private static ManagedContainer content() throws Exception {
        return ManagedContainer.openResidentDefault(defaultContainerBytes(),
            new CatalogLocation(CatalogRootKind.BUILTIN, new ModelPath("default")));
    }

    private static SharedArrayBuffer defaultContainerBytes() throws Exception {
        var root = Path.of(Objects
            .requireNonNull(ModelRenderTargetLoaderAdmissionTest.class.getResource("/assets/ysm/builtin/default"))
            .toURI());
        try (var directory = new Directory(root)) {
            return ModelParser.parseBuiltinDefaultMemory(directory).bytes();
        }
    }

    private static ManagedContainer cachedContent(ModelStorageInfra storage, CatalogRootIdentity root,
        ArrayBuffer bytes) throws IOException {
        var binding = storage.binding(root);
        var file = binding.region().root().resolve("default.mxc");
        try (var output = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW)) {
            output.write(bytes.array(), bytes.arrayOffset(), bytes.size());
        }
        var location = root.location(new ModelPath("default.mxc"));
        try (var representation = ManagedContainer.verifyFile(file)) {
            return ManagedContainer
                .openIndexed(new CatalogIndexEntry(representation.identity(), location, file, binding));
        }
    }

    private ModelRenderTargetLoader loader(Path root) {
        return loader(root, false);
    }

    private ModelRenderTargetLoader loader(Path root, boolean pbrTextures) {
        var cache = track(new AtomicSharedCache(root));
        var modules = new RenderTargetExpressionModuleFactory(track(new ExpressionArtifactStore(root, cache)),
            new AnimationInputStore(root, cache), ExpressionHost.create(HostAvailability.none()),
            new ExpressionEngineMetrics());
        return new ModelRenderTargetLoader(new BakedModelCache(root, cache), modules, scheduler,
            new DefaultAnimationRuntime(), pbrTextures);
    }

    private static void writeTextureFixture(Path file) throws IOException {
        try (var writer = new ModelFileWriter();
            var output = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            var uv = textureImage(writer, 0xFFFFFFFF);
            var normal = textureImage(writer, 0xFF8080FF);
            var specular = textureImage(writer, 0xFF808080);
            var shared = PBRTextureSetProto.newBuilder().setUv(uv).setNormal(uv).build();
            var distinct = PBRTextureSetProto.newBuilder().setUv(uv).setNormal(normal).setSpecular(specular)
                .setEmissive(textureImage(writer, 0xFF050709)).build();
            var definition = ModelDataProto.newBuilder().putGeoModels("main", ByteBuffer.wrap(new byte[] {1})).build();
            var target = RenderTargetProto.newBuilder().setTargetId("player").setKind(RenderTargetKind.PLAYER)
                .setBlobId(writer.addProtoBlob(definition, 0))
                .setSettings(ModelSettingsProto.newBuilder().setHeightScale(1).setWidthScale(1).build())
                .setStats(ModelStatsProto.newBuilder().build()).putTextures("first", shared)
                .putTextures("configured", distinct).build();
            var info = InfoProto.newBuilder()
                .setProperties(PropertiesProto.newBuilder().setModelId("hash:" + "13".repeat(32)).build())
                .setSettings(SettingsProto.newBuilder().setDefaultTexture("configured").build()).build();
            writer.setManifest(ManifestProto.newBuilder().addRenderTargets(target).setInfo(info)
                .setCommonAssets(CommonProto.newBuilder().build()).build());
            writer.write(output);
        }
    }

    private static ImageProto textureImage(ModelFileWriter writer, int argb) throws IOException {
        var pixels = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
        pixels.setRGB(0, 0, argb);
        var png = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(pixels, "png", png));
        try (var image = Image.adopt(Image.Format.PNG, 1, 1, ArrayBuffer.borrow(png.toByteArray()).copyNative())) {
            return ImageProto.newBuilder().setBlobId(writer.addImageBlob(image)).setFormat("PNG").setWidth(1)
                .setHeight(1).setFrameCount(1).build();
        }
    }

    private static RenderTargetKey key(ModelRenderTargetLoader loader) {
        return new RenderTargetKey("player", "blue", loader.bakeProfile(),
            loader.expressionBinding(AbstractClientPlayer.class), ModelResourcePurpose.FULL);
    }

    private static ModelContent observed(ModelContent content, ChunkDataSource chunks) {
        return new ModelContent() {
            @Override
            public ContentStorageBinding storageBinding() {
                return content.storageBinding();
            }

            @Override
            public ModelRepresentation representation() {
                return content.representation();
            }

            @Override
            public ChunkDataSource chunks() {
                return chunks;
            }
        };
    }

    private static ModelContent retained(ModelContent content, AtomicReference<ModelContent.PreparationInputs> inputs) {
        return new ModelContent() {
            @Override
            public ModelRepresentation representation() {
                return content.representation();
            }

            @Override
            public ChunkDataSource chunks() {
                return content.chunks();
            }

            @Override
            public PreparationInputs retainPreparationInputs() throws IOException {
                var retained = ModelContent.super.retainPreparationInputs();
                inputs.set(retained);
                return retained;
            }
        };
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }

    private static final class ObservedChunks implements ChunkDataSource {
        private final ChunkDataSource delegate;
        private final boolean gated;
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger reads = new AtomicInteger();
        private final AtomicReference<Thread> producerThread = new AtomicReference<>();
        private volatile AssetLoadException consumerFailure;

        private ObservedChunks(ChunkDataSource delegate, boolean gated) {
            this.delegate = delegate;
            this.gated = gated;
        }

        private void beforeRead() throws IOException {
            if (reads.incrementAndGet() == 1) {
                producerThread.set(Thread.currentThread());
                entered.countDown();
                if (gated)
                    await(release);
            }
            var failure = consumerFailure;
            if (failure != null) {
                throw failure;
            }
        }

        @Override
        public SharedBuffer readPayload(AssetContainerView.ChunkInfo chunk, BufferType type) throws IOException {
            beforeRead();
            return delegate.readPayload(chunk, type);
        }

        @Override
        public SharedBuffer readStoredVerified(AssetContainerView.ChunkInfo chunk, BufferType type) throws IOException {
            beforeRead();
            return delegate.readStoredVerified(chunk, type);
        }
    }
}
