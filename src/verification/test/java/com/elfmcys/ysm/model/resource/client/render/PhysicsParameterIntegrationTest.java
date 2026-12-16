package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.client.physics.debug.PhysicsDebugHudTest;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelExporter;
import com.elfmcys.ysm.model.storage.TestPreviews;
import com.elfmcys.ysm.natives.render.NativePhysicsAsset;
import com.elfmcys.ysm.natives.render.NativePhysicsTemplate;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import com.elfmcys.ysm.testutil.DerivedStorageTestScope;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import java.nio.file.Files;
import java.nio.file.Path;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.elfmcys.ysm.model.resource.client.render.PhysicsTargetIntegrationTest.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
@ExtendWith({NativeLibraryExtension.class, DerivedStorageTestScope.class})
class PhysicsParameterIntegrationTest {
    private static final String BONES = """
        {"name":"P"},{"name":"H","parent":"P","pivot":[0,4,0]},
        {"name":"M","parent":"H","pivot":[0,8,0]},{"name":"T","parent":"M","pivot":[0,12,0]},
        {"name":"S","parent":"P","pivot":[3.2,4,0]}
        """;
    private static final double EPS = 1e-5;

    @BeforeAll
    static void initializeHost() {
        RenderTargetPreparationFixture.initializeHost();
    }

    @Test
    void rawReopenedAndReorderedSourcesReachTheSameWorldFields(@TempDir Path root) throws Exception {
        var input = PhysicsProgramBindingTest.compile(root, """
            {"gravity":[90,"v.n=(v.n??0)+1;return v.n==1?-120:0;",0],
             "rigid_bodies":[{"mode":"MODE_1_PHYSICS","shape":{"type":"sphere","radius":0.1},"mass":1,
                "active":"0","gravity_scale":"-2","gravity_falloff":"2","linear_damping":"1",
                "angular_damping":"0.5","immobile":"-1","friction":"-2","restitution":"3"}],
             "colliders":[{"bone":"P","shape":{"type":"SPHERE","radius":0.1},
                "active":false,"friction":"1.5","restitution":"0.6"}],
             "chains":[{"root_bone":"H","radius":0.05,"active":"1",
                "pull":{"curve":[0.8,0.2],"multiplier":"0.5"},
                "spring":{"curve":[0.8,0.8],"multiplier":"0.5"},
                "gravity":{"curve":[0,1],"multiplier":"-2"},"immobile":"2",
                "target_pose":{"animation_if":"1"},"limit_angle":"25"},
                {"root_bone":"S","radius":0.05}],
             "joints":[{"body_a":2,"body_b":4,"anchor_position":[0,0,0],"active":"0",
                "rotation_limit":{"type":"CONE","cone_half_angle":"190"},
                "spring":{"type":"STIFFNESS","linear_damping":"7","angular_damping":{"z":"9","x":"8"},
                 "linear_stiffness":["2",3,4],"angular_stiffness":[5,6,"-1"]}},
                {"body_a":2,"body_b":4,"anchor_position":[0,0,0],"active":false,
                 "rotation_limit":{"type":"SWING_TWIST"},
                 "spring":{"type":"FREQUENCY","linear_frequency_hz":["3",0,0],
                  "angular_frequency_hz":[0,"4",0],"linear_damping_ratio":[0,0,"5"],
                  "angular_damping_ratio":["6",0,0]}}],
             "distance_joints":[{"body_a":0,"body_b":1,"active":"1","min_distance":"-1","max_distance":"0.2",
                 "spring":{"type":"FREQUENCY","frequency_hz":"4","damping_ratio":"-1"}},
                {"body_a":0,"body_b":1,"active":false,"spring":{"type":"STIFFNESS","stiffness":"7","damping":"3"}}],
             "chain_links":[{"pairs":[["H","S"]],"anchor":"PIVOT","active":"1","stretch":"0.5",
                 "compress":"0.25","pull":"0.5","spring":"0.4"}]}
            """, BONES);
        try (var fixture = new RenderTargetPreparationFixture(root)) {
            publishDefaults(fixture);
            var raw = ManagedContainer.openDirect(input, fixture.content.location());
            try (var ignored = raw.representation(); var preview = TestPreviews.blank()) {
                assertSamples(fixture, raw, "skin");
                ModelExporter.export(raw, preview, root.resolve("export.mxc"), null);
            }
            Files.move(root.resolve("raw"), root.resolve("moved"));
            var reopened = fixture.open("export");
            assertSamples(fixture, reopened, "skin");
            var definition = reopened.view().getPlayer().readDefinition(() -> false, reopened.chunks());
            var physics = definition.physics().get("main");
            var sources = new ObjectArrayList<>(physics.sources());
            Collections.reverse(sources);
            var direct = definition.toBuilder().putPhysics("main", physics.withSources(sources)).build();
            assertSamples(fixture, fixture.write("direct", direct, List.of()), "main");
        }
    }

    private static void assertSamples(RenderTargetPreparationFixture fixture, ManagedContainer content, String texture)
        throws Exception {
        try (var request = fixture.acquireUnbound(content, texture); var runtime = new EntityExpressionRuntime()) {
            var target = fixture.ready(request);
            GuiSegmentResidencyTest.install(runtime, target.animationStore());
            var plan = target.physics().sample();
            var sample = plan.newSample();
            var bones = target.playerResources().defaultVariant().mainModel().sortedBones();
            var pose = attributes(bones.size());
            for (int i = 0; i < bones.size(); ++i)
                if (bones.get(i).name().equals("S"))
                    java.util.Arrays.fill(pose, i * 14 + 6, i * 14 + 9, 4);
            var asset = assertInstanceOf(NativePhysicsAsset.class, target.physics().binding());
            try (var world = NativePhysicsWorld.create(asset)) {
                world.setDebugContactCapture(true);
                assertTrue(evaluate(runtime, plan, sample));
                assertEquals(NativePhysicsWorld.Result.RESET,
                    world.process(NativePhysicsWorld.Action.RESET, 0, 0, 0, 0, 0, 0, 0, 1, pose, sample).result());
                var snapshot = world.readDebugSnapshot();
                assertFalse(snapshot.contactsSampled());
                assertEquals(new PhysicsDebugSnapshot.Vec3(60, -80, 0), snapshot.gravity());
                var body = snapshot.body(0);
                assertEquals(PhysicsDebugSnapshot.DisableReason.AUTHOR, body.disableReason());
                assertEquals(-2, body.gravityScale());
                assertEquals(1, body.gravityFalloff());
                assertEquals(Math.log(10000), body.linearDecayRate(), EPS);
                assertEquals(Math.log(2), body.angularDecayRate(), EPS);
                assertEquals(0, body.immobile());
                assertEquals(0, body.friction());
                assertEquals(1, body.restitution());
                assertFalse(snapshot.body(1).active());
                assertEquals(1.5f, snapshot.body(1).friction());
                assertEquals(0.6f, snapshot.body(1).restitution());
                assertSprings(snapshot);
                var edge = snapshot.distanceJoint(0);
                assertTrue(edge.active());
                assertEquals(PhysicsDebugSnapshot.ConstraintDisableReason.ENDPOINT, edge.disableReason());
                assertEquals(0, edge.minDistance());
                assertEquals(0.2, edge.maxDistance(), EPS);
                assertEquals(4, edge.springP1());
                assertEquals(0, edge.springP2());
                assertFalse(snapshot.distanceJoint(1).active());
                assertEquals(7, snapshot.distanceJoint(1).springP1());
                assertEquals(3, snapshot.distanceJoint(1).springP2());
                var link = snapshot.distanceJoint(2);
                assertTrue(link.enabled());
                assertEquals(3, link.springP1());
                assertEquals(0.96, link.springP2(), EPS);
                assertEquals(0.3, link.minDistance(), EPS);
                assertEquals(0.6, link.maxDistance(), EPS);
                assertTrue(evaluate(runtime, plan, sample));
                assertEquals(NativePhysicsWorld.Result.OK, world
                    .process(NativePhysicsWorld.Action.ADVANCE, 1.0 / 60, 0, 0, 0, 0, 0, 0, 1, pose, sample).result());
                assertEquals(new PhysicsDebugSnapshot.Vec3(90, 0, 0), world.readDebugSnapshot().gravity());
            }
        }
    }

    private static void assertSprings(PhysicsDebugSnapshot snapshot) {
        var stiffness = snapshot.joint(0);
        assertFalse(stiffness.active());
        assertEquals(Math.PI, stiffness.coneHalfAngle(), EPS);
        assertEquals(new PhysicsDebugSnapshot.Vec3(2, 3, 4), stiffness.linearSpringP1());
        assertEquals(new PhysicsDebugSnapshot.Vec3(7, 7, 7), stiffness.linearSpringP2());
        assertEquals(new PhysicsDebugSnapshot.Vec3(5, 6, 0), stiffness.angularSpringP1());
        assertEquals(new PhysicsDebugSnapshot.Vec3(8, 0, 9), stiffness.angularSpringP2());
        var frequency = snapshot.joint(1);
        assertFalse(frequency.active());
        assertEquals(new PhysicsDebugSnapshot.Vec3(3, 0, 0), frequency.linearSpringP1());
        assertEquals(new PhysicsDebugSnapshot.Vec3(0, 0, 5), frequency.linearSpringP2());
        assertEquals(new PhysicsDebugSnapshot.Vec3(0, 4, 0), frequency.angularSpringP1());
        assertEquals(new PhysicsDebugSnapshot.Vec3(6, 0, 0), frequency.angularSpringP2());
        for (int i = 0; i < 3; i++) {
            assertEquals(-i, snapshot.body(3 + i).gravityScale(), EPS);
            assertEquals(1, snapshot.body(3 + i).immobile());
            var joint = snapshot.joint(2 + i);
            assertTrue(joint.enabled());
            assertEquals(PhysicsTargetPose.ANIMATION, joint.targetPose());
            assertEquals(Math.toRadians(25), joint.coneHalfAngle(), EPS);
            var hz = joint.angularSpringP1();
            var ratio = joint.angularSpringP2();
            for (var value : List.of(hz.x(), hz.y(), hz.z()))
                assertEquals(2 - i * 0.75, value, EPS);
            for (var value : List.of(ratio.x(), ratio.y(), ratio.z()))
                assertEquals(0.96, value, EPS);
        }
    }

    @Test
    void debugReadsOnlyCompletedValuesAsOverlappingDisableReasonsClear(@TempDir Path root) throws Exception {
        var input = PhysicsProgramBindingTest.compile(root, """
            {"gravity":["v.n=(v.n??0)+1;return v.n;",0,0],
             "rigid_bodies":[
              {"bone":"P","mode":"MODE_0_BONE","shape":{"type":"sphere","radius":0.15}},
              {"bone":"H","mode":"MODE_1_PHYSICS","shape":{"type":"sphere","radius":0.15},
               "mass":1,"active":"v.n>1","friction":"1.5","restitution":"0.25","linear_damping":"0.5",
               "gravity_scale":"-2","gravity_falloff":"0.75","immobile":"0.5"}],
             "joints":[{"body_a":0,"body_b":1,"anchor_position":[0,0,0],"active":"v.n>1",
              "target_pose":{"animation_if":"v.n==4"},
              "rotation_limit":{"type":"CONE","cone_half_angle":"v.n*10"},
              "spring":{"type":"STIFFNESS","linear_stiffness":[0,0,0],
               "angular_stiffness":[1,"2",3],"angular_damping":{"z":"4"}}}],
             "distance_joints":[{"body_a":0,"body_b":1,"active":"v.n>1",
              "min_distance":"0.1","max_distance":"0.4",
              "spring":{"type":"FREQUENCY","frequency_hz":"3","damping_ratio":"0.5"}}]}
            """, BONES);
        try (var fixture = new RenderTargetPreparationFixture(root)) {
            publishDefaults(fixture);
            var raw = PhysicsProgramBindingTest.copy(fixture, input);
            try (var request = fixture.acquireUnbound(raw, "skin"); var runtime = new EntityExpressionRuntime()) {
                var target = fixture.ready(request);
                GuiSegmentResidencyTest.install(runtime, target.animationStore());
                var plan = target.physics().sample();
                var sample = plan.newSample();
                var bones = target.playerResources().defaultVariant().mainModel().sortedBones();
                var pose = attributes(bones.size());
                int h = 0;
                while (!bones.get(h).name().equals("H"))
                    ++h;
                var asset = assertInstanceOf(NativePhysicsAsset.class, target.physics().binding());
                try (var world = NativePhysicsWorld.create(asset)) {
                    world.setDebugContactCapture(true);
                    for (int n = 1; n <= 5; ++n) {
                        pose[h * 14 + 6] = n < 3 ? 0 : 1;
                        pose[h * 14 + 9] = pose[h * 14 + 10] = n < 4 ? 1 : 0;
                        assertTrue(evaluate(runtime, plan, sample));
                        var action = n == 1 ? NativePhysicsWorld.Action.RESET : NativePhysicsWorld.Action.ADVANCE;
                        assertEquals(n == 1 ? NativePhysicsWorld.Result.RESET : NativePhysicsWorld.Result.OK,
                            world.process(action, 1.0 / 60, 0, 0, 0, 0, 0, 0, 1, pose, sample).result());
                        var snapshot = world.readDebugSnapshot();
                        assertEquals(n, snapshot.gravity().x());
                        if (n == 4) {
                            assertEquals(1, snapshot.joint(0).animationX(), EPS);
                            assertEquals(0.15, snapshot.body(1).radiusOrX(), EPS);
                        }
                        PhysicsDebugHudTest.checkCompletedSample(asset.debugDefinition(), snapshot, n);
                        world.setDebugContactCapture(false);
                        world.setDebugContactCapture(true);
                        assertFalse(world.readDebugSnapshot().contactsSampled());
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        """
        {"chains":[{"root_bone":"H","radius":{"curve":[0.05,2e38],"multiplier":"2"},
            "twist_limit":["r.tail=1;return -5;",20]}]}
        """, """
        {"rigid_bodies":[{"mode":"MODE_1_PHYSICS","bone":"M","shape":{"type":"sphere","radius":"0"},
            "mass":"r.tail=1;return 0.2;"}]}
        """, """
        {"chains":[{"root_bone":"H","radius":0.05,"twist_limit":["30",20]},
            {"root_bone":"S","radius":"r.tail=1;return 0.1;"}]}
        """})
    void invalidInitialValueStopsBeforeTheNextProgramWithoutBuildingAWorld(String json, @TempDir Path root)
        throws Exception {
        var path = PhysicsProgramBindingTest.compile(root, json, BONES);
        try (var fixture = new RenderTargetPreparationFixture(root)) {
            publishDefaults(fixture);
            var input = PhysicsProgramBindingTest.copy(fixture, path);
            try (var lease = fixture.acquireUnbound(input, "skin"); var runtime = new EntityExpressionRuntime()) {
                var target = fixture.ready(lease);
                var plans = target.physics();
                assertInstanceOf(NativePhysicsTemplate.class, plans.binding());
                assertNull(plans.sample());
                GuiSegmentResidencyTest.install(runtime, target.animationStore());
                assertFalse(evaluate(runtime, plans.initial(), plans.initial().newSample()));
                assertEquals(0, runtime.roamingState().orElseThrow().read((short)0));
            }
        }
    }

    @Test
    void reversedAngleChecksTheNewFirstEndAndStopsBeforeAnUnrelatedAxis(@TempDir Path root) throws Exception {
        var path = PhysicsProgramBindingTest.compile(root, """
            {"rigid_bodies":[{"mode":"MODE_0_BONE","bone":"P","shape":{"type":"none"}},
              {"mode":"MODE_1_PHYSICS","bone":"H","shape":{"type":"capsule","radius":0.05,"half_height":0.1},
               "mass":0.1}],
             "joints":[{"body_a":0,"body_b":1,"spring":{"type":"FREQUENCY"},"rotation_limit":{"type":"SWING_TWIST",
               "twist_min":"v.i==1?100:(v.i==2?40:-240)",
               "twist_max":"v.i=(v.i??0)+1;return v.i==1?240:30;",
               "swing_y_min":"r.tail=r.tail+1;return -10;"}}]}
            """, BONES);
        try (var fixture = new RenderTargetPreparationFixture(root)) {
            var input = PhysicsProgramBindingTest.copy(fixture, path);
            var original = input.view().getPlayer().readDefinition(() -> false, input.chunks());
            var sources = new ObjectArrayList<>(original.physics().get("main").sources());
            Collections.swap(sources, 0, 1);
            var model =
                original.toBuilder().putPhysics("main", original.physics().get("main").withSources(sources)).build();
            var reordered = fixture.write("reordered", model, List.of("tail"));
            publishDefaults(fixture);
            try (var lease = fixture.acquireUnbound(reordered, "main"); var runtime = new EntityExpressionRuntime()) {
                var target = fixture.ready(lease);
                var template = assertInstanceOf(NativePhysicsTemplate.class, target.physics().binding());
                GuiSegmentResidencyTest.install(runtime, target.animationStore());
                var plan = target.physics().initial();
                var values = plan.newSample();
                assertTrue(evaluate(runtime, plan, values));
                assertEquals(Math.PI, values[0], EPS);
                assertEquals(Math.toRadians(100), values[1], EPS);
                assertFalse(evaluate(runtime, plan, values));
                assertEquals(1, runtime.roamingState().orElseThrow().read((short)0));
                assertTrue(evaluate(runtime, plan, values));
                assertEquals(Math.toRadians(30), values[0], EPS);
                assertEquals(-Math.PI, values[1], EPS);
                assertEquals(Math.toRadians(-10), values[2], EPS);
                assertEquals(2, runtime.roamingState().orElseThrow().read((short)0));
                try (var asset = template.resolve(values); var world = NativePhysicsWorld.create(asset)) {
                    world.setDebugContactCapture(true);
                    assertEquals(NativePhysicsWorld.Result.RESET, world.process(NativePhysicsWorld.Action.RESET,
                        0, 0, 0, 0, 0, 0, 0, 1, attributes(asset.boneCount())).result());
                    var joint = world.readDebugSnapshot().joint(0);
                    assertEquals(-Math.PI, joint.twistMin(), EPS);
                    assertEquals(Math.toRadians(30), joint.twistMax(), EPS);
                    assertEquals(Math.toRadians(-10), joint.swingYMin(), EPS);
                }
            }
        }
    }

    private static boolean evaluate(EntityExpressionRuntime runtime, PhysicsParameterPlan plan, float[] sample) {
        return runtime.update(PhysicsProgramBindingTest.INPUTS, evaluation -> plan.evaluate(evaluation, sample));
    }

    @Test
    void lastDynamicEndOwnsTheWindowCheckEvenWhenMaximumComesFirst(@TempDir Path root) throws Exception {
        var input = PhysicsProgramBindingTest.compile(root, """
            {"chains":[{"root_bone":"H","radius":0.05}],
             "distance_joints":[{"body_a":0,"body_b":1,
               "min_distance":"v.i==1?0.4:(v.i==3?0.3:0.1)",
               "max_distance":"v.i=(v.i??0)+1;return v.i==1?0.5:0.2;",
               "spring":{"type":"FREQUENCY","frequency_hz":"v.n=(v.n??0)+1;return v.n;"}}]}
            """, BONES);
        try (var fixture = new RenderTargetPreparationFixture(root)) {
            publishDefaults(fixture);
            var raw = PhysicsProgramBindingTest.copy(fixture, input);
            var model = raw.view().getPlayer().readDefinition(() -> false, raw.chunks());
            var sources = new ObjectArrayList<>(model.physics().get("main").sources());
            Collections.swap(sources, 0, 1);
            var content = fixture.write("reversed",
                model.toBuilder().putPhysics("main", model.physics().get("main").withSources(sources)).build(),
                List.of());
            try (var request = fixture.acquireUnbound(content, "main"); var runtime = new EntityExpressionRuntime()) {
                var target = fixture.ready(request);
                GuiSegmentResidencyTest.install(runtime, target.animationStore());
                var plan = target.physics().sample();
                var sample = plan.newSample();
                assertTrue(evaluate(runtime, plan, sample));
                assertArrayEquals(new float[] {0.5f, 0.4f, 1}, sample, 1e-5f);
                // The previous lower bound is too high for the new window.
                assertTrue(evaluate(runtime, plan, sample));
                assertArrayEquals(new float[] {0.2f, 0.1f, 2}, sample, 1e-5f);
                assertFalse(evaluate(runtime, plan, sample));
                assertTrue(evaluate(runtime, plan, sample));
                assertArrayEquals(new float[] {0.2f, 0.1f, 3}, sample, 1e-5f);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"""
        {"chains":[{"root_bone":"H","radius":0.05}],
         "distance_joints":[{"body_a":0,"body_b":1,"anchor_a":[0,0,0],"anchor_b":[0.2,0,0],
           "min_distance":"v.i=(v.i??0)+1;return v.i==1?0.3:0.2;"}]}
        """, """
        {"chains":[{"root_bone":"H","radius":0.05,
           "gravity":{"curve":[0,2e38],"multiplier":"v.i=(v.i??0)+1;return v.i==1?2:0;"}}]}
        """, """
        {"chains":[{"root_bone":"H","radius":0.05}],
         "distance_joints":[{"body_a":0,"body_b":1,
           "spring":{"type":"STIFFNESS","stiffness":"v.i=(v.i??0)+1;return v.i-1;"}}]}
        """})
    void invalidPhysicalValueStopsOnlyThisBatch(String json, @TempDir Path root) throws Exception {
        var input = PhysicsProgramBindingTest.compile(root, json, BONES);
        try (var fixture = new RenderTargetPreparationFixture(root)) {
            publishDefaults(fixture);
            var raw = PhysicsProgramBindingTest.copy(fixture, input);
            try (var request = fixture.acquireUnbound(raw, "skin"); var runtime = new EntityExpressionRuntime()) {
                var target = fixture.ready(request);
                GuiSegmentResidencyTest.install(runtime, target.animationStore());
                var plan = target.physics().sample();
                var sample = plan.newSample();
                assertFalse(evaluate(runtime, plan, sample));
                assertTrue(evaluate(runtime, plan, sample));
                for (float value : sample)
                    assertTrue(Float.isFinite(value));
            }
        }
    }
}
