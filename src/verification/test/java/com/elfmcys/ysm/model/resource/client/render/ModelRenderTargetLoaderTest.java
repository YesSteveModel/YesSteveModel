package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.AssetPaths;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator;
import com.elfmcys.ysm.client.entity.AnimatableEntity.InstallationRelation;
import com.elfmcys.ysm.client.entity.FullSelectionEntity;
import com.elfmcys.ysm.client.entity.PlayerAnimationHostFixture;
import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.aot.ExpressionArtifactStore;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.host.ExpressionIdentityHash;
import com.elfmcys.ysm.expression.host.ExpressionPolicy;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.expression.inventory.ModelProgramInventory;
import com.elfmcys.ysm.expression.inventory.MolangEventCatalog;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.model.catalog.RawModelImporter;
import com.elfmcys.ysm.format.schema.baked.asset.BakedAssetWriter;
import com.elfmcys.ysm.format.schema.model.RenderTargetChunkPlan;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.catalog.content.ModelExporter;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexSnapshot;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailures;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelContent;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelStore;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.model.selection.ClientSelectionOwnerTest;
import com.elfmcys.ysm.model.session.client.RemoteCatalogActivation;
import com.elfmcys.ysm.model.session.client.state.ActivationSnapshot;
import com.elfmcys.ysm.model.session.client.state.PublicationEntry;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import com.elfmcys.ysm.model.storage.ModelStorageInfra;
import com.elfmcys.ysm.model.storage.TestPreviews;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.testutil.DerivedStorageTestScope;
import com.elfmcys.ysm.format.schema.baked.asset.BakedAnimationSet;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneAnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.google.gson.Gson;
import dev.semaweave.compilation.CompilationUnit;
import dev.semaweave.compilation.TaskContext;
import dev.semaweave.program.PortableProgramCodecs;
import java.awt.image.BufferedImage;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.IntStream;
import javax.imageio.ImageIO;
import net.minecraft.client.player.AbstractClientPlayer;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.model.resource.client.ResourceFailure;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoPropertiesProto;
import com.elfmcys.ysm.util.ProtoUtil;
import com.elfmcys.ysm.util.ResourceTransaction;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ModelRenderTargetLoaderTest {
    @Test
    void unpublishedResourcesCloseInReverseOrder() {
        var order = new ArrayList<Integer>();
        try (var resources = new ResourceTransaction()) {
            resources.own((AutoCloseable)() -> order.add(1));
            resources.own((AutoCloseable)() -> order.add(2));
        }
        assertEquals(List.of(2, 1), order);
    }

    @Test
    void successfulPublicationTransfersOwnershipExactlyOnce() throws Exception {
        var closes = new AtomicInteger();
        var candidate = (AutoCloseable)closes::incrementAndGet;
        try (var resources = new ResourceTransaction()) {
            resources.own(candidate);
            assertSame(candidate, ModelRenderTargetLoader.publishCandidate(() -> false, resources, candidate));
        }
        assertEquals(0, closes.get());

        candidate.close();
        assertEquals(1, closes.get());
    }

    @Test
    void cancellationAfterTransferClosesCandidateExactlyOnce() {
        var closes = new AtomicInteger();
        var candidate = (AutoCloseable)closes::incrementAndGet;
        try (var resources = new ResourceTransaction()) {
            resources.own(candidate);
            assertThrows(CancellationException.class,
                () -> ModelRenderTargetLoader.publishCandidate(() -> true, resources, candidate));
        }
        assertEquals(1, closes.get());
    }

    @Test
    void resolvesMainAndArmGeometryFromOneModelData() throws Exception {
        var main = GeoModelProto.newBuilder()
            .setProperties(GeoPropertiesProto.newBuilder().setTextureHeight(0).setTextureWidth(0).build())
            .setCubes(ByteBuffer.allocate(0)).build();
        var arm = GeoModelProto.newBuilder()
            .setProperties(GeoPropertiesProto.newBuilder().setTextureHeight(0).setTextureWidth(0).build())
            .setCubes(ByteBuffer.allocate(0)).build();
        var definition = ModelDataProto.newBuilder();
        var mainEntry = geometry("main", main);
        var armEntry = geometry("arm", arm);
        definition.putGeoModels(mainEntry.getKey(), mainEntry.getValue());
        definition.putGeoModels(armEntry.getKey(), armEntry.getValue());
        var modelData = definition.build();

        assertArrayEquals(ProtoUtil.serializeToArray(main),
            ProtoUtil.serializeToArray(ModelRenderTargetLoader.geoModel(modelData, "main")));
        assertArrayEquals(ProtoUtil.serializeToArray(arm),
            ProtoUtil.serializeToArray(ModelRenderTargetLoader.geoModel(modelData, "arm")));
        var missing =
            assertThrows(AssetLoadException.class, () -> ModelRenderTargetLoader.geoModel(modelData, "missing"));
        assertEquals(AssetLoadException.Reason.CONTENT, missing.reason());
    }

    @ParameterizedTest
    @ValueSource(strings = {"fallback.json", "movement.json"})
    @EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
    void rawControllerBasenameKeepsLocalRoamingInColdAndDiskInstallations(String filename, @TempDir Path root)
        throws Exception {
        RenderTargetPreparationFixture.initializeHost();
        var raw = Files.createDirectory(root.resolve("raw"));
        var gson = new Gson();
        Files.writeString(raw.resolve("ysm.json"),
            gson.toJson(
                Map.of("files", Map.of("player", Map.of("model", Map.of("main", "model.json", "arm", "model.json"),
                    "texture", List.of("skin.png"), "animation_controllers", List.of(filename))))));
        Files.writeString(raw.resolve("model.json"), "{\"minecraft:geometry\":[{\"bones\":[{\"name\":\"body\"}]}]}");
        Files.writeString(raw.resolve(filename), """
            {"animation_controllers":{"controller.main":{"states":{"default":{"on_entry":["v.roaming.only = 1;"]}}}}}
            """);
        assertTrue(ImageIO.write(new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB), "PNG",
            raw.resolve("skin.png").toFile()));
        var importer = new RawModelImporter(DefaultAnimationFilter.keepAll());
        try (var captured = importer.capture(raw)) {
            var converted = importer.convert(captured, root.resolve("converted"));
            assertTrue(converted.diagnostics().isEmpty());
            var content = ManagedContainer.openDirect(converted.stagedContainer(),
                new CatalogLocation(CatalogRootKind.BUILTIN, new ModelPath("controller-basename")));
            var target = content.view().getPlayer();
            var local = ExpressionSet.MAIN.select(target.readDefinition(() -> false, content.chunks()));
            assertEquals(Set.of(filename.substring(0, filename.length() - ".json".length())),
                local.animationControllers().keySet());
            assertEquals(List.of("only"), target.roamingFields());
            var cache = root.resolve("cache");
            try (var representation = content.representation()) {
                for (var expected : List.of(ExpressionArtifactStore.Source.COLD, ExpressionArtifactStore.Source.DISK)) {
                    try (var fixture = new RenderTargetPreparationFixture(
                        Files.createDirectory(root.resolve(expected.name())), cache)) {
                        installDefaults(fixture, "borrowed");
                        var defaults = fixture.defaults.borrowedSource("player/main");
                        var inventory = ModelProgramInventory.prepare("player", ExpressionSet.MAIN, local, null, null,
                            MolangEventCatalog.production(), defaults);
                        var builder = CompilationUnit.builder(ExpressionPolicy.COMPILATION, PortableProgramCodecs.v1(),
                            ExpressionIdentityHash.SHA_256);
                        assertEquals(
                            new ModelProgramInventory.RoamingSlots(List.of("only"), List.of("borrowed", "only")),
                            inventory.addDecodedTo(TaskContext.NONE, builder));
                        try (var use = fixture.acquire(content, "skin", ModelResourcePurpose.FULL,
                            fixture.loader.bakeProfile(), false)) {
                            var ready = fixture.ready(use);
                            assertEquals(expected, ready.animationStore().diagnostics().source());
                            assertEquals(List.of("borrowed", "only"), ready.animationStore().roamingFields());
                            var request =
                                new ResourceRequest(content.modelId(), "player", "skin", fixture.loader.bakeProfile(),
                                    fixture.loader.expressionBinding(false, AbstractClientPlayer.class),
                                    ModelResourcePurpose.FULL);
                            PlayerAnimationHostFixture.verifyControllerRoaming(request, use, ready, content);
                        }
                        DerivedStorageTestScope.drain();
                    }
                }
            }
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
    void resetKeepsTheFullPhysicalLayoutButOnlySendsTheFirst128EffectiveNames(@TempDir Path root) throws Exception {
        RenderTargetPreparationFixture.initializeHost();
        try (var fixture = new RenderTargetPreparationFixture(root); var preview = TestPreviews.blank()) {
            var fields = IntStream.range(0, 129).mapToObj(i -> "a%03d".formatted(i)).toList();
            var arm = List.of("a0");
            var definition = PhysicsTargetIntegrationTest.fallingChild("ysm.require_reset();return 1+r.a127+r.a128;")
                .toBuilder().putAnimationFiles("main", animation("idle", fields.subList(1, 127)))
                .putAnimationFiles("fp_arm", animation("arm", arm)).build();
            var content = fixture.write("model", definition, fields.subList(1, 129));
            ModelExporter.export(content, preview, root.resolve("export.mxc"), null);
            var reopened = fixture.open("export");
            installDefaults(fixture, "a000");
            var layout =
                fixture.defaults.effectiveMain(PublishedModelId.model(reopened.modelId()), reopened.view().getPlayer());
            assertEquals(fields, layout);
            try (var use =
                fixture.acquire(reopened, "main", ModelResourcePurpose.FULL, fixture.loader.bakeProfile(), false)) {
                var ready = fixture.ready(use);
                assertEquals(fields, ready.animationStore().roamingFields());
                assertEquals(arm, ready.armAnimationStore().roamingFields());
                assertNotNull(ready.physics().initial());
                ClientSelectionOwnerTest.verifyResetOverflow(root.resolve("preferences"), layout);
            }
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
    void coldFullKeepsFieldsBeyondTheWireLimitIncludingArmAndBorrowedDefault(@TempDir Path root) throws Exception {
        RenderTargetPreparationFixture.initializeHost();
        try (var fixture = new RenderTargetPreparationFixture(root)) {
            var main = IntStream.range(0, 129).mapToObj(i -> "field%03d".formatted(i)).toList();
            var arm = List.of("arm");
            var definition = player(fixture).putAnimationFiles("main", animation("idle", main))
                .putAnimationFiles("fp_arm", animation("arm", arm)).build();
            var content = fixture.write("model", definition, main);
            installDefaults(fixture, "borrowed");
            try (var use =
                fixture.acquire(content, "main", ModelResourcePurpose.FULL, fixture.loader.bakeProfile(), false)) {
                var ready = fixture.ready(use);
                var effectiveMain = new ArrayList<String>();
                effectiveMain.add("borrowed");
                effectiveMain.addAll(main);
                assertEquals(effectiveMain, ready.animationStore().roamingFields());
                assertEquals(arm, ready.armAnimationStore().roamingFields());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing-field-8", "remote-missing-field-8", "overreported"})
    @EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
    void coldFullRejectsFalseManifest(String scenario, @TempDir Path root)
        throws Exception {
        RenderTargetPreparationFixture.initializeHost();
        final boolean remote = scenario.equals("remote-missing-field-8");
        try (var fixture = new RenderTargetPreparationFixture(root);
            var storage =
                remote
                    ? ModelStorageInfra.open(
                        AssetPaths.localOnly(root.resolve("game"), root.resolve("config"), root.resolve("builtin")))
                    : null;
            var store = remote ? RemoteModelStore.create(storage) : null) {
            var declared = scenario.equals("overreported") ? List.of("hat", "vest") : List.<String>of();
            var definition = player(fixture).putAnimationFiles("main", animation("idle", List.of("hat")));
            var content = fixture.write("model", definition.build(), declared);
            installDefaults(fixture, "borrowed");
            var input = remote ? activateRemote(content, storage, store) : content;
            var fields =
                fixture.defaults.effectiveMain(PublishedModelId.model(input.modelId()), input.modelFile().getPlayer());
            var expectedWireFields = new ArrayList<String>();
            expectedWireFields.add("borrowed");
            expectedWireFields.addAll(declared);
            var resources = new FullSelectionResources(fixture, input);
            try (var entity = new FullSelectionEntity(resources)) {
                ClientSelectionOwnerTest.verifyCommittedFullFailure(root.resolve("preferences"), input.modelId(),
                    fields, expectedWireFields, entity, remote, () -> {
                        assertNull(resources.ordinary);
                        entity.tick();
                        var failed = assertInstanceOf(AcquireResult.Failed.class, fixture.complete(resources.ordinary))
                            .failure();
                        assertEquals(ResourceFailure.Kind.DETERMINISTIC, failed.kind());
                        var reason = assertInstanceOf(AssetLoadException.class, failed.cause());
                        assertEquals(AssetLoadException.Reason.CONTENT, reason.reason());
                        assertTrue(reason.getMessage().contains("does not match MAIN"), reason::getMessage);

                        var fallback = fixture.ready(resources.fallback);
                        entity.tick();
                        assertEquals(input.modelId(), entity.selectedModel());
                        assertEquals(InstallationRelation.DEFAULT_SUBSTITUTE, entity.installationRelation());
                        assertSame(fallback, entity.installedTarget());
                        return failed.cause();
                    });
            }
        }
    }

    private static RemoteModelContent activateRemote(ManagedContainer source, ModelStorageInfra storage,
        RemoteModelStore store) throws Exception {
        var representation = source.representation();
        var identity = representation.identity();
        var member =
            new PublicationEntry(identity, new HierarchyPath("local:old-field-eight"), CatalogAccess.PUBLIC, true);
        var publication = new RemotePublicationSnapshot(List.of(member), Set.of(), List.of(), Map.of());
        var prefix = representation.metadataPrefix().orElseThrow();
        try (var activation = new RemoteCatalogActivation(CatalogIndexSnapshot::empty, CatalogSnapshot.empty(), store,
            (requested, receive) -> {
                assertEquals(List.of(identity), requested);
                assertDoesNotThrow(() -> receive.accept(identity, prefix));
                return java.util.concurrent.CompletableFuture.completedFuture(null);
            }, Runnable::run)) {
            activation.activate(ActivationSnapshot.pending(publication));
            assertNull(activation.poll());
            assertNull(activation.poll());
            var ready =
                assertInstanceOf(ActivationSnapshot.Ready.class, activation.poll().entries().get(source.modelId()));
            var remote = assertInstanceOf(RemoteModelContent.class, ready.record().binding().content());
            assertEquals(identity, remote.representation().identity());
            assertTrue(remote.modelFile().getPlayer().roamingFields().isEmpty());
            for (var chunk : RenderTargetChunkPlan.chunks(representation.view(), "player", "main"))
                store.publishChunk(chunk, source.chunks().readStoredVerified(chunk, BufferType.ARRAY));
            storage.remote().cache().derivedWork().awaitIdle();
            return remote;
        }
    }

    private static final class FullSelectionResources implements ClientDemandCoordinator.Resources {
        private final RenderTargetPreparationFixture fixture;
        private final ModelContent selected;
        private ResourceLease ordinary;
        private ResourceLease fallback;

        private FullSelectionResources(RenderTargetPreparationFixture fixture, ModelContent selected) {
            this.fixture = fixture;
            this.selected = selected;
        }

        @Override
        public ModelContent content(ModelId modelId) {
            return modelId.equals(selected.modelId()) ? selected : null;
        }

        @Override
        public ModelContent content(PublishedModelId modelId) {
            return modelId.isIntrinsicDefault() ? fixture.content
                : ClientDemandCoordinator.Resources.super.content(modelId);
        }

        @Override
        public ResourceRequest resourceRequest(ModelId modelId, String target, String texture,
            ModelResourcePurpose purpose, Class<?> subject) {
            return request(PublishedModelId.model(modelId), target, texture, purpose, subject);
        }

        @Override
        public ResourceRequest defaultResourceRequest(String target, ModelResourcePurpose purpose, Class<?> subject) {
            return request(PublishedModelId.INTRINSIC_DEFAULT, target, "", purpose, subject);
        }

        private ResourceRequest request(PublishedModelId model, String target, String texture,
            ModelResourcePurpose purpose, Class<?> subject) {
            return new ResourceRequest(model, target, texture, fixture.loader.bakeProfile(),
                fixture.loader.expressionBinding(model.isIntrinsicDefault(), subject), purpose);
        }

        @Override
        public boolean permitsAcquisition(ResourceRequest request) {
            return content(request.modelId()) != null;
        }

        @Override
        public Optional<ResourceLease> findReady(ResourceRequest request) {
            return fixture.cache.findReady(request, content(request.modelId()), key(request), this::isCurrent);
        }

        @Override
        public ResourceLease getOrStartOffline(ResourceRequest request, WorkPriority priority) {
            throw new AssertionError("Committed local-player demand requested an offline probe");
        }

        @Override
        public ResourceLease getOrStart(ResourceRequest request, WorkPriority priority) {
            boolean intrinsic = request.modelId().isIntrinsicDefault();
            var content = content(request.modelId());
            var key = key(request);
            var lease = fixture.cache.getOrStart(request, content, key,
                (work,
                    completion) -> work.onCancel(fixture.loader.load(work.cancelled(), work.dispatch(), content, key,
                        intrinsic, fixture, null, ModelResourceFailures.none(), completion)),
                this::isCurrent, fixture, priority);
            if (intrinsic) {
                assertNull(fallback);
                fallback = lease;
            } else {
                assertNull(ordinary);
                ordinary = lease;
            }
            return lease;
        }

        private boolean isCurrent(ModelFileIdentity identity, RenderTargetKey target, ResourceRequest request) {
            return identity.equals(content(request.modelId()).representation().identity())
                && target.equals(key(request));
        }

        private RenderTargetKey key(ResourceRequest request) {
            var texture = request.modelId().isIntrinsicDefault() ? "main" : request.requestedTexture();
            return new RenderTargetKey(request.targetId(), texture, request.bakeProfile(), request.expressionBinding(),
                request.purpose(), request.modelId().role());
        }

        @Override
        public void reportActiveModelUse(ResourceRequest request) {}

        @Override
        public void reportActiveModelFailure(ModelContent content, boolean fallbackAvailable) {}
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
    void unverifiedCacheCannotHideAMissingDeclarationEvenWhenDefaultsOverlap(boolean overlaps, @TempDir Path root)
        throws Exception {
        RenderTargetPreparationFixture.initializeHost();
        try (var fixture = new RenderTargetPreparationFixture(root)) {
            var definition = player(fixture).putAnimationFiles("main", animation("local", List.of("hat"))).build();
            var content = fixture.write("missing-declaration", definition, List.of());
            installDefaults(fixture, overlaps ? "hat" : "borrowed");
            seedMain(fixture, content, definition);
            try (var use =
                fixture.acquire(content, "main", ModelResourcePurpose.FULL, fixture.loader.bakeProfile(), false)) {
                var failed = assertInstanceOf(AcquireResult.Failed.class, fixture.complete(use)).failure();
                assertEquals(ResourceFailure.Kind.DETERMINISTIC, failed.kind());
                assertTrue(failed.cause().getMessage().contains("does not match MAIN"), failed.cause()::getMessage);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
    void guiRejectsFalseDeclarationsAndInvalidProgramsEvenOutsidePlayback(boolean arm, @TempDir Path root)
        throws Exception {
        RenderTargetPreparationFixture.initializeHost();
        try (var fixture = new RenderTargetPreparationFixture(root)) {
            var definition = player(fixture);
            if (arm) {
                var source = ProgramProto.newBuilder().setSource("1").build();
                var animation = AnimationProto.newBuilder().setName("arm")
                    .setBlendWeight(ExpressionValueProto.newBuilder().setProgram(source).build()).build();
                definition.putAnimationFiles("fp_arm",
                    AnimationFileProto.newBuilder().addAnimations(animation).build());
            } else {
                definition.putAnimationFiles("main", animation("local", List.of("hat")));
            }
            var content = fixture.write("invalid-gui", definition.build(), List.of());
            try (var use = fixture.acquire(content, "main", ModelResourcePurpose.GUI, fixture.loader.bakeProfile())) {
                var failed = assertInstanceOf(AcquireResult.Failed.class, fixture.complete(use)).failure();
                assertEquals(ResourceFailure.Kind.DETERMINISTIC, failed.kind());
                assertTrue(
                    failed.cause().getMessage().contains(arm ? "persistent-program inventory" : "does not match MAIN"),
                    failed.cause()::getMessage);
            }
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
    void unbindableOptionalAnimationLeavesItsReadyTargetAndSiblingUsable(@TempDir Path root) throws Exception {
        RenderTargetPreparationFixture.initializeHost();
        try (var fixture = new RenderTargetPreparationFixture(root)) {
            var movement = BoneAnimationProto.newBuilder().setBoneName("body")
                .addPosition(bodyPosition(0, 2), bodyPosition(10, 10)).build();
            var healthy =
                AnimationProto.newBuilder().setName("healthy").setLength(10).addBoneAnimations(movement).build();
            var animations = animation("bad", List.of("hat")).toBuilder().addAnimations(healthy).build();
            var definition = player(fixture).putAnimationFiles("main", animations).build();
            var content = fixture.write("optional", definition, List.of("hat"));
            installDefaults(fixture, "borrowed");
            var input = seedMain(fixture, content, definition);
            var baked = fixture.animationInputs.acquire(input).animations();
            var damaged = new BakedAnimationSet(baked.files(), (file, name) -> {
                var animation = baked.source().load(file, name);
                return name.equals("bad")
                    ? animation.toBuilder()
                        .addInstructionKeyframes(com.elfmcys.ysm.proto.mixel.asset.model.data.InstructionKeyFrameProto
                            .newBuilder().addPrograms(animation.blendWeightUnsafe().program()).build())
                        .build()
                    : animation;
            });
            try (var writer = new BakedAssetWriter();
                var output = FileChannel.open(fixture.animationInputs.path(input.identity()),
                    java.nio.file.StandardOpenOption.WRITE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
                writer.setData(input.identity().containerId(), "player", input.identity().fingerprint(), damaged);
                writer.write(output);
            }
            fixture.animationInputs.clearMemory();
            var profile = fixture.loader.bakeProfile();
            var request = new ResourceRequest(content.modelId(), "player", "main", profile,
                fixture.loader.expressionBinding(false, AbstractClientPlayer.class), ModelResourcePurpose.FULL);
            try (var use = fixture.acquire(content, "main", ModelResourcePurpose.FULL, profile, false);
                var playback = fixture.acquire(content, "main", ModelResourcePurpose.FULL, profile, false)) {
                var target = fixture.ready(use);
                assertSame(target, fixture.ready(playback));
                PlayerAnimationHostFixture.verifyOptionalAnimationPlayback(request, playback, target, content);
                assertEquals(AnimationStore.State.FAILED, target.animations().state("bad"));
                assertEquals(AnimationStore.State.READY, target.animations().state("healthy"));
                assertSame(target, assertInstanceOf(AcquireResult.Ready.class, use.poll()).target());
            }
        }
    }

    private static BoneKeyFrameProto bodyPosition(float tick, float x) {
        var zero = ExpressionValueProto.newBuilder().setNum(0).build();
        return BoneKeyFrameProto.newBuilder().setStartTick(tick)
            .addPre(ExpressionValueProto.newBuilder().setNum(x).build(), zero, zero).build();
    }

    @Test
    @EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
    void damagedModelDataRejectsTheEntireTarget(@TempDir Path root) throws Exception {
        RenderTargetPreparationFixture.initializeHost();
        try (var fixture = new RenderTargetPreparationFixture(root)) {
            var content = fixture.write("broken-model",
                RenderTargetPreparationFixture.geometry(RenderTargetPreparationFixture.BODY));
            var chunk = content.view().getFileView().blobChunkInfo(content.view().getPlayer().descriptor().blobId());
            var file = root.resolve("broken-model.mxc");
            byte[] bytes = Files.readAllBytes(file);
            bytes[chunk.offset()] ^= 1;
            Files.write(file, bytes);
            try (var failed = fixture.acquire(content, fixture.loader.bakeProfile());
                var healthy = fixture.acquire("main", ModelResourcePurpose.FULL)) {
                var rejection = assertInstanceOf(AcquireResult.Failed.class, fixture.complete(failed)).failure();
                assertEquals(ResourceFailure.Kind.DETERMINISTIC, rejection.kind());
                assertEquals(AssetLoadException.Reason.CONTENT,
                    assertInstanceOf(AssetLoadException.class, rejection.cause()).reason());
                assertNotNull(fixture.ready(healthy));
            }
        }
    }

    private static ModelDataProto.Builder player(RenderTargetPreparationFixture fixture) throws Exception {
        return fixture.content.view().getPlayer().readDefinition(() -> false, fixture.content.chunks()).toBuilder();
    }

    private static AnimationFileProto animation(String name, List<String> fields) throws Exception {
        var source = String.join(" + ", fields.stream().map(field -> "v.roaming." + field).toList());
        var program = new MolangFrontend()
            .compile(source, MolangFrontend.SourceMode.EXPRESSION, new MolangFrontend.SourceLocation("fixture/" + name))
            .program();
        return AnimationFileProto.newBuilder()
            .addAnimations(AnimationProto.newBuilder().setName(name)
                .setBlendWeight(
                    ExpressionValueProto.newBuilder().setProgram(EncodedProgramMapper.toProto(program)).build())
                .build())
            .build();
    }

    private static void installDefaults(RenderTargetPreparationFixture fixture, String field) throws Exception {
        var id = fixture.content.representation().containerId();
        var main = ModelDataProto.newBuilder().putAnimationFiles("main", animation("borrowed", List.of(field))).build();
        var arm = ModelDataProto.newBuilder().build();
        fixture.defaults.publishSources(Map.of("player/main",
            new DefaultAnimationRuntime.Source(id, "player", ExpressionSet.MAIN, main, null), "player/first-person",
            new DefaultAnimationRuntime.Source(id, "player", ExpressionSet.FP_ARM, arm, null)), List.of(field));
    }

    private static AnimationInputStore.Request seedMain(RenderTargetPreparationFixture fixture,
        ManagedContainer content, ModelDataProto definition) throws Exception {
        var local = ExpressionSet.MAIN.select(definition);
        var defaults = fixture.defaults.borrowedSource("player/main");
        var id = content.representation().containerId();
        var metadata = content.view().getMetadata();
        var options = metadata.expressionOptions();
        var settings = metadata.getSettings();
        var binding = fixture.loader.expressionBinding(false, AbstractClientPlayer.class);
        try (var seeded = fixture.expressions.createStore(() -> false, id, "player", ExpressionSet.MAIN, binding, local,
            null, settings, ProtoUtil.serializeToArray(settings), ModelResourcePurpose.FULL, options, null, defaults)) {
            fixture.animationInputs.awaitPersistence();
            return AnimationInputStore.prepare(id, "player", ExpressionSet.MAIN, local);
        }
    }

    private static Map.Entry<String, ByteBuffer> geometry(String name, GeoModelProto model) throws Exception {
        return Map.entry(name, ByteBuffer.wrap(ProtoUtil.serializeToArray(model)));
    }

    @Test
    void mapsAssetProvenanceAtTheLoaderBoundary() {
        assertEquals(ResourceFailure.Kind.TRANSIENT,
            ModelRenderTargetLoader.failure(AssetLoadException.access("offline")).failure().kind());
        assertEquals(ResourceFailure.Kind.DETERMINISTIC,
            ModelRenderTargetLoader.failure(AssetLoadException.content("invalid")).failure().kind());
        assertEquals(ResourceFailure.Kind.TRANSIENT,
            ModelRenderTargetLoader.failure(new CancellationException("cancelled")).failure().kind());
    }
}
