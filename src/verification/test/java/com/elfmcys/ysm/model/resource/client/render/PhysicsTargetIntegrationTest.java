package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailures;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.natives.Blake3;
import com.elfmcys.ysm.natives.render.NativeModelState;
import com.elfmcys.ysm.natives.render.NativePhysicsAsset;
import com.elfmcys.ysm.natives.render.NativePhysicsTemplate;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity;
import com.elfmcys.ysm.testutil.DerivedStorageTestScope;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.ResourceLocation;
import org.joml.Matrix4f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
class PhysicsTargetIntegrationTest {
    private static ModelDataProto fallingChild(boolean template) throws Exception {
        return fallingChild(template ? "2" : null);
    }

    static ModelDataProto fallingChild(String mass) throws Exception {
        var child = PhysicsSpecCompilerTest.definition().rigidBodies().get(1);
        // Admission normalizes this quaternion, so hashing the admitted message would identify different bytes.
        var falling = child.toBuilder().clearImmobileRefBone().clearImmobile().clearGravityFalloff().clearGravityScale()
            .setLinearDamping(0).setAngularDamping(0).setLocalRotation(child.localRotation().withW(2f));
        var physics = PhysicsModelProto.newBuilder();
        if (mass != null) {
            falling.clearMass();
            physics.addSources(PhysicsProgramBindingTest.body(PhysicsQuantity.MASS, mass));
        }
        return ModelDataProto.newBuilder()
            .putGeoModels("main", RenderTargetPreparationFixture.encode(PhysicsSpecCompilerTest.geometry()))
            .putGeoModels("arm", RenderTargetPreparationFixture.encode(RenderTargetPreparationFixture.geometry()))
            .putPhysics("main", physics.addRigidBodies(falling.build()).build()).build();
    }

    static void publishDefaults(RenderTargetPreparationFixture fixture) throws IOException {
        var empty = ModelDataProto.newBuilder().build();
        var id = fixture.content.representation().containerId();
        fixture.defaults.publishSources(Map.of("player/main",
            new DefaultAnimationRuntime.Source(id, "player", ExpressionSet.MAIN, empty, null), "player/first-person",
            new DefaultAnimationRuntime.Source(id, "player", ExpressionSet.FP_ARM, empty, null)), List.of());
    }

    record Pending(CompletableFuture<ModelRenderTargetLoader.LoadResult> result, Runnable cancel) {
    }

    static Pending load(RenderTargetPreparationFixture fixture, ManagedContainer content, String texture,
        WorkPriority priority) {
        var key = new RenderTargetKey("player", texture, fixture.loader.bakeProfile(),
            fixture.loader.expressionBinding(false, AbstractClientPlayer.class), ModelResourcePurpose.FULL);
        var result = new CompletableFuture<ModelRenderTargetLoader.LoadResult>();
        var cancel = fixture.loader.load(() -> false, fixture.scheduler.dispatch(priority), content, key, false,
            fixture, null, ModelResourceFailures.none(), (outcome, failure) -> {
                if (failure == null)
                    result.complete(outcome);
                else
                    result.completeExceptionally(failure);
            });
        return new Pending(result, cancel);
    }

    private static ModelRenderTargetLoader.ModelCandidate candidate(Pending pending) throws Exception {
        var result = pending.result.get(20, TimeUnit.SECONDS);
        if (result instanceof ModelRenderTargetLoader.LoadResult.Failed failed)
            fail("Resource preparation failed", failed.failure().cause());
        return assertInstanceOf(ModelRenderTargetLoader.LoadResult.Ready.class, result).candidate();
    }

    static ModelRenderTarget publish(ModelRenderTargetLoader.ModelCandidate candidate) throws Exception {
        return candidate.publish(textures -> {
            textures.close();
            return new HostTexturePublisher.PublishedTextureBinding(new ResourceLocation("ysm", "test-physics"),
                new TextureManager(null));
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bothTexturesShareOneBindingAndReturnTheirOwnPins(boolean template, @TempDir Path root) throws Exception {
        RenderTargetPreparationFixture.initializeHost();
        try (var fixture = new RenderTargetPreparationFixture(root)) {
            publishDefaults(fixture);
            var source = fallingChild(template);
            var hash = HexFormat.of().formatHex(Blake3.digest(out -> out.write(source.toByteArray())));
            var content = fixture.write("falling-child", source, List.of());
            var main = load(fixture, content, "main", WorkPriority.BACKGROUND);
            var blue = load(fixture, content, "blue", WorkPriority.LOCAL_PLAYER);
            try (var first = candidate(main); var second = candidate(blue)) {
                var a = publish(first);
                var b = publish(second);
                var physics = a.physics();
                var binding = physics.binding();
                assertEquals(hash, physics.definitionHash());
                assertEquals(1f, binding.debugDefinition().rigidBodies().get(0).localRotation().wUnsafe());
                assertEquals(1, binding.readLayout().boneIndex(0));
                assertEquals(template, physics.initial() != null);
                assertNull(physics.sample());
                assertTrue(a.isStateCompatible(b));
                assertSame(physics, b.physics());
                try (var failed = candidate(load(fixture, content, "main", WorkPriority.BACKGROUND))) {
                    assertThrows(IOException.class, () -> failed.publish(textures -> {
                        throw new IOException("texture publication failed");
                    }));
                }
                cancelQueued(fixture, content);
                first.close();
                assertSame(physics, b.physics());
                try (var resolved = template
                    ? assertInstanceOf(NativePhysicsTemplate.class, binding).resolve(new float[] {2}) : null;
                    var world = NativePhysicsWorld.create(resolved == null
                        ? assertInstanceOf(NativePhysicsAsset.class, binding) : resolved)) {
                    second.close();
                    second.close();
                    assertThrows(IllegalStateException.class, binding::get);
                    assertEquals(NativePhysicsWorld.Result.RESET,
                        world.process(NativePhysicsWorld.Action.RESET, 0, 0, 0, 0, 0, 0, 0, 1, attributes(2)).result());
                }
            }

            try (var gui = fixture.acquire(content, "main", ModelResourcePurpose.GUI, fixture.loader.bakeProfile());
                var plain = fixture.acquire(fixture.content, fixture.loader.bakeProfile())) {
                assertNull(fixture.ready(gui).physics());
                assertNull(fixture.ready(plain).physics());
            }
        }
    }

    static void cancelQueued(RenderTargetPreparationFixture fixture, ManagedContainer content) throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        fixture.scheduler.backgroundExecutor().execute(() -> {
            started.countDown();
            try {
                assertTrue(release.await(20, TimeUnit.SECONDS));
            } catch (InterruptedException failure) {
                throw new AssertionError(failure);
            }
        });
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS));
            var pending = load(fixture, content, "blue", WorkPriority.BACKGROUND);
            pending.cancel.run();
            var failed = assertInstanceOf(ModelRenderTargetLoader.LoadResult.Failed.class,
                pending.result.get(10, TimeUnit.SECONDS));
            assertInstanceOf(java.util.concurrent.CancellationException.class, failed.failure().cause());
        } finally {
            release.countDown();
        }
    }

    @Test
    void coldAndDiskGeometryDriveTheNamedChildAndLeaveItsRootStill(@TempDir Path root) throws Exception {
        RenderTargetPreparationFixture.initializeHost();
        try (var fixture = new RenderTargetPreparationFixture(root); var logs = new TraceTestScope();
            var ignored = StorageTrace.use(logs.client().context())) {
            logs.client().set(TraceCategory.RESOURCE, true);
            publishDefaults(fixture);
            var content = fixture.write("falling-child", fallingChild(false), List.of());
            String identity;
            try (var cold = candidate(load(fixture, content, "main", WorkPriority.BACKGROUND))) {
                var target = publish(cold);
                identity = assertFallingChild(target);
            }
            DerivedStorageTestScope.drain();
            try (var disk = candidate(load(fixture, content, "main", WorkPriority.BACKGROUND))) {
                assertEquals(identity, assertFallingChild(publish(disk)));
            }
            var messages = logs.events().stream().map(event -> event.getMessage().getFormattedMessage()).toList();
            for (String event : List.of("geometry_bake", "geometry_cache_load")) {
                assertEquals(
                    1, messages.stream()
                        .filter(line -> line.contains(event + " resource=" + identity + " result=success")).count(),
                    event);
            }
        }
    }

    private static String assertFallingChild(ModelRenderTarget target) {
        var model = target.playerResources().defaultVariant().mainModel();
        assertEquals(List.of("root", "child"), model.sortedBones().stream().map(bone -> bone.name()).toList());
        var attributes = attributes(2);
        var asset = assertInstanceOf(NativePhysicsAsset.class, target.physics().binding());
        try (var world = NativePhysicsWorld.create(asset); var state = NativeModelState.create()) {
            assertEquals(NativePhysicsWorld.Result.RESET,
                world.process(NativePhysicsWorld.Action.RESET, 0, 0, 0, 0, 0, 0, 0, 1, attributes).result());
            var after = world.process(NativePhysicsWorld.Action.ADVANCE, 0.1, 0, 0, 0, 0, 0, 0, 1, attributes);
            assertEquals(NativePhysicsWorld.Result.OK, after.result());
            assertEquals(1, after.delta().size());
            assertEquals(1, after.delta().boneIndex(0));
            float drop = after.delta().component(0, 1);
            assertTrue(drop < -0.01f, "A free dynamic bone must fall");
            assertTrue(state.extract(model.bakedModel(), attributes));
            var root = state.getBonePoses().getPose(0, new Matrix4f());
            var child = state.getBonePoses().getPose(1, new Matrix4f());
            assertTrue(state.extract(model.bakedModel(), attributes, after.delta()));
            assertEquals(root, state.getBonePoses().getPose(0, new Matrix4f()));
            assertEquals(child.m31() + drop, state.getBonePoses().getPose(1, new Matrix4f()).m31(), 1e-6f);
        }
        return model.identity();
    }

    static float[] attributes(int bones) {
        var values = new float[bones * 14];
        for (int i = 0; i < values.length; i += 14) {
            Arrays.fill(values, i + 6, i + 9, 1);
            values[i + 11] = 1;
        }
        return values;
    }
}
