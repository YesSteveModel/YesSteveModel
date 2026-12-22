package com.elfmcys.ysm.model.service;

import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelRepresentation;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexSnapshot;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.selection.ClientSelectionOwner;
import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.model.session.client.RemoteCatalogActivation;
import com.elfmcys.ysm.model.session.client.RemoteMetadataStore;
import com.elfmcys.ysm.model.session.client.state.ActivationSnapshot;
import com.elfmcys.ysm.model.storage.NamedRoamingSnapshot;
import com.elfmcys.ysm.model.storage.PreferenceTestDriver;
import com.elfmcys.ysm.network.forge.ClientSessionWireProbe;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.network.protocol.ProtocolMessages;
import com.elfmcys.ysm.proto.network.MissingPreviewQueryProto;
import com.elfmcys.ysm.proto.network.CatalogCollectionOperationProto;
import com.elfmcys.ysm.proto.network.CatalogPublicationProto;
import com.elfmcys.ysm.proto.network.CollectionOperationType;
import com.elfmcys.ysm.proto.network.GrantCollectionOperationProto;
import com.elfmcys.ysm.proto.network.ResourceTransferCancelProto;
import com.elfmcys.ysm.proto.network.SelectionChangeProto;
import com.elfmcys.ysm.proto.network.SessionDecision;
import com.elfmcys.ysm.proto.network.SessionDeltaFragmentProto;
import com.elfmcys.ysm.proto.network.SessionResponseProto;
import com.elfmcys.ysm.proto.network.SwingHandRequestProto;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import com.elfmcys.ysm.network.forge.ConnectionDownloadProbe;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import com.elfmcys.ysm.buffer.SharedBuffer;
import static com.elfmcys.ysm.testutil.DerivedStorageTestScope.track;

import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator;
import com.elfmcys.ysm.client.demand.ClientDemandResources;
import com.elfmcys.ysm.client.demand.ModelResourceDemand;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.expression.aot.ExpressionEngineMetrics;
import com.elfmcys.ysm.expression.aot.RenderTargetExpressionModuleFactory;
import com.elfmcys.ysm.expression.aot.ExpressionArtifactStore;
import com.elfmcys.ysm.model.resource.client.render.AnimationInputStore;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.HostAvailability;
import com.elfmcys.ysm.expression.host.ExpressionBinding;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.schema.file.ChunkDataSource;
import com.elfmcys.ysm.format.schema.model.ModelFileView;
import com.elfmcys.ysm.format.schema.model.RenderTargetChunkPlan;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.ModelSystem;
import com.elfmcys.ysm.model.catalog.ReloadableModelCatalog;
import com.elfmcys.ysm.model.catalog.builtin.BuiltinModelCatalog;
import com.elfmcys.ysm.model.catalog.builtin.BuiltinModelIndex;
import com.elfmcys.ysm.model.catalog.builtin.BuiltinModelMaterializer;
import com.elfmcys.ysm.model.session.client.ClientCatalogProjection;
import com.elfmcys.ysm.model.session.client.ClientCatalogSnapshot;
import com.elfmcys.ysm.model.catalog.content.CatalogContentBinding;
import com.elfmcys.ysm.model.catalog.content.DefaultAnimationKey;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.catalog.source.ModelCatalogSource;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.domain.RenderTargetIds;
import com.elfmcys.ysm.model.resource.RuntimeContentStore;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.ClientModelRenderTargetManager;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.PlayerModelResources;
import com.elfmcys.ysm.model.resource.client.RenderTargetResources;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.model.resource.client.asset.ClientAssetRepository;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelStore;
import com.elfmcys.ysm.model.resource.client.remote.RemoteUsageProbe;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkModelFixture;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelContent;
import com.elfmcys.ysm.model.resource.client.render.BakedModelCache;
import com.elfmcys.ysm.model.resource.client.render.DefaultAnimationRuntime;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.model.session.client.state.PublicationEntry;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.model.resource.client.render.ModelRenderTargetLoader;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.storage.ModelStorageInfra;
import com.elfmcys.ysm.model.storage.PlayerPreferences.LocalSelection;
import com.elfmcys.ysm.natives.storage.StorageResult;
import com.elfmcys.ysm.util.UnsafeUtil;
import com.electronwill.nightconfig.core.CommentedConfig;
import com.elfmcys.ysm.network.session.SessionMode;
import java.io.IOException;
import java.lang.ref.Cleaner;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import net.minecraft.client.player.AbstractClientPlayer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientModelBootstrapTest {
    @TempDir
    static Path fixtureTemp;

    @TempDir
    Path temp;

    private static Path defaultContainer;
    private static ManagedContainer defaultFixture;
    private static BuiltinModelIndex defaultContract;

    @BeforeAll
    static void createDefaultFixture() throws Exception {
        if (ClientConfig.MODEL_RETENTION_COUNT == null)
            ClientConfig.init().setConfig(CommentedConfig.inMemory());
        var manifest = ClientModelBootstrapTest.class.getResource("/assets/ysm/builtin/default/ysm.json");
        var source = Path.of(Objects.requireNonNull(manifest).toURI()).getParent();
        try (var directory = new Directory(source)) {
            defaultContainer =
                ModelParser.parseBuiltinDefault(directory, Files.createDirectories(fixtureTemp.resolve("model")));
        }
        defaultFixture = ManagedContainer.openResidentDefault(Files.readAllBytes(defaultContainer), defaultLocation());
        var materialized = BuiltinModelMaterializer.materialize(defaultFixture);
        defaultContract = BuiltinModelIndex.of(Map.of(new ModelPath("default"), materialized.modelHash()),
            materialized.animationHashes(), Map.of());
    }

    @AfterEach
    void clearServiceReference() {
        var current = ClientModelService.current().orElse(null);
        setInstance(null);
        if (current != null) {
            current.close();
        }
    }

    @Test
    void explicitlyInjectedSystemsKeepIndependentDirectoryLayouts() throws Exception {
        try (var first = BootstrapFixture.open(temp.resolve("first"), Stage.SUCCESS);
            var second = BootstrapFixture.open(temp.resolve("second"), Stage.SUCCESS)) {
            assertNotSame(first.system.paths(), second.system.paths());
            assertEquals(temp.resolve("first/ysm/cache"), first.system.storage().local().root());
            assertEquals(temp.resolve("second/ysm/cache"), second.system.storage().local().root());
            assertEquals(temp.resolve("first/ysm/model"), first.system.paths().modelsRoot());
            assertEquals(temp.resolve("second/ysm/model"), second.system.paths().modelsRoot());
        }
    }

    @Test
    void playerPersistencePruneAndUsageWithPublishedClient() throws Exception {
        var models =
            new ModelCatalogSource(CatalogRootKind.MODELS, Files.createDirectories(temp.resolve("ysm/model")), true);
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS, ignored -> {
        }, models)) {
            var service = ClientModelService.publishRequired(() -> fixture.service, ignored -> fixture.required.join(),
                fixture.system::attachClientRuntime, ClientModelBootstrapTest::setInstance,
                fixture.system.catalog()::activate);
            fixture.finishCatalog();
            var storage = fixture.system.storage();
            var container = new Hash256(new byte[32]);
            var player = UUID.randomUUID();
            // Startup may hand off AOT persistence after its required targets become ready.
            com.elfmcys.ysm.testutil.DerivedStorageTestScope.drain();
            for (var region : storage.regions())
                region.cache().derivedWork().awaitIdle();
            storage.databaseWork().awaitIdle();
            assertPublishedClient(service);
            exerciseClientStorage(storage, player, container);
            verifyClientStorage(storage, player, container);
        }
    }

    private static void assertPublishedClient(ClientModelService service) {
        assertSame(service, ClientModelService.current().orElseThrow());
    }

    private static void exerciseClientStorage(ModelStorageInfra storage, UUID player, Hash256 container)
        throws Exception {
        var cleared = storage.preferences().clearRoaming(player, PublishedModelId.INTRINSIC_DEFAULT);
        storage.remote().delivered(container, 37);
        storage.tick(TimeUnit.SECONDS.toNanos(1));
        storage.databaseWork().awaitIdle();
        assertTrue(cleared.poll().committed());
        var region = storage.local();
        var scopes = Set.of(storage.scopes().get(0).indexes().key());
        var reclaimed = region.consumers()
            .cleanup(() -> region.pruner().prune(scopes, com.elfmcys.ysm.model.storage.CachePruner.Scope.LOCAL), null);
        assertTrue(Objects.requireNonNull(reclaimed).completed());
    }

    private static void verifyClientStorage(ModelStorageInfra storage, UUID player, Hash256 container)
        throws Exception {
        var read = storage.preferences().readRoaming(player, PublishedModelId.INTRINSIC_DEFAULT, Set.of());
        storage.tick(TimeUnit.SECONDS.toNanos(2));
        storage.databaseWork().awaitIdle();
        assertEquals(0, read.poll().result().rows().get(0).names().length);
        var usage = storage.remote().cache().remoteIndex().execute((db, token) -> db.readUsage(container, token));
        assertEquals(List.of(37L), usage.rows());
    }

    @Test
    void completeRequiredPreparationPrecedesEveryExternalServiceReference() throws Exception {
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS)) {
            var requiredComplete = new AtomicBoolean();
            var ownerAttached = new AtomicBoolean();
            var result = ClientModelService.publishRequired(() -> fixture.service, service -> {
                assertExternalReferencesEmpty();
                fixture.required.join();
                assertSame(fixture.manager.defaultRenderTarget(), service.defaultRenderTarget());
                assertTrue(service.catalog().models().isEmpty());
                assertTrue(service.catalog().find(PublishedModelId.INTRINSIC_DEFAULT).isPresent());
                requiredComplete.set(true);
            }, service -> {
                assertExternalReferencesEmpty();
                assertTrue(requiredComplete.get());
                fixture.system.attachClientRuntime(service);
                ownerAttached.set(true);
            }, service -> {
                assertExternalReferencesEmpty();
                assertTrue(requiredComplete.get());
                assertTrue(ownerAttached.get());
                setInstance(service);
            }, () -> {
                assertTrue(requiredComplete.get());
                assertSame(fixture.service, ClientModelService.instance());
                fixture.system.catalog().activate();
            });

            assertSame(fixture.service, result);
            assertSame(result, field(fixture.system, "clientRuntime"));
            assertSame(result, ClientModelService.current().orElseThrow());
            assertSame(result, ClientModelService.instance());
            assertSame(fixture.manager.defaultRenderTarget(), result.defaultRenderTarget());
            assertEquals(fixture.requiredTargetCount, fixture.specializations.size());
            assertTrue(
                fixture.specializations.stream().allMatch(value -> value.bindingPlan().subjectAccessor().isPresent()));
            int prepared = fixture.specializations.size();
            var counts = fixture.metrics.snapshot();
            assertEquals(fixture.requiredSetCount,
                counts.stageCalls(dev.semaweave.compilation.EngineMetrics.Stage.SEMANTIC_ANALYSIS));
            assertEquals(fixture.requiredSetCount,
                counts.stageCalls(dev.semaweave.compilation.EngineMetrics.Stage.BACKEND_COMPILATION));
            assertEquals(fixture.requiredSetCount,
                counts.stageCalls(dev.semaweave.compilation.EngineMetrics.Stage.MODULE_LOAD));
            assertEquals(fixture.requiredSetCount, counts.portableProgramDecodes());
            var resident = (ManagedContainer)fixture.service.catalog().catalog().intrinsicDefault().binding().content();
            setField(resident, "chunks", new FailingChunks(AssetLoadException.access("post-startup source blocked")));
            for (var target : defaultFixture.view().getRenderTargets()) {
                var expectedRoot = RenderTargetIds.PLAYER.equals(target.id()) ? LivingEntity.class : null;
                for (var texture : target.getTextureNames()) {
                    for (var purpose : com.elfmcys.ysm.model.resource.client.ModelResourcePurpose.values()) {
                        var request = fixture.manager.request(PublishedModelId.INTRINSIC_DEFAULT, target.id(), texture,
                            purpose, null);
                        assertEquals(com.elfmcys.ysm.model.resource.client.ModelResourcePurpose.FULL,
                            request.purpose());
                        assertEquals(expectedRoot,
                            request.expressionBinding().bindingPlan().rootSubjectType().orElse(null));
                        assertTrue(fixture.specializations.stream()
                            .anyMatch(binding -> binding == request.expressionBinding()));
                        try (var lease = fixture.manager.getOrStart(request)) {
                            assertInstanceOf(com.elfmcys.ysm.model.resource.client.AcquireResult.Ready.class,
                                lease.poll());
                        }
                        try (var lease = fixture.manager.getOrStartOffline(request)) {
                            assertTrue(lease.isCurrent(request));
                        }
                    }
                }
            }
            assertTrue(
                fixture.manager.findReady(fixture.manager.request(resident.modelId(), "player", "default")).isEmpty());
            assertEquals(prepared, fixture.specializations.size());
            assertEquals(counts.stageCalls(dev.semaweave.compilation.EngineMetrics.Stage.MODULE_LOAD),
                fixture.metrics.snapshot().stageCalls(dev.semaweave.compilation.EngineMetrics.Stage.MODULE_LOAD));
            fixture.close();
        }
    }

    @Test
    void realDefaultSourceAlsoEntersTheOrdinaryCatalogLifecycle() throws Exception {
        var source = Path.of(getClass().getResource("/assets/ysm/builtin/default/ysm.json").toURI()).getParent();
        var builtinRoot = Files.createDirectories(temp.resolve("builtin"));
        org.apache.commons.io.FileUtils.copyDirectory(source.toFile(), builtinRoot.resolve("default").toFile());
        try (var storage = BootstrapFixture.storage(temp.resolve("ysm/cache"));
            var builtins = BuiltinModelCatalog.open(defaultContract, builtinRoot);
            var catalog = new ReloadableModelCatalog(storage,
                List.of(new ModelCatalogSource(CatalogRootKind.BUILTIN, builtinRoot, false)), builtins)) {
            var required = catalog.current().intrinsicDefault();
            assertTrue(catalog.current().byModelId().isEmpty());
            catalog.activate();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (catalog.busy() && System.nanoTime() < deadline) {
                catalog.tick();
                Thread.sleep(1);
            }
            assertFalse(catalog.busy());
            assertEquals(0, catalog.current().report().errorCount());
            assertEquals(1, catalog.current().byModelId().size());
            var ordinary = catalog.current().byModelId().get(defaultFixture.modelId());
            assertEquals("builtin:default", ordinary.location().value());
            assertNotSame(required.binding().content(), ordinary.binding().content());
            assertSame(required, catalog.current().intrinsicDefault());
            var reload = catalog.reload();
            while (!reload.isDone() && System.nanoTime() < deadline) {
                catalog.tick();
                Thread.sleep(1);
            }
            assertTrue(reload.isDone());
            assertSame(required, catalog.current().intrinsicDefault());
            assertEquals(1, catalog.current().byModelId().size());
        }
    }

    @Test
    void startupInputsUseLocalPublicationBufferedPreferencesAndFullBackgroundPlayerResources() throws Exception {
        var source = Path.of(getClass().getResource("/assets/ysm/builtin/default/ysm.json").toURI()).getParent();
        var builtinRoot = Files.createDirectories(temp.resolve("builtin"));
        org.apache.commons.io.FileUtils.copyDirectory(source.toFile(), builtinRoot.resolve("default").toFile());
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS, ignored -> {
        }, new ModelCatalogSource(CatalogRootKind.BUILTIN, builtinRoot, false))) {
            fixture.required.join();
            var local = fixture.system.catalog();
            var preferences = fixture.system.storage().preferences();
            var projection = fixture.service.catalogProjection();
            var inputs = new StartupModelWarmup.ClientInputs(local, preferences, projection, fixture.manager,
                RuntimeTrace.client().context());
            var notifications = new AtomicInteger();
            try (var subscription = inputs.subscribe(notifications::incrementAndGet)) {
                assertEquals(1, notifications.get());
                var session = new com.elfmcys.ysm.model.session.client.ClientModelSession(
                    com.elfmcys.ysm.network.session.SessionMode.AUTO, true, local::current);
                session.onServerHello(com.elfmcys.ysm.network.protocol.ProtocolVersion.CURRENT, false);
                session.commitAcceptedSession();
                projection.adopt(session);
                local.activate();
                fixture.finishCatalog();
                assertEquals(0, inputs.catalog().report().errorCount(), inputs.catalog().report().errors().toString());
                var modelId = inputs.catalog().resolve(CatalogLocation.BUILTIN_DEFAULT).orElseThrow();
                assertEquals(defaultFixture.modelId(), modelId);
                var identity = PublishedModelId.model(modelId);
                var ordinary = inputs.catalog().byModelId().get(modelId);
                assertTrue(notifications.get() > 1);
                assertEquals(CatalogLocation.BUILTIN_DEFAULT, ordinary.location());
                assertTrue(projection.snapshot().find(identity).isEmpty());
                assertNull(inputs.acquire(new LocalSelection(identity, ""), new Object()));
                assertEquals(0, fixture.manager.loadingCount());

                var player = UUID.fromString("4e769875-2df4-40aa-a938-48505b09c6ef");
                var saved = new LocalSelection(identity, "saved-texture-intent");
                var write = preferences.writeSelection(player, saved);
                assertNull(write.poll());
                try (var query = inputs.readSelection(player)) {
                    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (query.poll() == null && System.nanoTime() < deadline) {
                        fixture.system.storage().tick(System.nanoTime());
                        Thread.sleep(1);
                    }
                    var completion = Objects.requireNonNull(query.poll(), "Preference read did not finish");
                    assertFalse(completion.closed());
                    assertNull(completion.failure());
                    assertEquals(List.of(saved), completion.result().rows());
                }

                var denied = new PublicationEntry(ordinary.binding().content().representation().identity(),
                    ordinary.entry().path(), CatalogAccess.PUBLIC, false);
                var publication = new RemotePublicationSnapshot(List.of(denied), Set.of(), List.of(), Map.of());
                session.publishFull(publication);
                session.publishActivation(
                    new com.elfmcys.ysm.model.session.client.state.ActivationSnapshot(publication, Map.of(modelId,
                        new com.elfmcys.ysm.model.session.client.state.ActivationSnapshot.Ready(denied, ordinary))));
                projection.adopt(session);
                assertTrue(projection.snapshot().find(identity).orElseThrow().hasLocalSource());
                assertNull(inputs.acquire(saved, new Object()));
                assertEquals(0, fixture.manager.loadingCount());
                session.close();
                projection.adopt(null);
                assertSame(local.current(), projection.snapshot().catalog());

                var expected = fixture.manager.request(identity, RenderTargetIds.PLAYER, saved.texture(),
                    ModelResourcePurpose.FULL, AbstractClientPlayer.class);
                var selected = fixture.manager.request(identity, RenderTargetIds.PLAYER, "", ModelResourcePurpose.FULL,
                    AbstractClientPlayer.class);
                assertFalse(fixture.manager.hasExactReady(selected));
                assertTrue(fixture.manager.findReady(expected).isEmpty());
                var warmupOwner = new Object();
                try (var lease = Objects.requireNonNull(inputs.acquire(saved, warmupOwner))) {
                    var actual = (ResourceRequest)field(lease, "originalRequest");
                    assertEquals(expected, actual);
                    assertEquals(AbstractClientPlayer.class,
                        actual.expressionBinding().bindingPlan().rootSubjectType().orElseThrow());
                    var flight = field(field(lease, "state"), "flight");
                    assertEquals(WorkPriority.BACKGROUND,
                        ((ClientResourceScheduler.Dispatch)field(flight, "dispatch")).priority());
                    var resourceSession = fixture.manager.beginSession(warmupOwner, false);
                    try (var playerUse = fixture.manager.getOrStart(expected, WorkPriority.LOCAL_PLAYER)) {
                        assertSame(flight, field(field(playerUse, "state"), "flight"));
                        assertEquals(WorkPriority.LOCAL_PLAYER,
                            ((ClientResourceScheduler.Dispatch)field(flight, "dispatch")).priority());
                        assertEquals(1, fixture.manager.loadingCount());
                        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                        while (lease.poll() instanceof AcquireResult.Pending && System.nanoTime() < deadline) {
                            fixture.manager.tick();
                            Thread.sleep(1);
                        }
                        var ready = assertInstanceOf(AcquireResult.Ready.class, lease.poll());
                        assertEquals(identity, ready.target().publishedId());
                        assertNotSame(fixture.manager.defaultRenderTarget(), ready.target());
                        assertTrue(fixture.manager.hasExactReady(selected));
                        assertSame(ready.target(),
                            assertInstanceOf(AcquireResult.Ready.class, playerUse.poll()).target());
                    } finally {
                        fixture.manager.disconnect(resourceSession);
                    }
                }
                fixture.manager.tick();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"true,false,false", "true,false,true", "true,true,true", "false,false,true", "false,true,true"})
    void selectionReadyProbeRecordsRemoteUsageOnlyAfterIndependentDelivery(boolean inFlight, boolean online,
        boolean consume) throws Exception {
        var usageRoot = temp.resolve("usage");
        var identity = defaultFixture.representation().identity();
        var otherManifest = RemoteChunkModelFixture.rename(defaultFixture.modelFile().getManifest(), "cache/source-a");
        var other =
            RemoteChunkModelFixture.write(defaultFixture, temp.resolve("source-a.ysgp"), otherManifest, Map.of());
        final Hash256 previousContainer;
        var retention = ClientConfig.MODEL_RETENTION_COUNT;
        var previousLimit = retention.get();
        retention.set(0);
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS); var usage = new RemoteUsageProbe(usageRoot);
            var store = usage.openStore(); var wire = new ClientSessionWireProbe();
            var otherMetadata = other.representation()) {
            var otherIdentity = otherMetadata.identity();
            previousContainer = otherIdentity.containerId();
            assertNotEquals(identity.modelId(), otherIdentity.modelId());
            assertNotEquals(identity.containerId(), previousContainer);
            fixture.required.join();
            var service = fixture.service;
            service.beginConnection(wire.connection, SessionMode.AUTO, true, false);
            var scope = service.connectionScope();
            var session = scope.session();
            var source = fixture.builtins.defaultContent();
            var representation = source.representation();
            var remoteA = store.commitMetadataPrefix(otherIdentity, otherMetadata.metadataPrefix().orElseThrow());
            usage.seed(previousContainer, 11);
            usage.seed(identity.containerId(), 22);
            var aPublication = publishRemoteTarget(service, session, remoteA);
            var aMember = aPublication.entries().get(otherIdentity.modelId());
            var aReady = session.activationSnapshot().orElseThrow().entries().get(otherIdentity.modelId());
            var bLocation = new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("receiver-b"));
            var member =
                new PublicationEntry(identity, new HierarchyPath(bLocation.value()), CatalogAccess.PUBLIC, true);
            var publication = new RemotePublicationSnapshot(List.of(aMember, member), Set.of(), List.of(), Map.of());
            session.publishPublication(publication);
            service.catalogProjection().adopt(session);
            var host = new MinecraftSelectionHost(service, session, ignored -> false);
            var target = new SelectionTarget(identity.modelId(), "");
            var request = service.resourceRequest(identity.modelId(), RenderTargetIds.PLAYER, "",
                ModelResourcePurpose.FULL, null);
            var texture = ClientModelRenderTargetManager
                .resolveEffectiveKey(representation.view().getManifest(), request).selectedTexture();
            var player = representation.view().getPlayer();
            var sharedId = player.textureDescriptor(texture).uv().blobId();
            var bChunk = representation.view().getFileView().blobChunkInfo(sharedId);
            var aChunk = otherMetadata.view().getFileView().blobChunkInfo(sharedId);
            var bytesFromA = other.chunks().readStoredVerifiedBytes(aChunk);
            assertArrayEquals(source.chunks().readStoredVerifiedBytes(bChunk), bytesFromA);
            for (var chunk : RenderTargetChunkPlan.chunks(representation.view(), RenderTargetIds.PLAYER, texture)) {
                if (!chunk.equals(bChunk))
                    store.publishChunk(chunk, source.chunks().readStoredVerified(chunk, BufferType.ARRAY));
            }
            usage.awaitWrites();
            try (var hold = usage.holdWrites(); var link = wire.openChunkLink()) {
                var aProbe = remoteA.probeTarget(RenderTargetIds.PLAYER,
                    otherMetadata.view().getPlayer().textureDescriptor(texture), () -> false, false);
                assertEquals(List.of(aChunk), aProbe.missing());
                var filled = new CompletableFuture<RemoteModelContent>();
                aProbe.fetch(link, Runnable::run, () -> false, (prepared, failure) -> {
                    if (failure == null)
                        filled.complete(prepared);
                    else
                        filled.completeExceptionally(failure);
                });
                var aRequest = wire.expectOrdinaryChunkRequest(otherIdentity, aChunk);
                link.reply(aRequest, aChunk.type(), bytesFromA);
                assertArrayEquals(bytesFromA, filled.get(2, TimeUnit.SECONDS).chunks().readStoredVerifiedBytes(aChunk));
                if (!inFlight) {
                    hold.close();
                    usage.awaitWrites();
                }
                try (var disk = usage.openStore()) {
                    var diskA = disk.openContent(otherIdentity);
                    try (var diskMetadata = diskA.representation()) {
                        assertEquals(inFlight ? List.of(aChunk) : List.of(),
                            diskA
                                .probeTarget(RenderTargetIds.PLAYER,
                                    diskMetadata.view().getPlayer().textureDescriptor(texture), () -> false, false)
                                .missing());
                    }
                }
                assertTrue(store.probeMetadata(identity).isEmpty());
                assertInstanceOf(ActivationSnapshot.Pending.class,
                    session.activationSnapshot().orElseThrow().entries().get(identity.modelId()));
                try (var pending = service.getOrStartOffline(request)) {
                    assertInstanceOf(AcquireResult.Missing.class, pending.poll());
                }
                scope.tick();
                wire.noOutbound();

                var remote = store.commitMetadataPrefix(identity, representation.metadataPrefix().orElseThrow());
                var bRecord = new CatalogRecord(bLocation, new CatalogContentBinding(identity.modelId(), remote));
                session.publishActivation(new ActivationSnapshot(publication, Map.of(otherIdentity.modelId(), aReady,
                    identity.modelId(), new ActivationSnapshot.Ready(member, bRecord))));
                service.catalogProjection().adopt(session);
                assertFalse(host.fullReady(target));
                var denied = new PublicationEntry(identity, member.path(), member.access(), false);
                var deniedPublication =
                    new RemotePublicationSnapshot(List.of(aMember, denied), Set.of(), List.of(), Map.of());
                session.publishPublication(deniedPublication);
                service.catalogProjection().adopt(session);
                assertFalse(service.permitsAcquisition(request));
                assertThrows(IllegalStateException.class, () -> service.getOrStart(request));
                try (var deniedOffline = service.getOrStartOffline(request)) {
                    assertInstanceOf(AcquireResult.Missing.class, deniedOffline.poll());
                }
                assertTrue(service.findReady(request).isEmpty());
                assertEquals(List.of(22L), usage.usage(identity.containerId()));
                scope.tick();
                wire.noOutbound();
                session.publishPublication(publication);
                service.catalogProjection().adopt(session);
                try (var lease = online ? service.getOrStart(request) : service.getOrStartOffline(request)) {
                    awaitTargetCompletion(fixture.manager);
                    scope.tick();
                    wire.noOutbound();
                    assertTrue(host.fullReady(target));
                    assertTrue(host.fullReady(new SelectionTarget(identity.modelId(), texture)));
                    assertTrue(representation.view().getPlayer().getTextureNames().contains("blue"));
                    assertFalse(host.fullReady(new SelectionTarget(identity.modelId(), "blue")));
                    assertFalse(host.fullReady(new SelectionTarget(identity.modelId(), "absent")));
                    var absent = fixture.manager.request(identity.modelId(), RenderTargetIds.PLAYER, "absent");
                    var cold = fixture.manager.request(identity.modelId(), RenderTargetIds.PLAYER, "blue");
                    var named = fixture.manager.request(identity.modelId(), RenderTargetIds.PLAYER, texture);
                    var ready = assertInstanceOf(AcquireResult.Ready.class, lease.poll()).target();
                    assertTrue(service.findReady(absent).isEmpty());
                    assertTrue(service.findReady(cold).isEmpty());
                    try (var exact = service.findReady(named).orElseThrow();
                        var fallback = service.findReadyForEntity(absent).orElseThrow()) {
                        assertSame(ready, assertInstanceOf(AcquireResult.Ready.class, exact.poll()).target());
                        assertSame(ready, assertInstanceOf(AcquireResult.Ready.class, fallback.poll()).target());
                        assertTrue(exact.isCurrent(request));
                        assertFalse(exact.isCurrent(absent));
                        assertFalse(exact.isCurrent(cold));
                        assertTrue(fallback.isCurrent(absent));

                        session.publishPublication(deniedPublication);
                        service.catalogProjection().adopt(session);
                        assertFalse(host.fullReady(target));
                        assertTrue(service.findReady(request).isEmpty());
                        assertFalse(exact.isCurrent(request));
                        session.publishPublication(publication);
                        service.catalogProjection().adopt(session);
                        assertTrue(host.fullReady(target));
                    }
                    try (var receiver = service.findReady(request).orElseThrow()) {
                        assertNotSame(lease, receiver);
                        lease.close();
                        fixture.manager.tick();
                        assertTrue(host.fullReady(target));
                        assertSame(ready, assertInstanceOf(AcquireResult.Ready.class, receiver.poll()).target());
                        assertEquals(List.of(22L), usage.usage(identity.containerId()));
                        if (consume) {
                            usage.setClock(125);
                            receiver.recordDelivery();
                            usage.setClock(250);
                            receiver.recordDelivery();
                        }
                    }
                }
            }
            fixture.manager.tick();
            assertFalse(host.fullReady(target));
            assertTrue(service.findReady(request).isEmpty());
            assertEquals(List.of(consume ? 125L : 22L), usage.usage(identity.containerId()));
        } finally {
            retention.set(previousLimit);
        }
        assertEquals(List.of(11L), RemoteUsageProbe.reopenedUsage(usageRoot, previousContainer));
        assertEquals(List.of(consume ? 125L : 22L), RemoteUsageProbe.reopenedUsage(usageRoot, identity.containerId()));
    }

    @ParameterizedTest
    @CsvSource({"model, false, false", "model, false, true", "model, true, false", "model, true, true",
        "texture, false, false", "texture, false, true", "texture, true, false", "texture, true, true"})
    void pagePreparationCanFinishWithoutRecordingUsage(String pageKind, boolean automatic, boolean closeEarly)
        throws Exception {
        var usageRoot = temp.resolve("usage");
        var container = defaultFixture.representation().containerId();
        var retention = ClientConfig.MODEL_RETENTION_COUNT;
        var previousLimit = retention.get();
        retention.set(1);
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS); var usage = new RemoteUsageProbe(usageRoot);
            var store = usage.openStore(); var wire = new ClientSessionWireProbe()) {
            fixture.required.join();
            var service = fixture.service;
            service.beginConnection(wire.connection, SessionMode.AUTO, true, false);
            var source = fixture.builtins.defaultContent();
            var representation = source.representation();
            var identity = representation.identity();
            var remote = store.commitMetadataPrefix(identity, representation.metadataPrefix().orElseThrow());
            usage.seed(container, 22);
            publishRemoteTarget(service, service.connectionScope().session(), remote);
            for (var chunk : RenderTargetChunkPlan.chunks(representation.view(), RenderTargetIds.PLAYER, "default"))
                store.publishChunk(chunk, source.chunks().readStoredVerified(chunk, BufferType.ARRAY));
            usage.awaitWrites();

            var texture = pageKind.equals("model") ? "" : "default";
            var target = new SelectionTarget(identity.modelId(), texture);
            var clock = new AtomicLong();
            try (
                var demands =
                    new ClientDemandCoordinator(clock::get, new ClientDemandResources(service), () -> automatic);
                var page = demands.openPage(pageKind)) {
                var card = new ClientDemandCoordinator.CardDisplay() {
                    @Override
                    public void activate(ModelResourceDemand.Mode mode) {}

                    @Override
                    public void deactivate() {}

                    @Override
                    public boolean hasInstallation() {
                        return false;
                    }
                };
                page.card(card, target, automatic);
                if (!automatic) {
                    page.pointer(target);
                    clock.set(300);
                }
                demands.tick();
                assertEquals(1, fixture.manager.loadingCount());
                page.removeCard(card);
                if (closeEarly)
                    page.close();
                awaitTargetCompletion(fixture.manager);
                demands.tick();
                var request = service.resourceRequest(identity.modelId(), RenderTargetIds.PLAYER, texture,
                    ModelResourcePurpose.GUI, null);
                assertEquals(!closeEarly, fixture.manager.hasExactReady(request));
            }
            assertEquals(List.of(22L), usage.usage(container));
        } finally {
            retention.set(previousLimit);
        }
        assertEquals(List.of(22L), RemoteUsageProbe.reopenedUsage(usageRoot, container));
    }

    private static RemotePublicationSnapshot publishRemoteTarget(ClientModelService service, ClientModelSession session,
        ModelContent remote) {
        var identity = remote.representation().identity();
        var location = new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("ready"));
        var member = new PublicationEntry(identity, new HierarchyPath(location.value()), CatalogAccess.PUBLIC, true);
        var publication = new RemotePublicationSnapshot(List.of(member), Set.of(), List.of(), Map.of());
        var record = new CatalogRecord(location, new CatalogContentBinding(identity.modelId(), remote));
        session.onServerHello(ProtocolVersion.CURRENT, true);
        session.commitAcceptedSession();
        session.publishFull(publication);
        session.publishActivation(new ActivationSnapshot(publication,
            Map.of(identity.modelId(), new ActivationSnapshot.Ready(member, record))));
        service.catalogProjection().adopt(session);
        return publication;
    }

    private static void awaitTargetCompletion(ClientModelRenderTargetManager manager) throws Exception {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (manager.loadingCount() != 0 && System.nanoTime() < deadline) {
            manager.tick();
            Thread.sleep(1);
        }
        assertEquals(0, manager.loadingCount(), "Resource preparation did not finish");
    }

    @Test
    void guiDeliveryMatchesTheManifestDefaultAndRejectsAnAbsentExplicitTexture() throws Exception {
        var source = Path.of(getClass().getResource("/assets/ysm/builtin/default/ysm.json").toURI()).getParent();
        var builtinRoot = Files.createDirectories(temp.resolve("builtin"));
        org.apache.commons.io.FileUtils.copyDirectory(source.toFile(), builtinRoot.resolve("default").toFile());
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS, ignored -> {
        }, new ModelCatalogSource(CatalogRootKind.BUILTIN, builtinRoot, false))) {
            fixture.required.join();
            var local = fixture.system.catalog();
            local.activate();
            fixture.finishCatalog();
            fixture.service.catalogProjection().adopt(null);
            var id = local.current().resolve(CatalogLocation.BUILTIN_DEFAULT).orElseThrow();
            var manager = fixture.manager;
            var implicit = manager.request(id, RenderTargetIds.PLAYER, "", ModelResourcePurpose.GUI, null);
            var named = manager.request(id, RenderTargetIds.PLAYER, "default", ModelResourcePurpose.GUI, null);
            var absent = manager.request(id, RenderTargetIds.PLAYER, "missing", ModelResourcePurpose.GUI, null);
            var other = manager.request(id, RenderTargetIds.PLAYER, "blue", ModelResourcePurpose.GUI, null);
            try (var initial = manager.getOrStartOffline(implicit)) {
                var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (manager.loadingCount() != 0 && System.nanoTime() < deadline) {
                    manager.tick();
                    Thread.sleep(1);
                }
                var installed = assertInstanceOf(AcquireResult.Ready.class, initial.poll()).target();
                try (var exact = manager.findReady(named).orElseThrow()) {
                    assertSame(installed, assertInstanceOf(AcquireResult.Ready.class, exact.poll()).target());
                }
                assertTrue(manager.findReady(other).isEmpty());
                assertTrue(manager.findReady(absent).isEmpty());
                try (var offline = manager.getOrStartOffline(absent); var online = manager.getOrStart(absent)) {
                    assertInstanceOf(AcquireResult.Missing.class, offline.poll());
                    assertInstanceOf(AcquireResult.Missing.class, online.poll());
                }
                assertEquals(0, manager.loadingCount());
            }
        }
    }

    @Test
    void catalogAdoptionAndWarmupNotificationsUseTheirOwnWriteWindows() throws Exception {
        var builtin = Path.of(getClass().getResource("/assets/ysm/builtin/default/ysm.json").toURI()).getParent();
        var ordinary = Path.of(getClass().getResource("/assets/ysm/builtin/misc/1_alex/ysm.json").toURI()).getParent();
        var builtinRoot = Files.createDirectories(temp.resolve("builtin"));
        var modelsRoot = Files.createDirectories(temp.resolve("ysm/model"));
        var listed = modelsRoot.resolve("avatar");
        var unlisted = temp.resolve("unlisted-avatar");
        var unlistedBuiltin = temp.resolve("unlisted-default");
        org.apache.commons.io.FileUtils.copyDirectory(builtin.toFile(), unlistedBuiltin.toFile());
        org.apache.commons.io.FileUtils.copyDirectory(ordinary.toFile(), listed.toFile());
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS, ignored -> {
        }, new ModelCatalogSource(CatalogRootKind.BUILTIN, builtinRoot, false),
            new ModelCatalogSource(CatalogRootKind.MODELS, modelsRoot, true))) {
            fixture.required.join();
            var service = fixture.service;
            var local = fixture.system.catalog();
            var projection = service.catalogProjection();
            assertSame(local.current(), service.catalog().catalog());
            assertTrue(service.catalog().models().isEmpty());
            exerciseCatalogWarmup(fixture, builtinRoot.resolve("default"), unlistedBuiltin);
            assertSame(local.current(), service.catalog().catalog());
            var id = local.current().resolve(new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("avatar")))
                .orElseThrow();
            var menuMember = Objects.requireNonNull(projection.member(id));

            var first = connection();
            var next = connection();
            service.beginConnection(first, SessionMode.LOCAL, false, false);
            var firstMember = Objects.requireNonNull(projection.member(id));
            var sharedPublication = local.current();
            assertFalse(menuMember.current());
            service.beginConnection(next, SessionMode.LOCAL, false, false);
            assertFalse(firstMember.current());
            assertSame(sharedPublication, service.catalog().catalog());
            var nextMember = Objects.requireNonNull(projection.member(id));
            assertNotSame(firstMember, nextMember);
            service.disconnect(first);
            drainClientCatalog(service, local);

            var beforeIdle = service.catalog();
            var beforeRemoval = Objects.requireNonNull(projection.member(id));
            catalogBoundaryPhase("idle");
            service.tick();
            assertSame(beforeIdle, service.catalog());
            assertSame(beforeRemoval, projection.member(id));

            catalogBoundaryPhase("local");
            Files.move(listed, unlisted);
            reloadClientCatalog(service, local);
            assertNull(projection.member(id));
            assertFalse(beforeRemoval.current());
            Files.move(unlisted, listed);
            reloadClientCatalog(service, local);
            var restored = Objects.requireNonNull(projection.member(id));
            assertNotSame(beforeRemoval, restored);
            assertTrue(restored.current());
            assertTrue(service.catalog().find(id).isPresent());
            Files.move(listed, unlisted);
            reloadClientCatalog(service, local);
            assertFalse(restored.current());

            catalogBoundaryPhase("between");
            var remote = connection();
            service.beginConnection(remote, SessionMode.AUTO, true, false);
            drainClientCatalog(service, local);
            var remoteSession = service.modelSession().orElseThrow();
            remoteSession.onServerHello(ProtocolVersion.TRANSPORT_VERSION, false);
            remoteSession.commitAcceptedSession();
            remoteSession.publishFull(new RemotePublicationSnapshot(List.of(), Set.of(), List.of(), Map.of()));
            service.refreshCatalog();
            var remoteView = service.catalog();
            assertTrue(remoteView.find(id).isEmpty());
            catalogBoundaryPhase("remote");
            Files.move(unlisted, listed);
            reloadClientCatalog(service, local);
            var latest = local.current();
            assertTrue(latest.byModelId().containsKey(id));
            assertSame(remoteView, service.catalog());
            assertSame(latest.report(), service.lastLocalReport());
            assertNotSame(remoteView.catalog().report(), service.lastLocalReport());
            assertNull(projection.member(id));
            catalogBoundaryPhase("between");
            service.disconnect(remote);
            assertTrue(service.modelSession().isEmpty());
            assertSame(latest, service.catalog().catalog());
            assertTrue(Objects.requireNonNull(projection.member(id)).current());
            catalogBoundaryPhase("end");
        }
    }

    private static void reloadClientCatalog(ClientModelService service, ReloadableModelCatalog catalog) {
        var result = catalog.reload();
        drainClientCatalog(service, catalog);
        assertEquals(com.elfmcys.ysm.model.catalog.ReloadStatus.COMMITTED, result.join().status());
    }

    private static void exerciseCatalogWarmup(BootstrapFixture fixture, Path listed, Path unlisted) throws Exception {
        var service = fixture.service;
        var local = fixture.system.catalog();
        var inputs = new StartupModelWarmup.ClientInputs(local, fixture.system.storage().preferences(),
            service.catalogProjection(), fixture.manager, RuntimeTrace.client().context());
        var player = new UUID(0, 34);
        var host = new StartupModelWarmup.HostState(false, false, false, SessionMode.AUTO, player);
        var failures = new java.util.ArrayList<Throwable>();
        var retireOnPublication = new AtomicBoolean();
        var retired = new AtomicBoolean();
        try (var waiting = new StartupModelWarmup(() -> host, inputs, failures::add);
            var retiring = new StartupModelWarmup(() -> host, inputs, failures::add);
            var earlier = local.subscribe(() -> {
                if (retireOnPublication.getAndSet(false)) {
                    retiring.beginSession(false);
                    retired.set(true);
                }
            })) {
            catalogBoundaryPhase("replay");
            waiting.tick();
            retiring.tick();
            assertEquals(0, fixture.manager.loadingCount());
            retireOnPublication.set(true);
            catalogBoundaryPhase("menu");
            Files.move(unlisted, listed);
            local.activate();
            drainClientCatalog(service, local);
            assertTrue(retired.get());
            retiring.tick();
            assertEquals(0, fixture.manager.loadingCount());
            waiting.tick();
            assertEquals(1, fixture.manager.loadingCount());
            assertTrue(failures.isEmpty(), failures.toString());
            catalogBoundaryPhase("between");
        }
    }

    private static void drainClientCatalog(ClientModelService service, ReloadableModelCatalog catalog) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (catalog.busy() && System.nanoTime() < deadline) {
            service.tick();
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        assertFalse(catalog.busy(), "Catalog scan did not finish");
    }

    private static void catalogBoundaryPhase(String phase) {
        // Marks the measured paths for the task's JDI probe.
    }

    @ParameterizedTest
    @EnumSource(value = Stage.class, names = "SUCCESS", mode = EnumSource.Mode.EXCLUDE)
    void eachRequiredFailurePropagatesExactlyWithoutPublication(Stage stage) throws Exception {
        try (var fixture = BootstrapFixture.open(temp, stage)) {
            assertExternalReferencesEmpty();
            var stageCause = terminalCause(fixture.required);
            assertStageCause(stage, stageCause);
            if (stage == Stage.ANIMATIONS) {
                var player = defaultFixture.view().requireRenderTarget(RenderTargetIds.PLAYER).descriptor();
                assertNull(fixture.animations.source(DefaultAnimationKey.domain(player, "main")));
                assertSame(fixture.conflictingAnimation,
                    fixture.animations.source(DefaultAnimationKey.domain(player, "fp_arm")));
            }
            var published = new AtomicBoolean();
            var activated = new AtomicBoolean();

            var thrown = assertThrows(Throwable.class,
                () -> ClientModelService.publishRequired(() -> fixture.service, ignored -> fixture.required.join(),
                    fixture.system::attachClientRuntime, ignored -> published.set(true), () -> activated.set(true)));

            assertSame(stageCause, thrown);
            assertFalse(published.get());
            assertFalse(activated.get());
            assertExternalReferencesEmpty();
            assertTrue(fixture.workers.isTerminated());
            assertThrows(IllegalStateException.class, fixture.manager::defaultRenderTarget);
        }
    }

    @Test
    void bootstrapLinksTheActualGuiBindingBeforeAnyOrdinaryModelRequest() throws Exception {
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS)) {
            fixture.required.join();
            var subject = com.elfmcys.ysm.client.gui.CustomGuiPlayerEntity.FakePlayer.class;
            var bindings = (Map<?, ?>)field(fixture.manager, "subjectBindings");
            var binding = assertInstanceOf(ExpressionBinding.class, bindings.get(subject));
            assertSame(subject, binding.bindingPlan().rootSubjectType().orElseThrow());
            var links = binding.interpreterBindings();
            var count = links.getClass().getDeclaredMethod("linkedMemberCount");
            count.setAccessible(true);
            var linkedMembers = (int)count.invoke(links);
            assertTrue(linkedMembers > 0);
            assertEquals(0, fixture.manager.loadingCount());

            var model = ModelId.fromHash(new Hash256(new byte[Hash256.SIZE]));
            var base = fixture.manager.request(model, RenderTargetIds.PLAYER, "", ModelResourcePurpose.GUI, null);
            var variant =
                fixture.manager.request(model, RenderTargetIds.PLAYER, "blue", ModelResourcePurpose.GUI, null);
            assertSame(binding, base.expressionBinding());
            assertSame(binding, variant.expressionBinding());
            assertEquals(linkedMembers, count.invoke(links));
        }
    }

    @Test
    void guiLinkFailureRetiresThePrivateStartupCandidate() throws Exception {
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS)) {
            fixture.required.join();
            var host = ExpressionHost.create(HostAvailability.none());
            var subject = com.elfmcys.ysm.client.gui.CustomGuiPlayerEntity.FakePlayer.class;
            var invalid = new ExpressionBinding(host.declarationEnvironment(),
                dev.semaweave.compilation.BindingPlan.identity().withRootSubjectType(subject));
            setField(host, "subjectBindings", new java.util.concurrent.ConcurrentHashMap<>(Map.of(subject, invalid)));

            var failure = assertThrows(IllegalArgumentException.class,
                () -> ClientModelService.createCandidate(fixture.system, () -> host));
            assertEquals("root subject constraint requires a subject accessor", failure.getMessage());
            assertEquals(0, failure.getSuppressed().length);
            assertFalse(fixture.system.catalog().busy());
            assertExternalReferencesEmpty();
        }
    }

    @Test
    void requiredBootstrapCompletesWhileTheBackgroundQueueIsBlocked() throws Exception {
        var backgroundStarted = new CompletableFuture<Void>();
        var releaseBackground = new CountDownLatch(1);
        var queuedBackgroundRan = new AtomicBoolean();
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS, scheduler -> {
            scheduler.backgroundExecutor().execute(() -> {
                backgroundStarted.complete(null);
                try {
                    releaseBackground.await();
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(failure);
                }
            });
            scheduler.backgroundExecutor().execute(() -> queuedBackgroundRan.set(true));
        })) {
            try {
                backgroundStarted.get(5, TimeUnit.SECONDS);
                fixture.required.get(30, TimeUnit.SECONDS);
                assertFalse(queuedBackgroundRan.get());
                assertEquals(fixture.requiredTargetCount, fixture.specializations.size());
                assertSame(fixture.manager.defaultRenderTarget(), fixture.service.defaultRenderTarget());
                assertExternalReferencesEmpty();
            } finally {
                releaseBackground.countDown();
            }
        } finally {
            releaseBackground.countDown();
        }
    }

    @Test
    void closingTheServicePreservesInterruptionAfterBothExecutionDomainsStop() throws Exception {
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS)) {
            fixture.required.join();
            Thread.currentThread().interrupt();
            try {
                fixture.service.close();
                assertTrue(Thread.currentThread().isInterrupted());
                assertTrue(fixture.workers.isTerminated());
                assertThrows(java.util.concurrent.RejectedExecutionException.class,
                    () -> fixture.scheduler.backgroundExecutor().execute(() -> {
                    }));
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Test
    void activationFailureKeepsThePublishedRequiredServiceAndRepeatedStartDoesNotRetry() throws Exception {
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS)) {
            var attempts = new AtomicInteger();
            setField(fixture.system.catalog(), "coordinatorThreads", (ThreadFactory)body -> {
                attempts.incrementAndGet();
                throw new IllegalStateException("coordinator startup failed");
            });
            var service = ClientModelService.publishRequired(() -> fixture.service, ignored -> fixture.required.join(),
                fixture.system::attachClientRuntime, ClientModelBootstrapTest::setInstance,
                () -> fixture.system.catalog().activate());

            assertSame(service, ClientModelService.instance());
            assertSame(fixture.manager.defaultRenderTarget(), service.defaultRenderTarget());
            assertFalse(fixture.system.catalog().busy());
            assertEquals(1, attempts.get());
            assertSame(service, ClientModelService.start(fixture.system, HostAvailability.all()));
            assertEquals(1, attempts.get());
        }
    }

    @Test
    void connectionsReuseCatalogAndDisconnectPreservesManualReload() throws Exception {
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS)) {
            fixture.required.join();
            fixture.system.catalog().activate();
            fixture.finishCatalog();
            var started = new CompletableFuture<Void>();
            var release = new CountDownLatch(1);
            var scans = new AtomicInteger();
            var interrupted = new AtomicBoolean();
            setField(fixture.system.catalog(), "coordinatorThreads", (ThreadFactory)body -> new Thread(() -> {
                scans.incrementAndGet();
                started.complete(null);
                try {
                    release.await();
                } catch (InterruptedException failure) {
                    interrupted.set(true);
                    Thread.currentThread().interrupt();
                }
                body.run();
            }));
            try {
                var first = connection();
                fixture.service.beginConnection(first, SessionMode.LOCAL, false, false);
                assertFalse(fixture.system.catalog().busy());
                fixture.service.reloadLocalCatalog();
                started.get(5, TimeUnit.SECONDS);
                assertTrue(fixture.system.catalog().busy());
                fixture.service.disconnect(first);
                assertFalse(interrupted.get());
                assertTrue(fixture.system.catalog().busy());
                var reconnect = connection();
                fixture.service.beginConnection(reconnect, SessionMode.LOCAL, false, false);
                fixture.service.disconnect(reconnect);
                assertEquals(1, scans.get());
                release.countDown();
                fixture.finishCatalog();
                assertEquals(1, scans.get());
                var nextWorld = connection();
                fixture.service.beginConnection(nextWorld, SessionMode.LOCAL, false, false);
                fixture.finishCatalog();
                assertEquals(1, scans.get());
                fixture.service.disconnect(nextWorld);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void realDisconnectFollowsInlineAndGuiReadersAndKeepsRequiredResources() throws Exception {
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS)) {
            fixture.required.join();
            setInstance(fixture.service);
            var first = connection();
            var next = connection();
            fixture.service.beginConnection(first, SessionMode.LOCAL, false, false);
            var session = fixture.service.modelSession().orElseThrow();
            fixture.service.beginConnection(first, SessionMode.LOCAL, false, false);
            assertSame(session, fixture.service.modelSession().orElseThrow());
            var stale = new AtomicInteger();
            com.elfmcys.ysm.network.forge.ClientNetworkIngress.submit(first, ignored -> stale.incrementAndGet());
            fixture.service.beginConnection(next, SessionMode.LOCAL, false, false);
            var replacement = fixture.service.modelSession().orElseThrow();
            assertNotSame(session, replacement);
            assertEquals(com.elfmcys.ysm.model.session.client.ClientModelSession.State.CLOSED, session.state());
            fixture.service.disconnect(first);
            com.elfmcys.ysm.network.forge.ClientNetworkIngress.submit(first, ignored -> stale.incrementAndGet());
            assertSame(replacement, fixture.service.modelSession().orElseThrow());
            var processed = new AtomicInteger();
            for (int index = 0; index < 150; index++)
                com.elfmcys.ysm.network.forge.ClientNetworkIngress.submit(next, ignored -> processed.incrementAndGet());
            var favourite = fixture.system.storage().preferences().writeFavourite(UUID.randomUUID(),
                ModelId.fromHash(new Hash256(new byte[32])), true);
            assertEquals(com.elfmcys.ysm.model.storage.StorageWriteBuffer.Admission.QUEUED, favourite.admission());
            fixture.service.tick();
            assertEquals(64, processed.get());
            assertEquals(com.elfmcys.ysm.model.storage.StorageWriteBuffer.Admission.ACCEPTED, favourite.admission());
            fixture.service.tick();
            assertEquals(128, processed.get());
            fixture.service.tick();
            assertEquals(150, processed.get());
            assertEquals(0, stale.get());
            com.elfmcys.ysm.client.entity.FrameContractReaders.verifyDisconnectAfterInlineAndGuiReaders(
                () -> fixture.service.modelSession()
                    .map(com.elfmcys.ysm.model.session.client.ClientModelSession::state),
                () -> fixture.service.disconnect(next));
            assertTrue(fixture.service.modelSession().isEmpty());
            assertSame(fixture.manager.defaultRenderTarget(), fixture.service.defaultRenderTarget());
            assertTrue(fixture.service.catalog().find(PublishedModelId.INTRINSIC_DEFAULT).isPresent());
        }
    }

    private static net.minecraft.network.Connection connection() {
        return new net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.CLIENTBOUND) {
            private final io.netty.channel.Channel transport = new io.netty.channel.embedded.EmbeddedChannel();

            @Override
            public io.netty.channel.Channel channel() {
                return transport;
            }
        };
    }

    @Test
    void failedReplacementLeavesAnEmptySlotAndTheOldChannelSealed() throws Exception {
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS)) {
            fixture.required.join();
            var first = connection();
            fixture.service.beginConnection(first, SessionMode.LOCAL, false, false);
            var retired = fixture.service.modelSession().orElseThrow();
            var invalidConnection =
                new net.minecraft.network.Connection(net.minecraft.network.protocol.PacketFlow.CLIENTBOUND) {
                    @Override
                    public io.netty.channel.Channel channel() {
                        throw new IllegalStateException("channel retired");
                    }
                };
            assertThrows(IllegalStateException.class,
                () -> fixture.service.beginConnection(invalidConnection, SessionMode.LOCAL, false, false));
            assertTrue(fixture.service.modelSession().isEmpty());
            assertEquals(com.elfmcys.ysm.model.session.client.ClientModelSession.State.CLOSED, retired.state());
            fixture.service.disconnect(first);
        }
    }

    @Test
    void controlledSystemCloseSealsBeforeWaitingForCatalogOutsideItsMonitor() throws Exception {
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS)) {
            fixture.required.join();
            fixture.service.close();
            var system = fixture.system;
            var catalog = system.catalog();
            var runtime = system.serverResources();
            var started = new CompletableFuture<Void>();
            var interrupted = new CompletableFuture<Void>();
            var release = new CountDownLatch(1);
            setField(catalog, "coordinatorThreads", (ThreadFactory)body -> new Thread(() -> {
                started.complete(null);
                var restoreInterrupt = false;
                while (true) {
                    try {
                        release.await();
                        break;
                    } catch (InterruptedException failure) {
                        restoreInterrupt = true;
                        interrupted.complete(null);
                    }
                }
                if (restoreInterrupt)
                    Thread.currentThread().interrupt();
                body.run();
            }));
            catalog.activate();
            started.get(5, TimeUnit.SECONDS);
            var closing = CompletableFuture.runAsync(system::close);
            try {
                interrupted.get(5, TimeUnit.SECONDS);
                CompletableFuture.runAsync(() -> {
                    assertThrows(IllegalStateException.class, system::catalog);
                }).get(5, TimeUnit.SECONDS);
                assertFalse((boolean)field(runtime, "closed"));
                assertFalse(closing.isDone());
            } finally {
                release.countDown();
                closing.get(5, TimeUnit.SECONDS);
            }
            assertTrue((boolean)field(runtime, "closed"));
        }
    }

    @Test
    void ownershipRejectionClosesThePrivateCandidateWithoutPublicationOrActivation() throws Exception {
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS)) {
            AutoCloseable existing = () -> {
            };
            fixture.system.attachClientRuntime(existing);
            var published = new AtomicBoolean();
            var activated = new AtomicBoolean();

            assertThrows(IllegalStateException.class,
                () -> ClientModelService.publishRequired(() -> fixture.service, ignored -> fixture.required.join(),
                    fixture.system::attachClientRuntime, ignored -> published.set(true), () -> activated.set(true)));

            assertSame(existing, field(fixture.system, "clientRuntime"));
            assertFalse(published.get());
            assertFalse(activated.get());
            assertExternalReferencesEmpty();
            assertTrue(fixture.workers.isTerminated());
            assertThrows(java.util.concurrent.RejectedExecutionException.class,
                () -> fixture.scheduler.backgroundExecutor().execute(() -> {
                }));
        }
    }

    @Test
    void controlledSystemCloseRetainsTheConsumerUntilClientWorkHasTerminated() throws Exception {
        var release = new CountDownLatch(1);
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS)) {
            fixture.required.join();
            var system = fixture.system;
            var runtime = system.serverResources();
            var consumers = system.storage().scopes().get(0).consumers();
            consumers.register();
            system.attachClientRuntime(fixture.service);
            setInstance(fixture.service);
            var started = new CompletableFuture<Void>();
            fixture.scheduler.backgroundExecutor().execute(() -> {
                started.complete(null);
                try {
                    release.await();
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(failure);
                }
            });
            started.get(5, TimeUnit.SECONDS);
            var closing = CompletableFuture.runAsync(system::close);
            try {
                var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (ClientModelService.current().isPresent() && System.nanoTime() < deadline)
                    Thread.sleep(1);
                assertExternalReferencesEmpty();
                assertThrows(IllegalStateException.class, () -> system.attachClientRuntime(() -> {
                }));
                assertTrue(consumers.registered());
                assertFalse((boolean)field(runtime, "closed"));
                assertFalse(closing.isDone());
            } finally {
                release.countDown();
                closing.get(5, TimeUnit.SECONDS);
            }
            assertTrue(fixture.workers.isTerminated());
            assertTrue((boolean)field(runtime, "closed"));
            assertFalse(consumers.registered());
        } finally {
            release.countDown();
        }
    }

    @Test
    void clientCloseFailurePreservesTheFirstCauseAndStillClosesLaterOwners() throws Exception {
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS)) {
            fixture.required.join();
            fixture.service.close();
            var runtime = fixture.system.serverResources();
            var consumers = fixture.system.storage().scopes().get(0).consumers();
            consumers.register();
            var failure = new IOException("client close failed");
            fixture.system.attachClientRuntime(() -> {
                throw failure;
            });
            var handle = fixture.builtins.defaultContent();
            setField(fixture.builtins, "defaultHandle", null);
            try {
                assertSame(failure, assertThrows(IOException.class, fixture.system::close));
                assertEquals(1, failure.getSuppressed().length);
                assertInstanceOf(NullPointerException.class, failure.getSuppressed()[0]);
                assertTrue((boolean)field(runtime, "closed"));
                assertFalse(consumers.registered());
                assertNull(field(fixture.system, "clientRuntime"));
            } finally {
                setField(fixture.builtins, "defaultHandle", handle);
                handle.representation().close();
            }
        }
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    private static void assertStageCause(Stage stage, Throwable cause) {
        switch (stage) {
            case CHUNK_READ -> {
                assertTrue(cause instanceof AssetLoadException);
                assertEquals("required chunk read failed", cause.getMessage());
            }
            case CONSUMER_BUILD -> {
                assertTrue(cause instanceof AssetLoadException);
                assertEquals("required consumer build failed", cause.getMessage());
            }
            case DEFAULT_TARGET -> {
                assertTrue(cause instanceof IllegalStateException);
                assertEquals("Builtin default model contains no player render target", cause.getMessage());
            }
            case ANIMATIONS -> {
                assertTrue(cause instanceof IllegalStateException);
                assertTrue(cause.getMessage().startsWith("Conflicting default source domain:"));
            }
            case SUCCESS -> throw new AssertionError("Success has no failure cause");
        }
    }

    private static Throwable terminalCause(CompletableFuture<Void> terminal) {
        var error = assertThrows(CompletionException.class, terminal::join);
        return unwrap(error);
    }

    private static void assertExternalReferencesEmpty() {
        assertTrue(ClientModelService.current().isEmpty());
        assertThrows(IllegalStateException.class, ClientModelService::instance);
    }

    private static Throwable unwrap(Throwable error) {
        var current = error;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
            && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static CatalogLocation defaultLocation() {
        return new CatalogLocation(CatalogRootKind.BUILTIN, new ModelPath("default"));
    }

    private static void setInstance(ClientModelService service) {
        setField(ClientModelService.class, null, "INSTANCE", service);
    }

    private static void setField(Object owner, String name, Object value) {
        setField(owner.getClass(), owner, name, value);
    }

    private static void setField(Class<?> type, Object owner, String name, Object value) {
        try {
            var field = type.getDeclaredField(name);
            field.setAccessible(true);
            field.set(owner, value);
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    @Test
    void exactScopeAdoptsCollectionOperationsInOrderAndDistinguishesInvalidityFromDrift() throws Exception {
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS); var wire = new ClientSessionWireProbe()) {
            fixture.required.join();
            setInstance(fixture.service);
            var scope = acceptBusiness(fixture.service, wire);
            var session = scope.session();
            var business = session.businessPolicy();
            var id = fixture.builtins.defaultContent().representation().identity();
            var marker = new byte[Hash256.SIZE];
            marker[0] = 7;
            var otherId = new ModelFileIdentity(ModelId.fromHash(new Hash256(marker)), id.containerId());
            var first = wireEntry(id, "local:shared");
            var other = wireEntry(otherId, "local:shared");
            wire.queueEmptyFullEnding(fixture.service.builtinContract().animationPayloadHashes(), scope::tick);
            wire.catalogDelta(catalogAdd(2, 0, true, first));
            assertTrue(session.remoteSnapshot().isEmpty());

            scope.tick();
            var adopted = session.remoteSnapshot().orElseThrow();
            assertEquals(Set.of(id.modelId()), adopted.entries().keySet());
            assertEquals(ClientModelSession.State.ACTIVE, session.state());

            wire.catalogDelta(catalogAdd(3, 0, true, other));
            scope.tick();
            assertSame(adopted, session.remoteSnapshot().orElseThrow());
            assertSame(business, session.businessPolicy());
            assertNotNull(scope.protocol().presentations());

            var conflicting = java.util.stream.Stream.of(first, other)
                .sorted(java.util.Comparator.comparing(CatalogPublicationProto::modelId)).toList();
            wire.catalogDelta(catalogAdd(4, 0, false, conflicting.get(0)));
            scope.tick();
            assertSame(adopted, session.remoteSnapshot().orElseThrow());
            wire.catalogDelta(catalogAdd(4, 1, true, conflicting.get(1)));
            scope.tick();
            assertTrue(session.remoteSnapshot().isEmpty());
            assertEquals(ClientModelSession.State.INTRINSIC_DEFAULT_ONLY, session.state());
            assertNull(scope.protocol().presentations());
            assertSame(business, session.businessPolicy());
        }
    }

    @ParameterizedTest
    @EnumSource(value = CollectionOperationType.class, names = {"REMOVE", "CLEAR"})
    void exactScopeRetiresCatalogWhenTheDeltaGrantsAnExplicitlyExcludedMember(CollectionOperationType exclusion)
        throws Exception {
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS); var wire = new ClientSessionWireProbe()) {
            fixture.required.join();
            setInstance(fixture.service);
            var scope = acceptBusiness(fixture.service, wire);
            var session = scope.session();
            var business = session.businessPolicy();
            var playerState = scope.playerState();
            var identity = fixture.builtins.defaultContent().representation().identity();
            var modelId = identity.modelId().toString();
            wire.queueEmptyFullEnding(fixture.service.builtinContract().animationPayloadHashes(), scope::tick);
            wire.catalogDelta(catalogAdd(2, 0, true, wireEntry(identity, "local:member")));
            scope.tick();
            var baseline = session.remoteSnapshot().orElseThrow();
            assertEquals(Set.of(identity.modelId()), baseline.entries().keySet());

            var catalog = CatalogCollectionOperationProto.newBuilder().setOpType(exclusion);
            if (exclusion == CollectionOperationType.REMOVE)
                catalog.addModelIds(modelId);
            wire.catalogDelta(SessionDeltaFragmentProto.newBuilder().setTransferId(3).setSequence(0)
                .setCatalog(catalog.build()).build());
            scope.tick();
            assertSame(baseline, session.remoteSnapshot().orElseThrow());
            assertTrue(session.canSwitchModel());

            var grants = GrantCollectionOperationProto.newBuilder().setOpType(CollectionOperationType.ADD)
                .addModelIds(modelId).build();
            wire.catalogDelta(SessionDeltaFragmentProto.newBuilder().setTransferId(3).setSequence(1)
                .setFinalFragment(true).setGrants(grants).build());
            wire.playerFlags(false);
            scope.tick();
            assertEquals(ClientModelSession.State.INTRINSIC_DEFAULT_ONLY, session.state());
            assertTrue(session.remoteSnapshot().isEmpty());
            assertNull(scope.protocol().presentations());
            assertSame(business, session.businessPolicy());
            assertSame(playerState, scope.playerState());
            assertFalse(session.canSwitchModel());
        }
    }

    private static CatalogPublicationProto wireEntry(ModelFileIdentity id, String path) {
        return CatalogPublicationProto.newBuilder().setModelId(id.modelId().toString())
            .setContainerId(com.elfmcys.ysm.util.ProtoBytes.wrap(id.containerId())).setHierarchyPath(path)
            .setAccess(com.elfmcys.ysm.proto.network.CatalogAccess.PUBLIC).setRuntimeContentAllowed(true).build();
    }

    private static SessionDeltaFragmentProto catalogAdd(long transfer, int sequence, boolean terminal,
        CatalogPublicationProto entry) {
        return SessionDeltaFragmentProto.newBuilder().setTransferId(transfer).setSequence(sequence)
            .setFinalFragment(terminal).setCatalog(CatalogCollectionOperationProto.newBuilder()
                .setOpType(CollectionOperationType.ADD).addEntries(entry).build())
            .build();
    }

    @Test
    void catalogAssemblyFailureClosesRepairButPreservesAdmittedPlayerTrafficUntilProtocolFailure() throws Exception {
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS); var wire = new ClientSessionWireProbe()) {
            fixture.required.join();
            var service = fixture.service;
            setInstance(service);
            var scope = acceptBusiness(service, wire);
            var business = scope.session().businessPolicy();
            wire.hello();
            scope.tick();
            assertEquals(SessionDecision.ACCEPT,
                wire.received(ProtocolMessages.SESSION_RESPONSE_ID, SessionResponseProto::parseFrom).decision());
            assertSame(business, scope.session().businessPolicy());
            var playerState = scope.playerState();
            assertNotNull(playerState);

            scope.session().publishFull(new RemotePublicationSnapshot(List.of(), Set.of(), List.of(), Map.of()));
            var query = startRepair(scope, wire);
            var batch = assertInstanceOf(com.elfmcys.ysm.model.resource.client.preview.PreviewRepairBatch.class,
                field(scope, "previewRepair"));
            wire.invalidFull();
            wire.playerFlags(false);
            scope.tick();
            assertEquals(ClientModelSession.State.INTRINSIC_DEFAULT_ONLY, scope.session().state());
            assertTrue(batch.terminal());
            assertNull(scope.protocol().previewRepairs());
            assertSame(playerState, scope.playerState());
            assertSame(business, scope.session().businessPolicy());
            assertFalse(scope.session().canSwitchModel());
            assertEquals(query,
                wire.received(ProtocolMessages.RESOURCE_TRANSFER_CANCEL_ID, ResourceTransferCancelProto::parseFrom)
                    .dataTransferId());
            scope.swingHand(InteractionHand.MAIN_HAND);
            wire.received(ProtocolMessages.SWING_HAND_REQUEST_ID, SwingHandRequestProto::parseFrom);

            wire.failProtocol();
            wire.playerFlags(false);
            scope.tick();
            assertTrue(wire.connection.isConnected());
            assertNull(scope.playerState());
            assertNull(scope.entityModels());
            assertTrue(scope.session().canSwitchModel());
            scope.swingHand(InteractionHand.MAIN_HAND);
            wire.noOutbound();
        }
    }

    @Test
    void failedAcceptSubmissionNeverAdmitsPlayerTraffic() throws Exception {
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS); var wire = new ClientSessionWireProbe()) {
            fixture.required.join();
            setInstance(fixture.service);
            fixture.service.beginConnection(wire.connection, SessionMode.AUTO, true, false);
            var scope = fixture.service.connectionScope();
            wire.hello();
            wire.playerFlags(false);
            wire.closeLink();
            scope.tick();
            assertFalse(scope.session().businessActive());
            assertNull(scope.playerState());
            assertTrue(scope.session().canSwitchModel());
            scope.swingHand(InteractionHand.MAIN_HAND);
            wire.noOutbound();
        }
    }

    @Test
    void oldPlayerMessageAndPreviewTerminalCannotChangeTheReplacementScope() throws Exception {
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS); var oldWire = new ClientSessionWireProbe();
            var newWire = new ClientSessionWireProbe(); var image = pooledPreview()) {
            fixture.required.join();
            var service = fixture.service;
            setInstance(service);
            var identity = fixture.builtins.defaultContent().representation().identity();
            var entry = new PublicationEntry(identity, new HierarchyPath("local:fixture"), CatalogAccess.PUBLIC, true);
            var publication = new RemotePublicationSnapshot(List.of(entry), Set.of(), List.of(), Map.of());

            var old = acceptBusiness(service, oldWire);
            old.session().publishFull(publication);
            var oldProducer = commitIntrinsicProducer(old, fixture);
            oldWire.received(ProtocolMessages.SELECTION_CHANGE_ID, SelectionChangeProto::parseFrom);
            startRepair(old, oldWire);
            var oldBatch = assertInstanceOf(com.elfmcys.ysm.model.resource.client.preview.PreviewRepairBatch.class,
                field(old, "previewRepair"));
            var oldUpload = oldWire.startUpload(old.protocol().previewRepairs(), identity, image);
            old.tick();
            oldWire.verifyUploadFragment(oldUpload.transferId());
            oldWire.playerFlags(false);

            var replacement = acceptBusiness(service, newWire);
            assertEquals(0, oldUpload.bytes().refCnt());
            assertTrue(oldUpload.completion().isCompletedExceptionally());
            replacement.session().publishFull(publication);
            var currentMember = replacement.session().observePreview(identity).orElseThrow();
            var producer = commitIntrinsicProducer(replacement, fixture);
            newWire.received(ProtocolMessages.SELECTION_CHANGE_ID, SelectionChangeProto::parseFrom);
            startRepair(replacement, newWire);
            var currentBatch = assertInstanceOf(com.elfmcys.ysm.model.resource.client.preview.PreviewRepairBatch.class,
                field(replacement, "previewRepair"));
            var upload = newWire.startUpload(replacement.protocol().previewRepairs(), identity, image);
            assertEquals(oldUpload.transferId(), upload.transferId());
            replacement.tick();
            newWire.verifyUploadFragment(upload.transferId());

            oldWire.playerFlags(false);
            oldWire.lateCommit(oldUpload.transferId());
            service.disconnect(oldWire.connection);
            replacement.tick();

            assertSame(replacement, service.connectionScope());
            assertSame(currentMember, replacement.session().observePreview(identity).orElseThrow());
            assertTrue(replacement.session().canSwitchModel());
            assertSame(producer, replacement.selection().currentSelection().operation());
            assertNotSame(oldProducer, replacement.selection().currentSelection().operation());
            assertNull(old.selection().currentSelection());
            assertTrue(oldBatch.terminal());
            assertNull(field(old, "previewRepair"));
            assertFalse(currentBatch.terminal());
            assertSame(currentBatch, field(replacement, "previewRepair"));
            assertFalse(upload.completion().isDone());
            assertEquals(1, upload.bytes().refCnt());
            oldWire.noOutbound();
            newWire.noOutbound();
        }
    }

    private static com.elfmcys.ysm.model.storage.PreviewStore.EncodedPreview pooledPreview() throws Exception {
        var image = new java.awt.image.BufferedImage(32, 32, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var random = new java.util.Random(1);
        for (int y = 0; y < image.getHeight(); y++)
            for (int x = 0; x < image.getWidth(); x++)
                image.setRGB(x, y, random.nextInt());
        var png = new java.io.ByteArrayOutputStream();
        assertTrue(javax.imageio.ImageIO.write(image, "png", png));
        assertTrue(png.size() > 1024);
        return com.elfmcys.ysm.model.storage.PreviewStore.decode(png.toByteArray());
    }

    private static ClientSessionScope acceptBusiness(ClientModelService service, ClientSessionWireProbe wire) {
        service.beginConnection(wire.connection, SessionMode.AUTO, true, false);
        var scope = service.connectionScope();
        assertFalse(scope.session().businessActive());
        wire.hello();
        scope.tick();
        assertEquals(SessionDecision.ACCEPT,
            wire.received(ProtocolMessages.SESSION_RESPONSE_ID, SessionResponseProto::parseFrom).decision());
        assertTrue(scope.session().businessActive());
        return scope;
    }

    private static long startRepair(ClientSessionScope scope, ClientSessionWireProbe wire) {
        wire.startPreview();
        scope.tick();
        return wire.received(ProtocolMessages.MISSING_PREVIEW_QUERY_ID, MissingPreviewQueryProto::parseFrom)
            .dataTransferId();
    }

    private static Object commitIntrinsicProducer(ClientSessionScope scope, BootstrapFixture fixture) throws Exception {
        var player = Proxy.newProxyInstance(ClientSelectionOwner.Player.class.getClassLoader(),
            new Class<?>[] {ClientSelectionOwner.Player.class}, (proxy, method, args) -> switch (method.getName()) {
                case "waitForAsyncUpdate", "selectModel", "revokeAssignment" -> null;
                case "installedForSelection", "matchesSelection" -> true;
                case "entityId" -> 42;
                case "roamingSnapshot" -> com.elfmcys.ysm.capability.PlayerAnimatableCapability.RoamingSnapshot
                    .unavailable(PublishedModelId.INTRINSIC_DEFAULT);
                default -> throw new AssertionError(method.getName());
            });
        var host = Proxy.newProxyInstance(ClientSelectionOwner.Host.class.getClassLoader(),
            new Class<?>[] {ClientSelectionOwner.Host.class}, (proxy, method, args) -> switch (method.getName()) {
                case "account" -> new UUID(0, 1);
                case "authority" -> scope.session().businessActive() ? scope.session() : null;
                case "member" -> PublishedModelId.INTRINSIC_DEFAULT;
                case "selectionDenial" -> null;
                case "describeSelection" -> "builtin:default";
                case "player" -> player;
                case "playerInstanceId" -> 1L;
                case "canSwitchModel", "fullReady" -> true;
                case "businessPolicy" -> scope.session().businessPolicy();
                case "local" -> false;
                case "fields" -> List.of();
                default -> throw new AssertionError(method.getName());
            });
        var selection = scope.selection();
        setField(selection, "host", host);
        selection.select(new SelectionTarget(null, ""));
        for (int i = 0; i < 4 && selection.currentSelection() == null; i++) {
            selection.tick();
            PreferenceTestDriver.tick(fixture.system.storage().preferences());
            fixture.system.storage().databaseWork().awaitIdle();
        }
        assertNotNull(selection.currentSelection());
        var operation = selection.currentSelection().operation();
        assertTrue(selection.isInstalledProducer((ClientSelectionOwner.Player)player, operation));
        return operation;
    }

    @Test
    void directConnectionReplacementRetiresPartialDownloadUnadoptedRestoreLateCandidateAndPlayback() throws Exception {
        try (var fixture = BootstrapFixture.open(temp, Stage.SUCCESS)) {
            fixture.required.join();
            var service = fixture.service;
            var first = connection();
            var next = connection();
            service.beginConnection(first, SessionMode.AUTO, true, false);
            var scope = (ClientSessionScope)field(service, "scope");
            var base = fixture.builtins.defaultContent();
            var identity = base.representation().identity();
            var entry =
                new PublicationEntry(identity, new HierarchyPath("local:only-first"), CatalogAccess.PUBLIC, true);
            var publication = new RemotePublicationSnapshot(List.of(entry), Set.of(), List.of(), Map.of());
            scope.session().onServerHello(ProtocolVersion.TRANSPORT_VERSION, true);
            scope.session().commitAcceptedSession();
            scope.session().publishFull(publication);
            var download = new ConnectionDownloadProbe(first, scope.protocol(), identity);

            var player = new UUID(0, 1);
            var target = new SelectionTarget(ModelId.parse("fixture/only-first@2.0.0"), "");
            var donor = PublishedModelId.parse("fixture/only-first@1.0.0");
            var expected = new NamedRoamingSnapshot(new String[] {"hat"}, new float[] {3});
            var store = fixture.system.storage().preferences();
            PreferenceTestDriver.await(store, store.writeRoaming(player, donor, expected));
            var selection = scope.selection();
            installHeadlessSelectionPlayer(selection, player, first);
            selection.select(target);
            // Finish the independent favourite read so the next storage operation is exactly this restore.
            fixture.system.storage().databaseWork().awaitIdle();
            PreferenceTestDriver.tick(store);
            fixture.system.storage().databaseWork().awaitIdle();
            selection.tick();
            assertNull(selection.currentSelection());
            var databaseResource = field(store, "resource");

            var workers = new java.util.ArrayDeque<Runnable>();
            var duplicateDisposals = new AtomicInteger();
            try (var representation = base.representation().acquire()) {
                ModelContent candidate = new ModelContent() {
                    public ModelRepresentation representation() {
                        try {
                            representation.metadataPrefixSize();
                        } catch (IllegalStateException alreadyClosed) {
                            duplicateDisposals.incrementAndGet();
                        }
                        return representation;
                    }

                    public ChunkDataSource chunks() {
                        return base.chunks();
                    }
                };
                RemoteMetadataStore metadata = new RemoteMetadataStore() {
                    public java.util.Optional<ModelContent> probeMetadata(ModelFileIdentity requested,
                        String modelPath) {
                        assertEquals(identity, requested);
                        service.beginConnection(next, SessionMode.LOCAL, false, false);
                        return java.util.Optional.of(candidate);
                    }

                    public ModelContent commitMetadataPrefix(ModelFileIdentity requested,
                        com.elfmcys.ysm.buffer.UniBuffer prefix, String modelPath) {
                        throw new AssertionError("Expected local metadata");
                    }
                };
                var original = (RemoteCatalogActivation)field(scope, "activation");
                original.close();
                try (var activation = new RemoteCatalogActivation(CatalogIndexSnapshot::empty, CatalogSnapshot.empty(),
                    metadata, (ids, receiver) -> {
                        throw new AssertionError("Unexpected metadata transfer");
                    }, workers::add)) {
                    setField(scope, "activation", activation);
                    activation.activate(ActivationSnapshot.pending(publication));
                    ((com.elfmcys.ysm.model.resource.client.audio.ClientAudioRuntime)field(service, "audioRuntime"))
                        .close();
                    com.elfmcys.ysm.model.resource.client.audio.ClientAudioRuntimeIntegrationTest
                        .verifyConnectionRetirement(temp.resolve("audio"),
                            runtime -> setField(service, "audioRuntime", runtime), () -> {
                                // The worker checks cancellation immediately before invoking the restore. Holding the
                                // native resource monitor lets replacement land after that check and before its write.
                                synchronized (databaseResource) {
                                    PreferenceTestDriver.tick(store);
                                    awaitRestoreInsideDatabase(databaseResource);
                                    workers.remove().run();
                                }
                            }, () -> {
                                download.verifyRetired();
                                assertThrows(IllegalStateException.class, representation::metadataPrefixSize);
                                activation.close();
                                assertEquals(0, duplicateDisposals.get());
                                assertNull(activation.poll());
                                service.disconnect(first);
                                assertTrue(service.modelSession().isPresent());
                                selection.tick();
                                service.tick();
                                assertNull(service.selection().currentSelection());
                                assertNull(service.selection().roaming().scope());
                                assertTrue(service.modelSession().orElseThrow().remoteSnapshot().isEmpty());
                            }, () -> service.disconnect(next));
                }
            }
            assertTrue(service.modelSession().isEmpty());
            assertEquals(expected, PreferenceTestDriver
                .await(store, store.readRoaming(player, target.identity(), Set.of("hat"))).rows().get(0));
            assertTrue(PreferenceTestDriver
                .await(store, store.readRoaming(new UUID(0, 2), target.identity(), Set.of("hat"))).rows().isEmpty());
        }
    }

    private static void awaitRestoreInsideDatabase(Object resource) {
        var threads = java.lang.management.ManagementFactory.getThreadMXBean();
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            for (var info : threads.getThreadInfo(threads.getAllThreadIds(), 20)) {
                if (info == null || info.getThreadState() != Thread.State.BLOCKED || info.getLockInfo() == null
                    || info.getLockOwnerId() != Thread.currentThread().getId()
                    || info.getLockInfo().getIdentityHashCode() != System.identityHashCode(resource))
                    continue;
                if (java.util.Arrays.stream(info.getStackTrace())
                    .anyMatch(frame -> frame.getClassName()
                        .equals(com.elfmcys.ysm.model.storage.PlayerPreferences.class.getName())
                        && frame.getMethodName().startsWith("lambda$roamingRead")))
                    return;
            }
            java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
        }
        throw new AssertionError("Restore worker never entered the captured preference operation");
    }

    private static void installHeadlessSelectionPlayer(ClientSelectionOwner owner, UUID account, Object authority)
        throws ReflectiveOperationException {
        var player = Proxy.newProxyInstance(ClientSelectionOwner.Player.class.getClassLoader(),
            new Class<?>[] {ClientSelectionOwner.Player.class}, (proxy, method, args) -> {
                throw new AssertionError("Old restore reached the player: " + method.getName());
            });
        var type = ClientSelectionOwner.class.getDeclaredField("host").getType();
        var host = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
            (proxy, method, args) -> switch (method.getName()) {
                case "account" -> account;
                case "authority", "member" -> authority;
                case "selectionDenial" -> null;
                case "player" -> player;
                case "playerInstanceId" -> 1L;
                case "fullReady", "canSwitchModel" -> true;
                case "local" -> false;
                case "fields" -> List.of("hat");
                case "describeSelection" -> "fixture/only-first";
                default -> throw new AssertionError(method.getName());
            });
        setField(owner, "host", host);
    }

    private enum Stage {
        SUCCESS, CHUNK_READ, CONSUMER_BUILD, DEFAULT_TARGET, ANIMATIONS
    }

    private static final class BootstrapFixture implements AutoCloseable {
        private final ScheduledThreadPoolExecutor workers;
        private final ClientResourceScheduler scheduler;
        private final BuiltinModelCatalog builtins;
        private final ModelSystem system;
        private final ClientModelRenderTargetManager manager;
        private final ClientModelService service;
        private final CompletableFuture<Void> required;
        private final List<ModelRenderTarget> targets;
        private final DefaultAnimationRuntime animations;
        private final DefaultAnimationRuntime.Source conflictingAnimation;
        private final int requiredTargetCount;
        private final List<ExpressionBinding> specializations;
        private final ExpressionEngineMetrics metrics;
        private final int requiredSetCount;

        private BootstrapFixture(ScheduledThreadPoolExecutor workers, ClientResourceScheduler scheduler,
            BuiltinModelCatalog builtins, ModelSystem system, ClientModelRenderTargetManager manager,
            ClientModelService service, CompletableFuture<Void> required, List<ModelRenderTarget> targets,
            DefaultAnimationRuntime animations, DefaultAnimationRuntime.Source conflictingAnimation,
            int requiredTargetCount, List<ExpressionBinding> specializations, ExpressionEngineMetrics metrics,
            int requiredSetCount) {
            this.workers = workers;
            this.scheduler = scheduler;
            this.builtins = builtins;
            this.system = system;
            this.manager = manager;
            this.service = service;
            this.required = required;
            this.targets = targets;
            this.animations = animations;
            this.conflictingAnimation = conflictingAnimation;
            this.requiredTargetCount = requiredTargetCount;
            this.specializations = specializations;
            this.metrics = metrics;
            this.requiredSetCount = requiredSetCount;
        }

        private static BootstrapFixture open(Path root, Stage stage) throws Exception {
            return open(root, stage, ignored -> {
            });
        }

        private static BootstrapFixture open(Path root, Stage stage, Consumer<ClientResourceScheduler> beforeRequired,
            ModelCatalogSource... sourceOverrides) throws Exception {
            var handle = ManagedContainer.openResidentDefault(Files.readAllBytes(defaultContainer), defaultLocation());
            var gameCacheRoot = root.resolve("ysm/cache");
            var storage = storage(gameCacheRoot);
            var builtins = builtins(handle);
            var workers = new ScheduledThreadPoolExecutor(1);
            var scheduler = new ClientResourceScheduler(2);
            workers.setRemoveOnCancelPolicy(true);
            ReloadableModelCatalog catalogOwner = null;
            ClientModelService service = null;
            ModelSystem system = null;
            var targets = Collections.synchronizedList(new java.util.ArrayList<ModelRenderTarget>());
            try {
                var sources = sourceOverrides.length == 0
                    ? List.of(new ModelCatalogSource(CatalogRootKind.MODELS, root.resolve("custom"), true),
                        new ModelCatalogSource(CatalogRootKind.MODELS, root.resolve("auth"), true))
                    : List.of(sourceOverrides);
                catalogOwner = new ReloadableModelCatalog(storage, sources, builtins);
                system = system(storage, builtins, catalogOwner);
                var catalogs = new ClientCatalogProjection(catalogOwner);
                var animations = new DefaultAnimationRuntime(defaultContract);
                DefaultAnimationRuntime.Source conflictingAnimation = null;
                if (stage == Stage.ANIMATIONS) {
                    var player = handle.view().requireRenderTarget(RenderTargetIds.PLAYER).descriptor();
                    conflictingAnimation = new DefaultAnimationRuntime.Source(new Hash256(new byte[32]), "player",
                        com.elfmcys.ysm.expression.inventory.ExpressionSet.FP_ARM, ModelDataProto.newBuilder().build(),
                        null);
                    animations.publishSources(
                        Map.of(DefaultAnimationKey.domain(player, "fp_arm"), conflictingAnimation), List.of());
                }
                var bakedRoot = root.resolve("baked");
                var cache = track(new AtomicSharedCache(bakedRoot));
                var metrics = new ExpressionEngineMetrics();
                var loader = new ModelRenderTargetLoader(new BakedModelCache(bakedRoot, cache),
                    new RenderTargetExpressionModuleFactory(new ExpressionArtifactStore(bakedRoot, cache),
                        new AnimationInputStore(bakedRoot, cache), ExpressionHost.create(HostAvailability.all()),
                        metrics),
                    scheduler, animations);
                var specializations = Collections.synchronizedList(new java.util.ArrayList<ExpressionBinding>());
                installBuildStage(loader, stage, handle.representation().modelId(), targets, specializations);
                if (stage == Stage.CHUNK_READ) {
                    var cause = AssetLoadException.content("required chunk read failed");
                    setField(handle, "chunks", new FailingChunks(cause));
                } else if (stage == Stage.DEFAULT_TARGET) {
                    removePlayerTarget(handle.view());
                }
                var contentStore = new RuntimeContentStore(ignored -> {
                });
                var manager = new ClientModelRenderTargetManager(catalogs::snapshot, loader, animations, scheduler,
                    workers, Runnable::run, contentStore);
                catalogs.setListener(manager::catalogChanged);
                service = service(system, scheduler, workers, catalogs,
                    new ClientAssetRepository(catalogs, contentStore), manager, root.resolve("remote"));
                beforeRequired.accept(scheduler);
                var required = manager.startRequired(catalogs.initialize());
                var requiredTargetCount =
                    handle.view().getRenderTargets().stream().mapToInt(target -> target.getTextureNames().size()).sum();
                return new BootstrapFixture(workers, scheduler, builtins, system, manager, service, required, targets,
                    animations, conflictingAnimation, requiredTargetCount, specializations, metrics,
                    handle.view().getRenderTargets().stream()
                        .mapToInt(target -> target.descriptor()
                            .kind() == com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind.PLAYER ? 2 : 1)
                        .sum());
            } catch (Throwable error) {
                if (service != null) {
                    service.close();
                } else {
                    if (catalogOwner != null) {
                        catalogOwner.close();
                    }
                    workers.shutdown();
                    scheduler.shutdown();
                    scheduler.awaitTermination();
                }
                if (system != null) {
                    system.close();
                } else {
                    builtins.close();
                }
                targets.forEach(ModelRenderTarget::close);
                throw error;
            }
        }

        private static ModelSystem system(ModelStorageInfra storage, BuiltinModelCatalog builtins,
            ReloadableModelCatalog catalog) throws Exception {
            var constructor = ModelSystem.class.getDeclaredConstructor(ModelStorageInfra.class,
                BuiltinModelCatalog.class, ReloadableModelCatalog.class);
            constructor.setAccessible(true);
            return constructor.newInstance(storage, builtins, catalog);
        }

        private void finishCatalog() throws Exception {
            var catalog = system.catalog();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (catalog.busy() && System.nanoTime() < deadline) {
                catalog.tick();
                Thread.sleep(1);
            }
            assertFalse(catalog.busy(), "Catalog scan did not finish");
        }

        private static ModelStorageInfra storage(Path gameCacheRoot) throws Exception {
            var game = gameCacheRoot.toAbsolutePath().normalize().getParent().getParent();
            return ModelStorageInfra
                .open(com.elfmcys.ysm.AssetPaths.localOnly(game, game.resolve("config"), game.resolve("builtin")));
        }

        private static BuiltinModelCatalog builtins(ManagedContainer handle) throws Exception {
            var catalog = (BuiltinModelCatalog)UnsafeUtil.getUnsafe().allocateInstance(BuiltinModelCatalog.class);
            setField(catalog, "contract", defaultContract);
            setField(catalog, "defaultHandle", handle);
            return catalog;
        }

        private static ClientModelService service(ModelSystem system, ClientResourceScheduler scheduler,
            ScheduledThreadPoolExecutor workers, ClientCatalogProjection catalogs, ClientAssetRepository assets,
            ClientModelRenderTargetManager manager, Path remoteRoot) throws Exception {
            var constructor = ClientModelService.class.getDeclaredConstructor(ModelSystem.class,
                ClientResourceScheduler.class, ScheduledThreadPoolExecutor.class, ClientCatalogProjection.class,
                ClientAssetRepository.class, ClientModelRenderTargetManager.class, Path.class);
            constructor.setAccessible(true);
            return constructor.newInstance(system, scheduler, workers, catalogs, assets, manager, remoteRoot);
        }

        private static void installBuildStage(ModelRenderTargetLoader loader, Stage stage, ModelId modelHash,
            List<ModelRenderTarget> targets, List<ExpressionBinding> specializations) throws Exception {
            var buildStageType = Class.forName(ModelRenderTargetLoader.class.getName() + "$ConsumerStage");
            var buildStage = Proxy.newProxyInstance(buildStageType.getClassLoader(), new Class<?>[] {buildStageType},
                (proxy, method, args) -> {
                    if (!method.getName().equals("build")) {
                        return switch (method.getName()) {
                            case "toString" -> "RequiredBootstrapBuildStage";
                            case "hashCode" -> System.identityHashCode(proxy);
                            case "equals" -> proxy == args[0];
                            default -> throw new AssertionError(method);
                        };
                    }
                    if (stage == Stage.CONSUMER_BUILD) {
                        throw AssetLoadException.content("required consumer build failed");
                    }
                    var request = args[1];
                    var targetIdMethod = request.getClass().getDeclaredMethod("targetId");
                    targetIdMethod.setAccessible(true);
                    var targetId = (String)targetIdMethod.invoke(request);
                    var specializationMethod = request.getClass().getDeclaredMethod("expressionBinding");
                    specializationMethod.setAccessible(true);
                    specializations.add((ExpressionBinding)specializationMethod.invoke(request));
                    var pin = (AutoCloseable)args[2];
                    var valueMethod = pin.getClass().getDeclaredMethod("value");
                    valueMethod.setAccessible(true);
                    var prepared = valueMethod.invoke(pin);
                    var sourcesMethod = prepared.getClass().getDeclaredMethod("defaultSources");
                    sourcesMethod.setAccessible(true);
                    @SuppressWarnings("unchecked")
                    var sources = (Map<String, DefaultAnimationRuntime.Source>)sourcesMethod.invoke(prepared);
                    var store = (AnimationStore)field(field(prepared, "main"), "animationStore");
                    var target = target(modelHash, targetId, (stage == Stage.SUCCESS || stage == Stage.ANIMATIONS)
                        && targetId.equals(RenderTargetIds.PLAYER), store, sources, pin);
                    targets.add(target);
                    return candidate(target);
                });
            setField(loader, "consumerStage", buildStage);
        }

        private static Object candidate(ModelRenderTarget target) throws Exception {
            var candidateType = Class.forName(ModelRenderTargetLoader.class.getName() + "$ModelCandidate");
            var testing = candidateType.getDeclaredMethod("testing", ModelRenderTarget.class);
            testing.setAccessible(true);
            return testing.invoke(null, target);
        }

        private static ModelRenderTarget target(ModelId modelHash, String targetId, boolean player,
            AnimationStore store, Map<String, DefaultAnimationRuntime.Source> sources, AutoCloseable pin)
            throws Exception {
            return new ModelRenderTarget(modelHash, targetId, player ? playerResources() : new EmptyResources(),
                (com.elfmcys.ysm.model.resource.client.CommonAsset)UnsafeUtil.getUnsafe()
                    .allocateInstance(com.elfmcys.ysm.model.resource.client.CommonAsset.class),
                store,
                (com.elfmcys.ysm.format.schema.model.views.ModelInfoView)UnsafeUtil.getUnsafe()
                    .allocateInstance(com.elfmcys.ysm.format.schema.model.views.ModelInfoView.class),
                null, null, pin, sources);
        }

        private static PlayerModelResources playerResources() throws Exception {
            var resources = (PlayerModelResources)UnsafeUtil.getUnsafe().allocateInstance(PlayerModelResources.class);
            setField(resources, "animations", AnimationStore.emptyView());
            setField(resources, "fpArmAnimations", AnimationStore.emptyView());
            setField(resources, "variants", new com.elfmcys.ysm.util.FifoHashMap<>(new String[0],
                new com.elfmcys.ysm.model.resource.client.PlayerModelVariant[0]));
            return resources;
        }

        private static void removePlayerTarget(ModelFileView view) {
            var targets =
                view.getRenderTargets().stream().filter(target -> !target.id().equals(RenderTargetIds.PLAYER)).toList();
            var byId = new LinkedHashMap<String, Object>();
            targets.forEach(target -> byId.put(target.id(), target));
            setField(view, "renderTargets", targets);
            setField(view, "renderTargetsById", Map.copyOf(byId));
        }

        @Override
        public void close() {
            service.close();
            system.close();
            targets.forEach(ModelRenderTarget::close);
            targets.clear();
            assertTrue(workers.isTerminated());
            assertThrows(java.util.concurrent.RejectedExecutionException.class,
                () -> scheduler.backgroundExecutor().execute(() -> {
                }));
            var released = metrics.snapshot();
            for (var owner : dev.semaweave.compilation.EngineMetrics.Owner.values())
                assertEquals(0, released.active(owner), owner.name());
        }
    }

    private record EmptyResources() implements RenderTargetResources {
    }

    private record FailingChunks(AssetLoadException cause) implements ChunkDataSource {
        @Override
        public SharedBuffer readPayload(AssetContainerView.ChunkInfo chunk, BufferType bufferType) throws IOException {
            throw cause;
        }

        @Override
        public SharedBuffer readStoredVerified(AssetContainerView.ChunkInfo chunk, BufferType bufferType)
            throws IOException {
            throw cause;
        }
    }

}
