package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.content.ModelExporter;
import com.elfmcys.ysm.model.storage.TestPreviews;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsRigidBodyProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSourceProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetProto;

import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

import static com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsObject.*;
import static com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity.*;
import static org.junit.jupiter.api.Assertions.*;

class PhysicsChainAuthoringTest {
    private static final double EPS = 1e-6;
    private static final String BONES = """
        {"name":"Head"},{"name":"Hair","parent":"Head"},
        {"name":"L","parent":"Hair","pivot":[1.6,0,0]},{"name":"L_tip","parent":"L","pivot":[1.6,-1.6,0]},
        {"name":"R","parent":"Hair","pivot":[-1.6,0,0]},{"name":"R_mid","parent":"R","pivot":[-1.6,-1.6,0]},
        {"name":"R_tip","parent":"R_mid","pivot":[-1.6,-3.2,0]},{"name":"Pin","parent":"Hair","pivot":[0,1.6,0]}
        """;
    private static final String SHARED = """
        {"root_bones":["R","L"],"pull":{"curve":[0.25,0.75],"multiplier":"v.strength"},
         "active":"v.show_hair","radius":{"curve":[0.04,0.02],"multiplier":"1 + 0.5 * r.size"},
         "self_collision":false,"inter_chain_collision":true,"endpoint_offset":[0,-0.1,0]}
        """;
    private static final String SWING = """
        "swing_limit":{"inward":5,"outward":[65,30],"side":15}
        """;

    @TempDir
    Path temp;

    @Test
    void sharesDeclarationsButKeepsPerRootTargetsAndLinkOrder() throws Exception {
        var model = compile(BONES, "{\"chains\":[" + SHARED + "]}");
        var bodies = model.rigidBodies();
        assertEquals(List.of("R.anchor", "R", "R_mid", "R_tip", "L.anchor", "L", "L_tip"),
            bodies.stream().map(PhysicsRigidBodyProto::nameUnsafe).toList());
        for (int i : List.of(0, 4)) {
            assertEquals("Hair", bodies.get(i).boneUnsafe());
            assertFalse(bodies.get(i).hasAdditionalInertia());
        }
        assertEquals(List.of(0, 1, 2, 4, 5), model.joints().stream().map(PhysicsJointProto::bodyAUnsafe).toList());
        assertEquals(List.of(1, 2, 3, 5, 6), model.joints().stream().map(PhysicsJointProto::bodyBUnsafe).toList());
        assertTrue(model.distanceJoints().isEmpty());
        assertInertias(model, 0.0045, 0.002, 0.0005, 0.002, 0.0005);
        assertEquals(bodies.get(1).nonCollisionSet(), bodies.get(3).nonCollisionSet());
        assertNotEquals(bodies.get(1).nonCollisionSet(), bodies.get(5).nonCollisionSet());

        var sources = model.sources();
        assertEquals(List.of(CHAIN_RADIUS, ACTIVE, CHAIN_PULL),
            sources.stream().map(PhysicsSourceProto::quantity).toList());
        var radius = sources.get(0).targets();
        assertEquals(List.of(1, 2, 3, 5, 6), radius.stream().map(PhysicsTargetProto::indexUnsafe).toList());
        assertEquals(List.of(0.04f, 0.03f, 0.02f, 0.04f, 0.02f),
            radius.stream().map(PhysicsTargetProto::baseUnsafe).toList());
        assertTrue(radius.stream().allMatch(t -> t.kind() == BODY && t.field() == RADIUS));
        var active = sources.get(1).targets();
        assertEquals(List.of(BODY, BODY, JOINT, BODY, JOINT, BODY, JOINT, BODY, BODY, JOINT, BODY, JOINT),
            active.stream().map(PhysicsTargetProto::kind).toList());
        assertEquals(List.of(0, 1, 0, 2, 1, 3, 2, 4, 5, 3, 6, 4),
            active.stream().map(PhysicsTargetProto::indexUnsafe).toList());
        var pull = sources.get(2).targets();
        assertEquals(15, pull.size());
        for (int i = 0; i < 15; ++i) {
            var t = pull.get(i);
            assertEquals(JOINT, t.kind());
            assertEquals(ANGULAR_FREQUENCY_HZ, t.field());
            assertEquals(i / 3, t.indexUnsafe());
            assertEquals(i % 3, t.axisUnsafe());
            assertEquals(List.of(0.25f, 0.5f, 0.75f, 0.25f, 0.75f).get(i / 3), t.baseUnsafe());
        }
        var linked = compile(BONES, """
            {"chains":[%s],"chain_links":[{"chains":["L","R"]}]}
            """.formatted(SHARED));
        assertEquals(bodies, linked.rigidBodies());
        assertEquals(1, linked.distanceJoints().size());
        var edge = linked.distanceJoints().get(0);
        assertEquals(6, edge.bodyAUnsafe());
        assertEquals(2, edge.bodyBUnsafe());
        assertEquals(0.10, edge.minDistanceUnsafe(), EPS);
        assertEquals(0.23, edge.maxDistanceUnsafe(), EPS);

        var split = compile(BONES, "{\"chains\":[" + SHARED.replace("[\"R\",\"L\"]", "[\"R\"]") + ","
            + SHARED.replace("[\"R\",\"L\"]", "[\"L\"]") + "]}");
        assertEquals(bodies, split.rigidBodies());
        assertEquals(model.joints(), split.joints());
        assertEquals(List.of(CHAIN_RADIUS, ACTIVE, CHAIN_PULL, CHAIN_RADIUS, ACTIVE, CHAIN_PULL),
            split.sources().stream().map(PhysicsSourceProto::quantity).toList());
        assertEquals(List.of(3, 7, 9, 2, 5, 6), split.sources().stream().map(s -> s.targets().size()).toList());
    }

    @Test
    void retainsForkAndRecomputesShapeDepthAndLoadAfterCuts() throws Exception {
        var params = "\"radius\":[0.06,0.03],\"pull\":[0.25,0.75],\"endpoint_offset\":[0,-0.1,0]";
        var fork = chain("\"root_bone\":\"Hair\",\"ignore_bones\":[\"Pin\"]," + params);
        assertEquals(fork, chain("\"root_bones\":[\"Hair\"],\"ignore_bones\":[\"Pin\"]," + params));
        assertTrue(fork.rigidBodies().get(1).hasSphere());
        assertInertias(fork, 0.0115, 0.002, 0.0005, 0.0045, 0.002, 0.0005);
        for (int i : List.of(2, 4))
            assertEquals(0.05, fork.rigidBodies().get(i).capsule().radiusUnsafe(), EPS);
        var cut = chain("\"root_bones\":[\"R\",\"L\"],\"ignore_bones\":[\"R_tip\"]," + params);
        assertInertias(cut, 0.002, 0.0005, 0.002, 0.0005);
        assertEquals(0.03, cut.rigidBodies().get(2).capsule().radiusUnsafe(), EPS);
        assertEquals(3.75, cut.joints().get(1).frequency().angularFrequencyHz().xUnsafe(), EPS);
        var mixed = chain("""
            "root_bones":["Pin","L"],"radius":{"curve":[0.04,0.02],"multiplier":"1"}
            """);
        assertInertias(mixed, 0, 0.0015, 0);
        assertEquals(List.of(0.04f, 0.04f, 0.02f),
            mixed.sources().get(0).targets().stream().map(PhysicsTargetProto::baseUnsafe).toList());
        assertTrue(mixed.rigidBodies().get(1).hasSphere());
        assertTrue(mixed.rigidBodies().get(3).hasCapsule());
        var simpleFork = chain("""
            "root_bone":"Hair","radius":0.1,"ignore_bones":["L_tip","R_mid","Pin"],"endpoint_offset":[0,-0.1,0]
            """);
        assertInertias(simpleFork, 0.003, 0.0005, 0.0005);
        var folded = chain("""
            "root_bone":"L","radius":0.1,"endpoint_offset":[0,0.1,0],"mass":[0.1,0.2]
            """);
        assertInertias(folded, 0.0035, 0.001);
    }

    @Test
    void preservesNewParameterOrderAndUnitsAcrossExport() throws Exception {
        var model = chain("""
            "root_bone":"R","angular_damping":{"curve":0.2,"multiplier":"2"},
            "linear_damping":{"curve":[0.2,0.6],"multiplier":"2"},"limit_angle":"30",
            "max_pull_frequency_hz":15,"pull":{"curve":[0.25,0.75],"multiplier":"2"},
            "twist_limit":["-10","20"],"radius":{"curve":0.03,"multiplier":"1"},"limit_pose":"ANIMATION"
            """);
        var sources = model.sources();
        assertEquals(
            List.of(CHAIN_RADIUS, TWIST_MIN, TWIST_MAX, CHAIN_PULL, CONE_HALF_ANGLE, LINEAR_DAMPING, ANGULAR_DAMPING),
            sources.stream().map(PhysicsSourceProto::quantity).toList());
        assertEquals(15, sources.get(3).maxPullFrequencyHzUnsafe());
        assertEquals(0.25, sources.get(3).targets().get(0).baseUnsafe(), EPS);
        assertEquals(List.of(0.2f, 0.4f, 0.6f),
            sources.get(5).targets().stream().map(PhysicsTargetProto::baseUnsafe).toList());
        assertTrue(sources.get(6).targets().stream().allMatch(t -> t.baseUnsafe() == 0.2f));
        for (var joint : model.joints()) {
            assertEquals(PhysicsTargetPose.ANIMATION, joint.limitPoseUnsafe());
            assertEquals(PhysicsTargetPose.ANIMATION, joint.targetPoseUnsafe());
            assertFalse(joint.cone().hasTwistMin() || joint.cone().hasTwistMax());
        }
        var defaults = chain("""
            "root_bone":"Pin","radius":"0.05","max_pull_frequency_hz":15,"target_pose":"ANIMATION"
            """);
        assertEquals(RADIUS, defaults.sources().get(0).quantity());
        assertFalse(defaults.sources().get(0).targets().get(0).hasBase());
        assertEquals(5.25, defaults.joints().get(0).frequency().angularFrequencyHz().zUnsafe(), EPS);
        assertEquals(PhysicsTargetPose.REST_POSE, defaults.joints().get(0).limitPoseUnsafe());
    }

    @Test
    void derivesAutomaticLeafCentersFromDirectGeometryAfterPruning() throws Exception {
        var bones = """
            {"name":"A","rotation":[0,0,90]},
            {"name":"B","parent":"A","pivot":[-16,0,0],"cubes":[
              {"origin":[-18.6,-1,-1],"size":[2,2,2],"uv":[0,0]}]},
            {"name":"C","parent":"B","pivot":[-16,0,0],"cubes":[
              {"origin":[-18.6,-1,-1],"size":[2,2,2],"pivot":[-16,0,0],"rotation":[0,0,90],"uv":[0,0]}]},
            {"name":"D","parent":"A","cubes":[{"origin":[-1,-1,-1],"size":[2,2,2],"uv":[0,0]}]},
            {"name":"E","parent":"A"}
            """;
        var auto = compile(bones, """
            {"chains":[{"root_bones":["B","D","E"],"radius":0.02,"endpoint_offset":"auto"}]}
            """);
        assertInertias(auto, 0.001, 0.001, 0, 0);
        for (int i : List.of(1, 4, 6))
            assertTrue(auto.rigidBodies().get(i).hasSphere());
        assertEquals(0.1, auto.rigidBodies().get(2).localPosition().yUnsafe(), EPS);
        assertAxis(auto, 1, 0, -1, 0, 0);
        assertAxis(auto, 0, 0, 0, 1, 0);
        var template = """
            {"chains":[{"root_bone":"B","ignore_bones":["C"],"radius":[0.01,0.02],"endpoint_offset":%s}]}
            """;
        for (var offset : List.of("\"auto\"", "[0.2,0,0]", "[0.2,0,0],\"endpoint_space\":\"LOCAL\"")) {
            var cut = compile(bones, template.formatted(offset));
            var body = cut.rigidBodies().get(1);
            assertEquals(0.1, body.localPosition().xUnsafe(), EPS);
            assertEquals(0.01, body.capsule().radiusUnsafe(), EPS);
            assertEquals(0.1, body.capsule().halfHeightUnsafe(), EPS);
            assertAxis(cut, 0, 0, 0, 1, 0);
        }
        var fixed = compile(bones, template.formatted("[0.2,0,0],\"endpoint_space\":\"MODEL\""));
        assertAxis(fixed, 0, 0, 1, 0, 0);
        assertEquals(-0.1, fixed.rigidBodies().get(1).localPosition().yUnsafe(), EPS);
        var partial = compile("""
            {"name":"P"},{"name":"F","parent":"P","cubes":[
              {"origin":[-1,-1,-1],"size":[2,2,2],"uv":{
                "north":{"uv":[0,0],"uv_size":[2,2]},"west":{"uv":[2,0],"uv_size":[2,2]}}}]}
            """, """
            {"chains":[{"root_bone":"F","radius":0.1,"endpoint_offset":"auto"}]}
            """);
        // Two adjacent faces share an edge. Six positions instead of eight indices shift X/Z by 1/3 pixel.
        var center = partial.rigidBodies().get(1).localPosition();
        assertEquals(-1.0 / 48, center.xUnsafe(), EPS);
        assertEquals(-1.0 / 48, center.zUnsafe(), EPS);
        var tiny = compile(bones, template.formatted("[0.00001,0,0]"));
        assertTrue(tiny.rigidBodies().get(1).hasCapsule());
    }

    @Test
    void mapsSwingDirectionsInEachRootFrameAndKeepsConeRollStable() throws Exception {
        var model = chain("""
            "root_bones":["R","L"],"radius":0.03,"endpoint_offset":[0,-0.1,0],"immobile_type":"ALL_MOTION",
            "twist_limit":["-12",20],
            """ + SWING);
        assertAxis(model, 0, 1, 1, 0, 0);
        assertAxis(model, 3, 1, -1, 0, 0);
        assertEquals(Math.toRadians(30), model.joints().get(2).swingTwist().swingZMaxUnsafe(), EPS);
        var front = compile("""
            {"name":"P"},{"name":"F","parent":"P","pivot":[0,0,-1]},
            {"name":"Q","pivot":[0,0,-4]},{"name":"Back","parent":"Q","pivot":[0,0,-3]}
            """, """
            {"chains":[{"root_bones":["F","Back"],"radius":0.03,"immobile_type":"ALL_MOTION",
            "endpoint_offset":[0,-0.1,0],"twist_limit":["-12",20],%s}]}
            """.formatted(SWING));
        assertAxis(front, 0, 0, 0, -1, 0);
        assertAxis(front, 0, 1, 0, 0, -1);
        assertAxis(front, 0, 2, 1, 0, 0);
        assertAxis(front, 1, 1, 0, 0, 1);
        assertEquals("P", front.rigidBodies().get(1).immobileRefBoneUnsafe());
        assertEquals("Q", front.rigidBodies().get(3).immobileRefBoneUnsafe());
        var limit = front.joints().get(0).swingTwist();
        assertFalse(limit.hasTwistMin());
        assertEquals(Math.toRadians(20), limit.twistMaxUnsafe(), EPS);
        assertEquals(Math.toRadians(-15), limit.swingYMinUnsafe(), EPS);
        assertEquals(Math.toRadians(15), limit.swingYMaxUnsafe(), EPS);
        assertEquals(Math.toRadians(-5), limit.swingZMinUnsafe(), EPS);
        assertEquals(Math.toRadians(65), limit.swingZMaxUnsafe(), EPS);
        var explicit =
            chain("\"root_bone\":\"Pin\",\"radius\":0.03," + SWING.replace("\"side\"", "\"normal\":[0,0,-3],\"side\""));
        assertAxis(explicit, 0, 1, 0, 0, -1);
        for (double z : List.of(-0.001, 0.001)) {
            var cone = chain("\"root_bone\":\"Pin\",\"radius\":0.01,\"endpoint_offset\":[-1,0," + z + "]");
            assertAxis(cone, 0, 1, 0, 1, 0);
            assertEquals(Math.toRadians(45), cone.joints().get(0).cone().coneHalfAngleUnsafe(), EPS);
        }
    }

    @Test
    void rejectsInvalidRootsAndKeepsElementDiagnostics() {
        for (String bad : List.of("null", "3", "true", "[]", "\"\"", "\"X\"", "\"L\"", "\"Head\"", "\"L_tip\"")) {
            var error = assertThrows(UncheckedIOException.class,
                () -> chain("\"radius\":0.1,\"root_bones\":[\"L\"," + bad + "]"));
            assertTrue(error.getMessage().contains("chains[0].root_bones[1]"), error::getMessage);
        }
        for (String invalid : List.of("", ",\"root_bones\":[]", ",\"root_bones\":\"R\"",
            ",\"root_bones\":[\"R\"],\"root_bone\":\"R\"", ",\"root_bones\":[\"L\",\"R\"],\"ignore_bones\":[\"Hair\"]",
            ",\"root_bones\":[\"L\",\"R\"],\"ignore_bones\":[\"R\"]",
            ",\"root_bones\":[\"R\"],\"ignore_bones\":[\"unknown\"]")) {
            assertThrows(UncheckedIOException.class, () -> chain("\"radius\":0.1" + invalid), invalid);
        }
        assertThrows(UncheckedIOException.class, () -> compile(BONES, """
            {"chains":[%s],"chain_links":[{"chains":["Hair","R"]}]}
            """.formatted(SHARED)));
    }

    @Test
    void rejectsInapplicableFieldsAndUnsampledInvalidKeys() {
        for (String invalid : List.of("\"endpoint_space\":\"LOCAL\"",
            "\"endpoint_space\":\"MODEL\",\"endpoint_offset\":\"auto\"", "\"mass\":\"1\"", "\"mass\":[1,0]",
            "\"linear_damping\":[0,1]", "\"angular_damping\":{\"curve\":1,\"multiplier\":\"2\"}", "\"pull\":1.1",
            "\"max_pull_frequency_hz\":0", "\"max_pull_frequency_hz\":15.0000001", "\"pull\":1.00000001",
            "\"linear_damping\":0.999999999", "\"max_pull_frequency_hz\":\"5\"", "\"max_pull_frequency_hz\":[1,2]",
            "\"limit_pose\":\"invalid\"", "\"limit_pose\":\"ANIMATION\",\"target_pose\":\"REST_POSE\"", SWING,
            SWING + ",\"limit_angle\":10", SWING.replace("65,30", "65,181"), SWING.replace("15", "\"2\""),
            SWING.replace("\"side\"", "\"normal\":[0,1,0],\"side\""))) {
            assertThrows(UncheckedIOException.class, () -> chain("\"root_bone\":\"Pin\",\"radius\":0.1," + invalid),
                invalid);
        }
        assertThrows(UncheckedIOException.class, () -> chain("""
            "root_bone":"Pin","radius":0.1,"mass":1e30,"endpoint_offset":[0,0,1e30]
            """));
    }

    @Test
    void resolvesMixedReferencesAfterListReorderingAndNestedBranchPruning() throws Exception {
        var mixed = compile(BONES,
            """
                {"rigid_bodies":[{"name":"weight","mode":"MODE_1_PHYSICS","shape":{"type":"sphere","radius":0.1},"mass":2}],
                 "chains":[{"root_bone":"Pin","radius":0.1},{"root_bones":["L","R"],"radius":"0.04","twist_limit":[-30,"40"]}],
                 "joints":[{"body_a":0,"body_b":"R","anchor_position":[0,0,0],
                   "rotation_limit":{"type":"CONE","cone_half_angle":90},"spring":{"type":"FREQUENCY"}}],
                 "distance_joints":[{"body_a":"L_tip","body_b":8,"max_distance":0.5}]}
                """);
        assertEquals(
            List.of("weight", "Pin.anchor", "Pin", "L.anchor", "L", "L_tip", "R.anchor", "R", "R_mid", "R_tip"),
            mixed.rigidBodies().stream().map(PhysicsRigidBodyProto::nameUnsafe).toList());
        assertEquals(7, mixed.joints().get(0).bodyBUnsafe());
        assertEquals(5, mixed.distanceJoints().get(0).bodyAUnsafe());
        assertEquals(List.of(4, 5, 7, 8, 9),
            mixed.sources().get(0).targets().stream().map(PhysicsTargetProto::indexUnsafe).toList());
        assertEquals(List.of(2, 3, 4, 5, 6),
            mixed.sources().get(1).targets().stream().map(PhysicsTargetProto::indexUnsafe).toList());

        var nested = BONES + """
            ,{"name":"L2","parent":"L","pivot":[1.6,-1.6,1]},
            {"name":"L3","parent":"L2","pivot":[1.6,-3.2,1]},
            {"name":"L4","parent":"L2","pivot":[1.6,-3.2,2]}
            """;
        var raw = """
            {"chains":[%s],"chain_links":[{%s}]}
            """;
        var failure = assertThrows(UncheckedIOException.class,
            () -> compile(nested, raw.formatted(SHARED, "\"chains\":[\"L\",\"R\"]")));
        assertTrue(failure.getMessage().contains("use pairs"));
        var linked = compile(nested, raw.formatted(SHARED, "\"pairs\":[[\"L4\",\"R_tip\"]]"));
        assertEquals(9, linked.distanceJoints().get(0).bodyAUnsafe());
        assertEquals(3, linked.distanceJoints().get(0).bodyBUnsafe());
        var cut = compile(nested, raw.formatted(SHARED.replace("\"pull\"", "\"ignore_bones\":[\"L2\"],\"pull\""),
            "\"chains\":[\"L\",\"R\"]"));
        assertEquals(6, cut.distanceJoints().get(0).bodyAUnsafe());
    }

    private static void assertInertias(PhysicsModelProto model, double... expected) {
        var dynamic = model.rigidBodies().stream().filter(b -> !b.hasNone()).toList();
        assertEquals(expected.length, dynamic.size());
        for (int i = 0; i < expected.length; i++)
            assertEquals(expected[i], dynamic.get(i).additionalInertia().orElseThrow(), 1e-8);
    }

    private static void assertAxis(PhysicsModelProto model, int index, int axis, double x, double y, double z) {
        var q = model.joints().get(index).anchorRotation();
        var actual = new Quaterniond(q.xUnsafe(), q.yUnsafe(), q.zUnsafe(), q.wUnsafe())
            .transform(new Vector3d().setComponent(axis, 1));
        assertEquals(0, actual.distance(x, y, z), EPS, actual::toString);
    }

    private PhysicsModelProto chain(String options) throws Exception {
        return compile(BONES, "{\"chains\":[{" + options + "}]}");
    }

    private PhysicsModelProto compile(String bones, String physics) throws Exception {
        var source = Files.createTempDirectory(temp, "raw");
        Files.writeString(source.resolve("geo.json"), """
            {"format_version":"1.12.0","minecraft:geometry":[{
              "description":{"identifier":"geometry.chain","texture_width":64,"texture_height":64},
              "bones":[%s]}]}
            """.formatted(bones));
        try (var image = Objects
            .requireNonNull(getClass().getResourceAsStream("/assets/ysm/builtin/misc/1_alex/textures/gsl.png"))) {
            Files.copy(image, source.resolve("tex.png"));
        }
        PhysicsRawExpansionTest.write(source, physics);
        RawCompileResult compiled;
        try (var vfs = new Directory(source)) {
            compiled = ModelParser.compile(vfs, temp.resolve("staging"), DefaultAnimationFilter.keepAll());
        }
        var handle = PhysicsRawExpansionTest.open(compiled.stagedContainer());
        var output = temp.resolve(source.getFileName() + ".mxc");
        try {
            ModelExporter.export(handle, TestPreviews.blank(), output, null);
        } finally {
            handle.representation().close();
        }
        Files.move(source, temp.resolve(source.getFileName() + ".moved"));
        return PhysicsRawExpansionTest.read(output).physics().get("main");
    }
}
