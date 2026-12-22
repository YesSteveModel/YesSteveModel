package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.geckolib3.geo.RiderPose;
import com.elfmcys.ysm.geckolib3.geo.PhysicsRenderRoot;
import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoLocatorType;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoModel;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.elfmcys.ysm.geckolib3.model.provider.data.EntityModelData;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.natives.render.NativeBakedModel;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoPropertiesProto;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.IdentityHashMap;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;

import static com.elfmcys.ysm.client.entity.PlayerPoseSource.*;
import static com.elfmcys.ysm.natives.render.NativePhysicsWorld.Result.OK;
import static com.elfmcys.ysm.natives.render.NativePhysicsWorld.Result.RESET;
import static com.elfmcys.ysm.natives.render.PhysicsFixtures.asset;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class PlayerPosesIntegrationTest {
    private static final Object EPOCH = new Object();
    private static final ResourceLocation LEVEL = new ResourceLocation("ysm", "level");
    private static final GeoLocatorType LOCATORS = new GeoLocatorType(new ResourceLocation("ysm", "pose_test")) {};
    private static final RenderContext SHADOW_PASS = new RenderContext(true, true, false, false, false, false, false);

    @Test
    void compatibleTextureChangeDropsDrawsButKeepsTheSelectedWorld() throws Exception {
        try (var asset = asset(); var geometry = geometry();
            var poses = new PlayerPoses(new ModelRenderTarget.Physics(asset, null, null, "fixture"))) {
            var token = new Object();
            var bones = new AnimatedGeoModel(geometry);
            var first = produce(poses, request(WORLD, 1, 100, 0, null), bones, true, true, 0, SHADOW_PASS);
            poses.world.physics.startDebug(token);
            var paused = poses.world.physics.debugSnapshot();
            assertFalse(paused.contactsSampled());
            assertFalse(paused.hasGravityFactors());
            poses.clearOutputs();
            assertFalse(first.current(1, LEVEL, null, EPOCH));
            assertTrue(poses.world.physics.hasDebugSelection(token));
            assertSame(paused, poses.world.physics.debugSnapshot());
            assertSame(first.physicsSample, poses.world.physics.sampleIdentity(LEVEL, null, EPOCH));
            assertNull(poses.capture);
        }
    }

    @Test
    void sharedShadowInventoryWorldAndDollKeepTheSameCompletedWorldGeometry() throws Exception {
        try (var asset = asset(); var geometry = geometry();
            var poses = new PlayerPoses(new ModelRenderTarget.Physics(asset, null, null, "fixture"))) {
            var bones = new AnimatedGeoModel(geometry);
            var world = request(WORLD, 1, 100, 0, null);
            var shadow = produce(poses, world, bones, true, true, 0, SHADOW_PASS);
            var nativeView = shadow.modelState.getNativeState().getBonePoses();
            assertNotNull(nativeView);
            assertNotNull(shadow.physicsRoot);
            var inventory = request(INVENTORY, 1, 100, 20, null);
            var first = produce(poses, inventory, bones, false, false, 20, INVENTORY.context());
            assertFalse(poses.slot(INVENTORY).reusable(inventory));
            var turned = request(INVENTORY, 1, 100, 70, null);
            var second = produce(poses, turned, bones, false, false, 70, INVENTORY.context());
            assertSame(first.physicsSample, second.physicsSample);
            assertNotSame(first.physicsSample, shadow.physicsSample);
            assertFalse(first.current(1, LEVEL, null, EPOCH));
            assertTrue(second.current(1, LEVEL, null, EPOCH));
            assertEquals(20, first.animationData.lerpBodyRot);
            assertEquals(70, second.animationData.lerpBodyRot);
            assertNotEquals(inventory.physics().root().qy(), turned.physics().root().qy());
            assertEquals(0, inventory.physics().root().distanceSquared(turned.physics().root()));
            assertTrue(poses.world.reusable(world));
            var main = poses.world.draw(WORLD.context());
            var doll = poses.world.draw(PAPER_DOLL.context());
            assertSame(nativeView, main.modelState.getNativeState().getBonePoses());
            assertSame(nativeView, doll.modelState.getNativeState().getBonePoses());
            assertSame(main.physicsSample, doll.physicsSample);
            assertNull(doll.physicsRoot);
            assertSame(shadow.physicsRoot, main.physicsRoot);
            assertEquals(0, main.animationData.lerpBodyRot);
            assertTrue(main.ctx.isWorldBody());
            assertTrue(doll.ctx.paperDoll());
            assertTrue(shadow.ctx.irisShadow());

            var jump = new PlayerPhysicsSession.Discontinuity(null);
            assertFalse(shadow.current(1, LEVEL, jump, EPOCH));
            var landing = request(WORLD, 1, 100, 1, jump);
            assertFalse(poses.world.reusable(landing));
            var reset = produce(poses, landing, bones, false, false, 1, WORLD.context());
            assertNotSame(main.physicsSample, reset.physicsSample);
            assertTrue(poses.world.reusable(landing));
            assertFalse(reset.current(1, LEVEL, jump, null));
            poses.clearOutputs();
            assertFalse(reset.modelState.isValid());
            assertFalse(second.modelState.isValid());
            assertSame(reset.physicsSample, poses.world.physics.sampleIdentity(LEVEL, jump, EPOCH));
            var later = request(WORLD, 2, 100.5, 1, jump);
            var advanced = produce(poses, later, bones, true, false, 1, WORLD.context());
            assertEquals(OK, poses.world.physics.sample(LEVEL, jump, EPOCH).result());
            var next = request(WORLD, 3, 101, 2, jump);
            var newest = produce(poses, next, bones, true, false, 2, WORLD.context());
            assertNotNull(newest.physicsSample);
            assertNotSame(advanced.physicsSample, newest.physicsSample);
            assertFalse(advanced.current(3, LEVEL, jump, EPOCH));
            assertTrue(newest.current(3, LEVEL, jump, EPOCH));
        }
    }

    @Test
    void independentStartupLeavesWorldUnsampledAndFourLaterSourcesKeepPrivateHistories() throws Exception {
        try (var asset = asset(); var geometry = geometry();
            var poses = new PlayerPoses(new ModelRenderTarget.Physics(asset, null, null, "fixture"))) {
            var bones = new AnimatedGeoModel(geometry);
            var first = produce(poses, request(SHADOW, 1, 100, 0, null), bones, true, true, 0, SHADOW_PASS);
            assertNotNull(first.physicsSample);
            var body = produce(poses, request(WORLD, 1, 100, 0, null), bones, false, false, 0, WORLD.context());
            assertNull(body.physicsSample);
            assertNotSame(body.modelState, first.modelState);
            var samples = Collections.newSetFromMap(new IdentityHashMap<>());
            for (var source : new PlayerPoseSource[] {PAPER_DOLL, WORLD, INVENTORY, SHADOW}) {
                var current = request(source, 2, 101, 0, null);
                var step = poses.begin(current, source == PAPER_DOLL || source == WORLD, false);
                assertEquals(source == WORLD, step.tick);
                assertTrue(step.evaluate);
                step.complete(current, bones.getBoneAttributes(), 1);
                var sample = poses.slot(source).physics.sample(LEVEL, null, EPOCH);
                assertEquals(source == SHADOW ? OK : RESET, sample.result());
                assertTrue(samples.add(sample));
            }
            var valid = poses.world.physics.sample(LEVEL, null, EPOCH);
            var invalid = request(INVENTORY, 3, 102, 80, null);
            bones.getBoneAttributes()[6] = Float.NaN;
            poses.begin(invalid, false, false).complete(invalid, bones.getBoneAttributes(), 1);
            assertNull(poses.slot(INVENTORY).physics.sample(LEVEL, null, EPOCH));
            assertSame(valid, poses.world.physics.sample(LEVEL, null, EPOCH));
            poses.suspend();
            for (var source : PlayerPoseSource.values())
                assertNull(poses.slot(source).physics.sample(LEVEL, null, EPOCH));
        }
    }

    @Test
    void animationOnlyModelsKeepIndependentPoliciesAndRestoreOnlyOverwrittenBones() throws Exception {
        try (var geometry = geometry(); var poses = new PlayerPoses(null)) {
            var bones = new AnimatedGeoModel(geometry);
            var world = new PlayerPoses.Request(WORLD, 1, 0, null);
            var main = produce(poses, world, bones, true, true, 0, WORLD.context());
            assertTrue(poses.world.reusable(world));
            assertNull(main.physicsSample);
            var next = new PlayerPoses.Request(WORLD, 2, 0, null);
            var skipped = poses.begin(next, false, false);
            assertFalse(skipped.evaluate);
            skipped.complete(next, bones.getBoneAttributes(), 1);
            var doll = new PlayerPoses.Request(PAPER_DOLL, 2, 0, null);
            var extra = produce(poses, doll, bones, false, false, 0, PAPER_DOLL.context());
            assertTrue(poses.slot(PAPER_DOLL).reusable(doll));
            assertNotSame(main.modelState, extra.modelState);
            var restore = poses.begin(next, false, false);
            assertTrue(restore.evaluate);
            assertFalse(restore.tick);
            assertFalse(main.current(2, LEVEL, null, EPOCH));
            poses.close();
            assertFalse(main.modelState.isValid());
            assertFalse(extra.modelState.isValid());
        }
    }

    private PlayerPoses.Draw produce(PlayerPoses poses, PlayerPoses.Request request, AnimatedGeoModel bones,
        boolean tick, boolean initial, float yaw, RenderContext pass) {
        var step = poses.begin(request, tick, initial);
        assertEquals(tick, step.tick);
        assertTrue(step.evaluate);
        bones.getSortedBones().get(0).setRotationY((float)Math.toRadians(yaw));
        step.complete(request, bones.getBoneAttributes(), 1);
        var data = step.slot.extract(request, bones, null);
        assertNotNull(data);
        data.animationData = new EntityModelData();
        data.animationData.lerpBodyRot = yaw;
        data.installation = this;
        return (PlayerPoses.Draw)step.slot.draw(pass);
    }

    private static PlayerPoses.Request request(PlayerPoseSource source, long id, double tick, float yaw,
        PlayerPhysicsSession.Discontinuity event) {
        var root = source == INVENTORY ? PhysicsRenderRoot.inventory(yaw)
            : new PhysicsRenderRoot(1, 0, 0, 0, 0, 0, 0, 0, 0, 1, RiderPose.NONE);
        var physics = new PlayerPhysicsSession.Frame(id, LEVEL, tick, event, false, root, yaw, 0, false, null,
            PhysicsLodScheduler.LodMode.FULL, EPOCH);
        return new PlayerPoses.Request(source, id, (float)(tick % 1), physics);
    }

    private static GeoModel geometry() throws IOException {
        var root = BoneProto.newBuilder().setName("root").addPivot(16, 0, 0).addRotate(0, 0, 0).build();
        var child =
            BoneProto.newBuilder().setName("child").setParent("root").addPivot(16, 16, 0).addRotate(0, 0, 0).build();
        var model = GeoModelProto.newBuilder().addBones(root, child).setCubes(ByteBuffer.allocate(0))
            .setProperties(GeoPropertiesProto.newBuilder().setTextureWidth(1).setTextureHeight(1).build()).build();
        try (var input = ArrayBuffer.move(model.toByteArray()); var texture = NativeBuffer.allocate(4)) {
            var baked = NativeBakedModel.bake(input, 2, texture, 1, 1, false);
            return new GeoModel("pose", model, LOCATORS, baked);
        }
    }
}
