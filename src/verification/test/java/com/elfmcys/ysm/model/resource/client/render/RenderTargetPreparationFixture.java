package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.client.model.locator.PlayerLocator;
import com.elfmcys.ysm.expression.aot.ExpressionArtifactStore;
import com.elfmcys.ysm.expression.aot.ExpressionEngineMetrics;
import com.elfmcys.ysm.expression.aot.RenderTargetExpressionModuleFactory;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.ExpressionBinding;
import com.elfmcys.ysm.expression.host.HostAvailability;
import com.elfmcys.ysm.format.schema.model.ModelFileWriter;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.BakeProfile;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailures;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.TestPreviews;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoPropertiesProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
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
import com.elfmcys.ysm.util.ProtoUtil;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.eventbus.api.BusBuilder;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.elfmcys.ysm.testutil.DerivedStorageTestScope.track;
import static org.junit.jupiter.api.Assertions.*;

final class RenderTargetPreparationFixture implements AutoCloseable {
    private static final String MODEL_ID = "hash:" + "12".repeat(32);
    static final BoneProto BODY = bone("body");
    private static final BoneProto HAIR = bone("hair");

    static void initializeHost() {
        if (!RenderSystem.isOnRenderThread())
            RenderSystem.initRenderThread();
        PlayerLocator.init(BusBuilder.builder().build()::post);
    }

    private static BoneProto bone(String name) {
        return BoneProto.newBuilder().setName(name).addPivot(0, 0, 0).addRotate(0, 0, 0).build();
    }

    static GeoModelProto geometry(BoneProto... bones) {
        return GeoModelProto.newBuilder().addBones(bones).setCubes(ByteBuffer.allocate(0))
            .setProperties(GeoPropertiesProto.newBuilder().setTextureWidth(1).setTextureHeight(1).build()).build();
    }

    final Path root;
    final ManagedContainer content;
    final ClientResourceScheduler scheduler = new ClientResourceScheduler(2);
    final ModelRenderTargetLoader loader;
    final DefaultAnimationRuntime defaults = new DefaultAnimationRuntime();
    final ExpressionHost host = ExpressionHost.create(HostAvailability.none());
    final RenderTargetExpressionModuleFactory expressions;
    final AnimationInputStore animationInputs;
    final ModelRenderTargetCache cache;
    final HashSet<ModelRenderTarget> targets = new HashSet<>();

    RenderTargetPreparationFixture(Path root) throws Exception {
        this(root, root.resolve("cache"));
    }

    RenderTargetPreparationFixture(Path root, Path cacheRoot) throws Exception {
        this.root = root;
        content = write("initial", geometry(BODY, HAIR));
        var shared = track(new AtomicSharedCache(cacheRoot));
        animationInputs = new AnimationInputStore(cacheRoot, shared);
        expressions = new RenderTargetExpressionModuleFactory(track(new ExpressionArtifactStore(cacheRoot, shared)),
            animationInputs, host, new ExpressionEngineMetrics());
        loader = new ModelRenderTargetLoader(new BakedModelCache(cacheRoot, shared), expressions, scheduler, defaults);
        var textures = new TextureManager(null);
        cache = new ModelRenderTargetCache(scheduler, ModelRenderTarget::close, failure -> {
            throw new AssertionError(failure);
        }, prepared -> {
            prepared.close();
            return new HostTexturePublisher.PublishedTextureBinding(new ResourceLocation("ysm", "headless"), textures);
        }, () -> 4, () -> 0);
    }

    ManagedContainer write(String name, GeoModelProto main) throws Exception {
        var arm = geometry(BODY);
        var definition =
            ModelDataProto.newBuilder().putGeoModels("main", encode(main)).putGeoModels("arm", encode(arm)).build();
        return write(name, definition, List.of());
    }

    ManagedContainer write(String name, ModelDataProto definition, List<String> declared) throws Exception {
        return write(name, definition, declared, StringDataProto.newBuilder().build());
    }

    ManagedContainer write(String name, ModelDataProto definition, List<String> declared, StringDataProto strings)
        throws Exception {
        return write(name, definition, declared, strings, PropertiesProto.newBuilder().build());
    }

    ManagedContainer write(String name, ModelDataProto definition, List<String> declared, StringDataProto strings,
        PropertiesProto properties) throws Exception {
        var file = root.resolve(name + ".mxc");
        try (var writer = new ModelFileWriter(); var preview = TestPreviews.blank(); var image = preview.open();
            var output = FileChannel.open(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            var texture =
                PBRTextureSetProto.newBuilder().setUv(ImageProto.newBuilder().setBlobId(writer.addImageBlob(image))
                    .setFormat("PNG").setWidth(1).setHeight(1).setFrameCount(1).build()).build();
            var player = RenderTargetProto.newBuilder().setTargetId("player").setKind(RenderTargetKind.PLAYER)
                .setBlobId(writer.addProtoBlob(definition, 0)).putTextures("main", texture).putTextures("blue", texture)
                .setSettings(ModelSettingsProto.newBuilder().setHeightScale(1).setWidthScale(1).build())
                .setStats(ModelStatsProto.newBuilder()
                    .setBones(ModelRenderTargetLoader.geoModel(definition, "main").bones().size()).build())
                .addAllRoamingFields(declared).build();
            var info = InfoProto.newBuilder().setProperties(properties.toBuilder().setModelId(MODEL_ID).build())
                .setSettings(SettingsProto.newBuilder().setDefaultTexture("main").build()).build();
            var common = CommonProto.newBuilder();
            if (!strings.userFunctions().isEmpty())
                common.setStringsBlobId(writer.addProtoBlob(strings, 0));
            writer.setManifest(ManifestProto.newBuilder().addRenderTargets(player).setInfo(info)
                .setCommonAssets(common.build()).build());
            writer.write(output);
        }
        return open(name);
    }

    ManagedContainer open(String name) throws IOException {
        var location = new CatalogLocation(CatalogRootKind.BUILTIN, new ModelPath(name));
        var container = ManagedContainer.openDirect(root.resolve(name + ".mxc"), location);
        track(container.representation());
        return container;
    }

    ResourceLease acquire(String texture, ModelResourcePurpose purpose) {
        return acquire(content, texture, purpose, loader.bakeProfile());
    }

    ResourceLease acquire(ManagedContainer source, BakeProfile profile) {
        return acquire(source, "main", ModelResourcePurpose.FULL, profile);
    }

    ResourceLease acquire(ManagedContainer source, String texture, ModelResourcePurpose purpose, BakeProfile profile) {
        return acquire(source, texture, purpose, profile, true);
    }

    ResourceLease acquire(ManagedContainer source, String texture, ModelResourcePurpose purpose, BakeProfile profile,
        boolean builtin) {
        var binding = purpose.isGui() ? loader.linkInterpreterBinding(builtin, AbstractClientPlayer.class)
            : loader.expressionBinding(builtin, AbstractClientPlayer.class);
        return acquire(source, texture, purpose, profile, builtin, binding);
    }

    ResourceLease acquireUnbound(ManagedContainer source, String texture) {
        return acquire(source, texture, ModelResourcePurpose.FULL, loader.bakeProfile(), false,
            loader.expressionBinding(false));
    }

    ResourceLease acquire(ManagedContainer source, String texture, ModelResourcePurpose purpose, BakeProfile profile,
        boolean builtin, ExpressionBinding binding) {
        var key = new RenderTargetKey("player", texture, profile, binding, purpose);
        var request = new ResourceRequest(source.modelId(), "player", texture, profile, binding, purpose);
        return cache.getOrStart(request, source, key,
            (work,
                completion) -> work.onCancel(loader.load(work.cancelled(), work.dispatch(), source, key, builtin, this,
                    null, ModelResourceFailures.none(), completion)),
            (id, candidate, current) -> true, this, WorkPriority.BACKGROUND);
    }

    java.util.Optional<ResourceLease> findReady(String texture) {
        var profile = loader.bakeProfile();
        var binding = loader.expressionBinding(true, AbstractClientPlayer.class);
        var key = new RenderTargetKey("player", texture, profile, binding, ModelResourcePurpose.FULL);
        var request =
            new ResourceRequest(content.modelId(), "player", texture, profile, binding, ModelResourcePurpose.FULL);
        return cache.findReady(request, content, key, (id, candidate, current) -> true);
    }

    AcquireResult complete(ResourceLease lease) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (lease.poll() instanceof AcquireResult.Pending && System.nanoTime() < deadline) {
            cache.tick();
            Thread.sleep(1);
        }
        assertFalse(lease.poll() instanceof AcquireResult.Pending, "target preparation timed out");
        return lease.poll();
    }

    ModelRenderTarget ready(ResourceLease lease) throws InterruptedException {
        var result = complete(lease);
        if (result instanceof AcquireResult.Failed failure)
            fail("target preparation failed", failure.failure().cause());
        var target = assertInstanceOf(AcquireResult.Ready.class, result).target();
        targets.add(target);
        return target;
    }

    @Override
    public void close() throws Exception {
        cache.close();
        targets.forEach(ModelRenderTarget::close);
        loader.close();
        scheduler.shutdown();
        scheduler.awaitTermination();
    }

    static ByteBuffer encode(GeoModelProto geometry) throws Exception {
        return ByteBuffer.wrap(ProtoUtil.serializeToArray(geometry));
    }
}
