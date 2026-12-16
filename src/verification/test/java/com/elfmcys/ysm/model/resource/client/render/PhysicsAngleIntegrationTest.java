package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelExporter;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.model.storage.TestPreviews;
import com.elfmcys.ysm.natives.render.NativePhysicsAsset;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsConeLimitProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsMode;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsNoneProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuatProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsRigidBodyProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSphereProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsStiffnessSpringProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSwingTwistLimitProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto;
import com.elfmcys.ysm.testutil.DerivedStorageTestScope;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
@ExtendWith({NativeLibraryExtension.class, DerivedStorageTestScope.class})
public class PhysicsAngleIntegrationTest {
    private static final double ANGLE_EPSILON = 0.015;
    private static final int ATTRIBUTE_STRIDE = 14;
    private static final AtomicInteger ASSET_CREATIONS = new AtomicInteger();
    private static final AtomicInteger WORLD_CREATIONS = new AtomicInteger();
    private static volatile Thread rejectWorld;
    private static final PhysicsVec3Proto ZERO = PhysicsVec3Proto.newBuilder().setX(0).setY(0).setZ(0).build();
    private static final PhysicsQuatProto IDENTITY =
        PhysicsQuatProto.newBuilder().setX(0).setY(0).setZ(0).setW(1).build();

    public static void assetCreation() {
        ASSET_CREATIONS.incrementAndGet();
    }

    public static boolean worldCreation() {
        WORLD_CREATIONS.incrementAndGet();
        return Thread.currentThread() != rejectWorld;
    }

    public static int worldAttempts() {
        return WORLD_CREATIONS.get();
    }

    public static void rejectWorldDuring(Runnable attempt) {
        rejectWorld = Thread.currentThread();
        try {
            attempt.run();
        } finally {
            rejectWorld = null;
        }
    }

    @BeforeAll
    static void initializeHost() throws ReflectiveOperationException {
        RenderTargetPreparationFixture.initializeHost();
    }

    private record Interval(int min, int max) {
        Interval(int single) {
            this(single, single);
        }

        boolean contains(double value) {
            return value >= min - ANGLE_EPSILON && value <= max + ANGLE_EPSILON;
        }
    }

    private enum Behavior {
        REJECT, NON_FINITE, REVERSE, INTERIOR, WIDE, NARROW, CONE
    }

    private enum Topology {
        PARENT_EDGE, TWO_ROOTS
    }

    private record Limits(String name, Interval twist, Interval y, Interval z, Behavior behavior) {
        @Override
        public String toString() {
            return name;
        }

        boolean rejected() {
            return behavior == Behavior.REJECT || behavior == Behavior.NON_FINITE;
        }

        String raw() {
            if (behavior == Behavior.CONE) {
                return """
                    {"type":"CONE","twist_min":%d,"twist_max":%d,"cone_half_angle":30}
                    """.formatted(twist.min(), twist.max());
            }
            return """
                {"type":"SWING_TWIST","twist_min":%d,"twist_max":%d,
                 "swing_y_min":%d,"swing_y_max":%d,"swing_z_min":%d,"swing_z_max":%d}
                """.formatted(twist.min(), twist.max(), y.min(), y.max(), z.min(), z.max());
        }

        PhysicsJointProto radiansJoint() {
            var joint = PhysicsJointProto.newBuilder().setBodyA(0).setBodyB(1).setAnchorPosition(ZERO)
                .setAnchorRotation(IDENTITY).setTranslationLimitMin(ZERO).setTranslationLimitMax(ZERO)
                .setStiffness(PhysicsStiffnessSpringProto.newBuilder().setLinearStiffness(ZERO)
                    .setAngularStiffness(ZERO).build());
            if (behavior == Behavior.CONE) {
                return joint.setCone(PhysicsConeLimitProto.newBuilder().setTwistMin(radians(twist.min()))
                    .setTwistMax(radians(twist.max())).setConeHalfAngle(radians(30)).build()).build();
            }
            return joint.setSwingTwist(PhysicsSwingTwistLimitProto.newBuilder().setTwistMin(radians(twist.min()))
                .setTwistMax(radians(twist.max())).setSwingYMin(radians(y.min())).setSwingYMax(radians(y.max()))
                .setSwingZMin(radians(z.min()))
                .setSwingZMax(behavior == Behavior.NON_FINITE ? Float.NaN : radians(z.max())).build()).build();
        }
    }

    private static Stream<Limits> limits() {
        var zero = new Interval(0);
        var positiveEnd = new Interval(180);
        var negativeEnd = new Interval(-180);
        var coneWidth = new Interval(-30, 30);
        return Stream.of(
            new Limits("Y locked, no Z endpoint", zero, positiveEnd, new Interval(30, 45), Behavior.REVERSE),
            new Limits("Z locked, no Y endpoint", zero, new Interval(-45, -30), negativeEnd, Behavior.REVERSE),
            new Limits("antipode with nonzero twist", new Interval(20), positiveEnd, zero, Behavior.REVERSE),
            new Limits("negative Y endpoint and zero Z", new Interval(-10, 10), negativeEnd, new Interval(-15, 15),
                Behavior.REVERSE),
            new Limits("positive Y endpoint and only positive Z endpoint", zero, positiveEnd, new Interval(30, 180),
                Behavior.REVERSE),
            new Limits("opposite Y/Z endpoints", zero, positiveEnd, negativeEnd, Behavior.REVERSE),
            new Limits("Y endpoint with feasible interior", new Interval(20), new Interval(170, 180),
                new Interval(30, 45), Behavior.INTERIOR),
            new Limits("diagonal inside wide pyramid", zero, coneWidth, coneWidth, Behavior.WIDE),
            new Limits("diagonal outside narrow pyramid", zero, new Interval(-30, 20), coneWidth, Behavior.NARROW),
            new Limits("diagonal outside round cone", zero, coneWidth, coneWidth, Behavior.CONE),
            new Limits("Y above 180 degrees", zero, new Interval(170, 181), zero, Behavior.REJECT),
            new Limits("descending Y interval", zero, new Interval(180, 170), zero, Behavior.REJECT));
    }

    private static Stream<Arguments> cases() {
        return limits().flatMap(limits -> limits.rejected()
            ? Stream.of(Arguments.of(limits, Topology.PARENT_EDGE))
            : Stream.of(Arguments.of(limits, Topology.PARENT_EDGE), Arguments.of(limits, Topology.TWO_ROOTS)));
    }

    private static Stream<Arguments> m2Cases() {
        var zero = new Interval(0);
        return Stream.concat(cases(), Stream.of(Arguments.of(
            new Limits("non-finite Z upper bound", zero, new Interval(180), zero, Behavior.NON_FINITE),
            Topology.PARENT_EDGE)));
    }

    @ParameterizedTest(name = "{0} [{1}]")
    @MethodSource("cases")
    void rawAdmissionAndSolve(Limits limits, Topology topology, @TempDir Path root) throws Exception {
        if (limits.rejected()) {
            int assetsBefore = ASSET_CREATIONS.get();
            int worldsBefore = WORLD_CREATIONS.get();
            assertAngleDiagnostic(assertThrows(UncheckedIOException.class, () -> compileRaw(root, limits, topology)),
                "swing_y");
            var staging = root.resolve("staging");
            if (Files.exists(staging)) {
                try (var files = Files.list(staging)) {
                    assertEquals(0, files.count(), "rejected raw left a staged candidate");
                }
            }
            assertCreations(assetsBefore, worldsBefore, 0, 0);
            return;
        }
        try (var fixture = new RenderTargetPreparationFixture(root)) {
            var raw = ManagedContainer.openDirect(compileRaw(root, limits, topology), fixture.content.location());
            try (var ignored = raw.representation()) {
                exportReopenAndSolve(fixture, raw, limits, topology, "raw", "skin");
            }
        }
    }

    @ParameterizedTest(name = "{0} [{1}]")
    @MethodSource("m2Cases")
    void m2AdmissionAndSolve(Limits limits, Topology topology, @TempDir Path root) throws Exception {
        try (var fixture = new RenderTargetPreparationFixture(root)) {
            int assetsBefore = ASSET_CREATIONS.get();
            int worldsBefore = WORLD_CREATIONS.get();
            var m2 = fixture.write("independent-m2", radiansModel(limits, topology), List.of());
            if (limits.rejected()) {
                String field = limits.behavior() == Behavior.NON_FINITE ? "swing_z_max" : "swing_y";
                assertContentDiagnostic(assertThrows(AssetLoadException.class,
                    () -> m2.modelFile().getPlayer().readDefinition(() -> false, m2.chunks())), field);
                var output = root.resolve("rejected.mxc");
                assertContentDiagnostic(assertThrows(AssetLoadException.class, () -> ModelExporter.export(m2,
                    TestPreviews.blank(), output, null, replacement -> fail("rejected M2 reached export commit"))),
                    field);
                assertFalse(Files.exists(output));
                var result = load(fixture, m2, "main");
                var failure = assertInstanceOf(ModelRenderTargetLoader.LoadResult.Failed.class, result);
                assertContentDiagnostic(assertInstanceOf(AssetLoadException.class, failure.failure().cause()), field);
                assertCreations(assetsBefore, worldsBefore, 0, 0);
            } else {
                exportReopenAndSolve(fixture, m2, limits, topology, "m2", "main");
            }
        }
    }

    private static void exportReopenAndSolve(RenderTargetPreparationFixture fixture, ManagedContainer source,
        Limits limits, Topology topology, String entry, String texture) throws Exception {
        var empty = ModelDataProto.newBuilder().build();
        var id = fixture.content.representation().containerId();
        fixture.defaults.publishSources(Map.of("player/main",
            new DefaultAnimationRuntime.Source(id, "player", ExpressionSet.MAIN, empty, null), "player/first-person",
            new DefaultAnimationRuntime.Source(id, "player", ExpressionSet.FP_ARM, empty, null)), List.of());

        int assetsBefore = ASSET_CREATIONS.get();
        int worldsBefore = WORLD_CREATIONS.get();
        var output = fixture.root.resolve(entry + "-exported.mxc");
        ModelExporter.export(source, TestPreviews.blank(), output, null);
        var reopened = fixture.open(entry + "-exported");
        var admitted = reopened.modelFile().getPlayer().readDefinitionWithBindPose(() -> false, reopened.chunks());
        assertNotNull(admitted.physicsBindPose());
        var pose = admitted.physicsBindPose();
        int root = pose.indexOf("root");
        int child = pose.indexOf("child");
        assertEquals(-1, pose.bone(root).parentIndex());
        if (topology == Topology.PARENT_EDGE) {
            int pivot = pose.indexOf("pivot");
            assertEquals(root, pose.bone(pivot).parentIndex());
            assertEquals(pivot, pose.bone(child).parentIndex());
        } else {
            assertEquals(-1, pose.bone(child).parentIndex());
        }

        var physics = admitted.definition().physics().get("main");
        assertNotNull(physics);
        assertEquals(1, physics.joints().size());
        var expected = limits.radiansJoint();
        var joint = physics.joints().get(0);
        assertEquals(expected.rotationLimitCase(), joint.rotationLimitCase(), entry);
        if (limits.behavior() == Behavior.CONE) {
            assertEquals(expected.cone(), joint.cone(), entry);
        } else {
            assertEquals(expected.swingTwist(), joint.swingTwist(), entry);
        }

        var result = load(fixture, reopened, texture);
        if (result instanceof ModelRenderTargetLoader.LoadResult.Failed failure) {
            fail(entry + " target did not prepare", failure.failure().cause());
        }
        try (var candidate = assertInstanceOf(ModelRenderTargetLoader.LoadResult.Ready.class, result).candidate()) {
            var target = PhysicsTargetIntegrationTest.publish(candidate);
            var asset = assertInstanceOf(NativePhysicsAsset.class, target.physics().binding());
            var bones = target.playerResources().defaultVariant().mainModel().sortedBones().stream()
                .map(bone -> bone.name()).toList();
            var label = entry + " " + topology + " " + limits.name();
            var scene = new Scene(asset, bones, limits, topology, label);
            int worlds = assertSolve(scene, limits, label);
            assertCreations(assetsBefore, worldsBefore, 1, worlds);
        }
    }

    private static ModelRenderTargetLoader.LoadResult load(RenderTargetPreparationFixture fixture,
        ManagedContainer model, String texture) throws Exception {
        var pending = PhysicsTargetIntegrationTest.load(fixture, model, texture, WorkPriority.LOCAL_PLAYER);
        try {
            return pending.result().get(60, TimeUnit.SECONDS);
        } finally {
            if (!pending.result().isDone()) {
                pending.cancel().run();
            }
        }
    }

    private static void assertAngleDiagnostic(Throwable failure, String field) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null && cause.getMessage().contains(field)) {
                return;
            }
        }
        fail("expected a rotation_limit diagnostic", failure);
    }

    private static void assertContentDiagnostic(AssetLoadException failure, String field) {
        assertEquals(AssetLoadException.Reason.CONTENT, failure.reason());
        assertAngleDiagnostic(failure, field);
    }

    private static void assertCreations(int assetsBefore, int worldsBefore, int assets, int worlds) {
        assertEquals(assets, ASSET_CREATIONS.get() - assetsBefore, "NativePhysicsBinding.nCreate");
        assertEquals(worlds, WORLD_CREATIONS.get() - worldsBefore, "NativePhysicsWorld.nCreate");
    }

    private static Path compileRaw(Path root, Limits limits, Topology topology) throws IOException {
        var input = Files.createDirectory(root.resolve("raw"));
        Files.writeString(input.resolve("ysm.json"), """
            {"files":{"player":{"model":{"main":"main.json","arm":"arm.json"},
                                "texture":["skin.png"],"physics":"physics.json"}}}
            """);
        var bones = topology == Topology.PARENT_EDGE
            ? """
                {"name":"root"},{"name":"pivot","parent":"root"},{"name":"child","parent":"pivot"}
                """
            : """
                {"name":"root"},{"name":"child"}
                """;
        Files.writeString(input.resolve("main.json"), """
            {"minecraft:geometry":[{"bones":[%s]}]}
            """.formatted(bones));
        Files.writeString(input.resolve("arm.json"), """
            {"minecraft:geometry":[{"bones":[{"name":"root"}]}]}
            """);
        Files.writeString(input.resolve("physics.json"), """
            {"gravity":[0,0,0],"rigid_bodies":[
              {"mode":"MODE_0_BONE","bone":"root","shape":{"type":"none"},
               "local_position":[0,0,0],"local_rotation":[0,0,0,1],"collision_group":0,"non_collision_mask":0,
               "linear_damping":0,"angular_damping":0,"restitution":0,"friction":0},
              {"mode":"MODE_1_PHYSICS","bone":"child","shape":{"type":"sphere","radius":0.1},"mass":1,
               "local_position":[0,0,0],"local_rotation":[0,0,0,1],"collision_group":0,"non_collision_mask":0,
               "linear_damping":0,"angular_damping":0,"restitution":0,"friction":0}],
             "joints":[{"body_a":0,"body_b":1,"anchor_position":[0,0,0],"anchor_rotation":[0,0,0,1],
               "translation_limit_min":[0,0,0],"translation_limit_max":[0,0,0],"rotation_limit":%s,
               "spring":{"type":"STIFFNESS","linear_stiffness":[0,0,0],"angular_stiffness":[0,0,0]}}]}
            """.formatted(limits.raw()));
        var pixel = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
        pixel.setRGB(0, 0, 0xffffffff);
        assertTrue(ImageIO.write(pixel, "png", input.resolve("skin.png").toFile()));
        try (var source = new Directory(input)) {
            return ModelParser.compile(source, root.resolve("staging"), DefaultAnimationFilter.keepAll())
                .stagedContainer();
        }
    }

    private static ModelDataProto radiansModel(Limits limits, Topology topology) throws Exception {
        var root = bone("root").build();
        var child = bone("child");
        var geometry = topology == Topology.PARENT_EDGE
            ? RenderTargetPreparationFixture.geometry(root, bone("pivot").setParent("root").build(),
                child.setParent("pivot").build())
            : RenderTargetPreparationFixture.geometry(root, child.build());
        var anchor = body(PhysicsMode.MODE_0_BONE, "root").setNone(PhysicsNoneProto.newBuilder().build()).build();
        var dynamic = body(PhysicsMode.MODE_1_PHYSICS, "child").setMass(1)
            .setSphere(PhysicsSphereProto.newBuilder().setRadius(0.1f).build()).build();
        var physics = PhysicsModelProto.newBuilder().setGravity(ZERO).addRigidBodies(anchor).addRigidBodies(dynamic)
            .addJoints(limits.radiansJoint()).build();
        return ModelDataProto.newBuilder()
            .putGeoModels("main", RenderTargetPreparationFixture.encode(geometry))
            .putGeoModels("arm", RenderTargetPreparationFixture.encode(RenderTargetPreparationFixture.geometry(root)))
            .putPhysics("main", physics).build();
    }

    private static BoneProto.Builder bone(String name) {
        return BoneProto.newBuilder().setName(name).addPivot(0, 0, 0).addRotate(0, 0, 0);
    }

    private static PhysicsRigidBodyProto.Builder body(PhysicsMode mode, String bone) {
        return PhysicsRigidBodyProto.newBuilder().setMode(mode).setBone(bone).setLocalPosition(ZERO)
            .setLocalRotation(IDENTITY).setCollisionGroup(0).setNonCollisionMask(0).setLinearDamping(0)
            .setAngularDamping(0).setRestitution(0).setFriction(0);
    }

    private static int assertSolve(Scene scene, Limits limits, String label) {
        var behavior = limits.behavior();
        return switch (behavior) {
            case WIDE, NARROW, CONE -> {
                var diagonal = swing(25, 25);
                var rotation = scene.solve(Pose.fromRotation(diagonal), diagonal);
                var angles = report(label, limits, rotation);
                assertEquals(0, angles.twist(), ANGLE_EPSILON);
                switch (behavior) {
                    case WIDE -> {
                        assertEquals(25, angles.y(), ANGLE_EPSILON);
                        assertEquals(25, angles.z(), ANGLE_EPSILON);
                        double diagonalAngle =
                            Math.toDegrees(2 * Math.atan(Math.sqrt(2) * Math.tan(Math.toRadians(12.5))));
                        assertEquals(diagonalAngle, coneAngle(rotation), ANGLE_EPSILON);
                    }
                    case NARROW -> assertEquals(20, angles.y(), ANGLE_EPSILON);
                    case CONE -> assertEquals(30, coneAngle(rotation), ANGLE_EPSILON);
                    default -> throw new AssertionError(behavior);
                }
                yield 1;
            }
            case REVERSE -> {
                var h = Math.sqrt(0.5);
                for (var sign : new int[] {1, -1}) {
                    scene.solve(Pose.splitAntipode(sign > 0), new Quaterniond(0, sign * h, -sign * h, 0));
                }
                yield 2;
            }
            case INTERIOR -> {
                var inside = swing(175, 35).rotateX(Math.toRadians(20));
                var fromInside = scene.solve(Pose.fromRotation(inside), inside);
                report(label + " already in bounds", limits, fromInside);
                assertSameOrientation(inside, fromInside, "admitted interior pose moved");
                var fromRest = scene.solve(Pose.REST, new Quaterniond());
                report(label + " from rest", limits, fromRest);
                var outside = swing(175, 50).rotateX(Math.toRadians(20));
                var clamped = scene.solve(Pose.fromRotation(outside), outside);
                assertEquals(45, report(label + " from outside Z", limits, clamped).z(), ANGLE_EPSILON);
                yield 3;
            }
            case REJECT, NON_FINITE -> throw new AssertionError(behavior);
        };
    }

    private record Pose(double splitZ, Vector3d movingEuler) {
        private static final Pose REST = new Pose(0, new Vector3d());

        static Pose fromRotation(Quaterniond q) {
            double x = q.x(), y = q.y(), z = q.z(), w = q.w();
            // Bone samples use fixed-axis rotations in X, Y, Z order.
            return new Pose(0, new Vector3d(Math.atan2(2 * (w * x + y * z), 1 - 2 * (x * x + y * y)),
                Math.asin(2 * (w * y - z * x)), Math.atan2(2 * (w * z + x * y), 1 - 2 * (y * y + z * z))));
        }

        static Pose splitAntipode(boolean positiveY) {
            // The signed target is a half turn. Animation Euler conversion rounds the two quarter-turns.
            double z = positiveY ? Math.PI / 2 : -Math.PI / 2;
            return new Pose(z, new Vector3d(-Math.PI / 2, 0, -z));
        }
    }

    private record Scene(NativePhysicsAsset asset, List<String> bones, Limits limits, Topology topology, String label) {
        Quaterniond solve(Pose pose, Quaterniond expectedStart) {
            boolean parentEdge = topology == Topology.PARENT_EDGE;
            assertEquals(parentEdge ? 3 : 2, bones.size());
            int split = bones.indexOf(parentEdge ? "pivot" : "root");
            int moving = bones.indexOf("child");
            assertTrue(split >= 0 && moving >= 0, bones.toString());
            var attributes = new float[bones.size() * ATTRIBUTE_STRIDE];
            for (int offset = 0; offset < attributes.length; offset += ATTRIBUTE_STRIDE) {
                Arrays.fill(attributes, offset + 6, offset + 9, 1);
            }
            // The unbound pivot supplies the first quarter-turn without rotating the bound ancestor.
            attributes[split * ATTRIBUTE_STRIDE + 2] = (float)(parentEdge ? -pose.splitZ() : pose.splitZ());
            attributes[moving * ATTRIBUTE_STRIDE] = (float)pose.movingEuler().x();
            attributes[moving * ATTRIBUTE_STRIDE + 1] = (float)pose.movingEuler().y();
            attributes[moving * ATTRIBUTE_STRIDE + 2] = (float)pose.movingEuler().z();
            try (var world = NativePhysicsWorld.create(asset)) {
                world.setDebugContactCapture(true);
                assertEquals(NativePhysicsWorld.Result.RESET,
                    world.process(NativePhysicsWorld.Action.RESET, 0, 0, 0, 0, 0, 0, 0, 1, attributes).result());
                var start = relativeRotation(world);
                boolean reversed = limits.behavior() == Behavior.REVERSE;
                if (reversed) {
                    assertEquals(0, Math.hypot(start.x(), start.w()), 2e-7, "reset missed the reversed pose " + start);
                    assertEquals(1, start.dot(expectedStart), 1e-6, "signed reset orientation " + start);
                } else {
                    assertSameOrientation(expectedStart, start, "reset orientation " + start);
                }
                var rotation = start;
                var settled = start;
                for (int frame = 1; frame <= 135; frame++) {
                    var sample = world.process(NativePhysicsWorld.Action.ADVANCE, 1.0 / 60, 0, 0, 0, 0, 0, 0, 1,
                        attributes);
                    assertEquals(NativePhysicsWorld.Result.OK, sample.result());
                    assertEquals(1, sample.delta().size());
                    for (int field = 0; field < 7; field++) {
                        assertTrue(Float.isFinite(sample.delta().component(0, field)), "published pose is finite");
                    }
                    rotation = relativeRotation(world);
                    if (frame == 120) {
                        settled = rotation;
                    }
                    if (!reversed && (parentEdge || frame > 120)) {
                        assertLimits(label + " at frame " + frame, limits, rotation);
                        if (frame > 120) {
                            assertSameOrientation(settled, rotation, "steady-state angle drift at frame " + frame);
                        }
                    }
                }
                return rotation;
            }
        }
    }

    private record Angles(double twist, double y, double z) {
    }

    private static Quaterniond relativeRotation(NativePhysicsWorld world) {
        var snapshot = world.readDebugSnapshot();
        assertEquals(2, snapshot.bodyCount());
        assertEquals(1, snapshot.jointCount());
        var joint = snapshot.joint(0);
        assertEquals(0, joint.bodyA());
        assertEquals(1, joint.bodyB());
        // In this fixture the identity joint frames coincide with their corresponding body frames.
        return quaternion(snapshot.body(joint.bodyA())).conjugate().mul(quaternion(snapshot.body(joint.bodyB())))
            .normalize();
    }

    private static Quaterniond quaternion(PhysicsDebugSnapshot.Body body) {
        assertTrue(Float.isFinite(body.px()) && Float.isFinite(body.py()) && Float.isFinite(body.pz()));
        var result = new Quaterniond(body.qx(), body.qy(), body.qz(), body.qw());
        assertEquals(1, result.lengthSquared(), 1e-5, "snapshot orientation");
        return result;
    }

    private static void assertSameOrientation(Quaterniond expected, Quaterniond actual, String message) {
        double halfSin = Math.sqrt(Math.max(0, 1 - Math.pow(expected.dot(actual), 2)));
        assertEquals(0, Math.toDegrees(2 * Math.asin(halfSin)), ANGLE_EPSILON, message);
    }

    private static Quaterniond swing(double y, double z) {
        return new Quaterniond(0, Math.tan(Math.toRadians(y / 2)), Math.tan(Math.toRadians(z / 2)), 1).normalize();
    }

    private static double coneAngle(Quaterniond q) {
        var axis = q.transform(new Vector3d(1, 0, 0));
        return Math.toDegrees(Math.atan2(Math.hypot(axis.y(), axis.z()), axis.x()));
    }

    private static Angles readAngles(Quaterniond q) {
        double denominator = Math.hypot(q.x(), q.w());
        assertTrue(denominator > 0, "expected a defined swing and twist");
        var twist = new Quaterniond(q.x() / denominator, 0, 0, q.w() / denominator);
        var swing = new Quaterniond(q).mul(new Quaterniond(twist).conjugate());
        return new Angles(Math.IEEEremainder(Math.toDegrees(2 * Math.atan2(twist.x(), twist.w())), 360),
            Math.toDegrees(2 * Math.atan2(swing.y(), swing.w())),
            Math.toDegrees(2 * Math.atan2(swing.z(), swing.w())));
    }

    private static boolean inside(Limits limits, Angles angles) {
        return limits.twist().contains(angles.twist()) && (limits.behavior() == Behavior.CONE
            || limits.y().contains(angles.y()) && limits.z().contains(angles.z()));
    }

    private static Angles report(String label, Limits limits, Quaterniond q) {
        var result = assertLimits(label, limits, q);
        System.out.printf(Locale.ROOT, "%s: %s, primary axis %.6f degrees%n", label, result, coneAngle(q));
        return result;
    }

    private static Angles assertLimits(String label, Limits limits, Quaterniond q) {
        if (limits.behavior() == Behavior.CONE) {
            double cone = coneAngle(q);
            assertTrue(cone <= 30 + ANGLE_EPSILON, () -> label + " outside cone: " + cone);
        }
        var angles = readAngles(q);
        assertTrue(inside(limits, angles), () -> label + " outside limits: " + angles);
        return angles;
    }

    private static float radians(int degrees) {
        return (float)Math.toRadians(degrees);
    }
}
