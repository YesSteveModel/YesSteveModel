package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.RawModelImporter;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelExporter;
import com.elfmcys.ysm.model.catalog.source.ModelCatalogSource;
import com.elfmcys.ysm.model.catalog.source.ModelSourceDiscovery;
import com.elfmcys.ysm.model.catalog.source.ModelSourceResolver;
import com.elfmcys.ysm.model.catalog.source.RootInventoryState;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.ConvertedObjectStore;
import com.elfmcys.ysm.model.storage.ConvertedScope;
import com.elfmcys.ysm.model.storage.ConvertedSourceIndexStore;
import com.elfmcys.ysm.model.storage.TestPreviews;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsRigidBodyProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsRigidBodyProto.ShapeCase;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto;
import com.elfmcys.ysm.testutil.ProtobufJavaOracle;
import com.elfmcys.ysm.util.ProtoUtil;
import com.google.gson.JsonParser;
import com.google.protobuf.CodedInputStream;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.WireFormat;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PhysicsRawExpansionTest {
    private static final String PLAYER_FILES = """
        {"spec":2,"files":{"player":{"model":{"main":"geo.json","arm":"geo.json"},
        "texture":["tex.png"]%s}}}
        """;
    private static final String GEO = """
        {"format_version":"1.12.0","minecraft:geometry":[{
          "description":{"identifier":"geometry.chain","texture_width":64,"texture_height":64},
          "bones":[{"name":"P","pivot":[0,0,0]},{"name":"F","parent":"P","pivot":[0,0,0]},
            {"name":"L","parent":"F","pivot":[4,4,0]},{"name":"R","parent":"F","pivot":[-4,4,0]},
            {"name":"Q","parent":"P","pivot":[0,0,0]}]
        }]}
        """;
    private static final String ANCHOR = """
        {"mode":"MODE_0_BONE","bone":"P","shape":{"type":"none"},
        "local_position":[0,0,0],"local_rotation":[0,0,0],"collision_group":0,"non_collision_mask":0,
        "linear_damping":0,"angular_damping":0,"restitution":0,"friction":0}
        """;
    private static final String MOVING = """
        {"mode":"MODE_2_PHYSICS_BONE","bone":"F","shape":{"type":"sphere","radius":0.05},"mass":0.1,
        "local_position":[0,0,0],"local_rotation":[90,0,0],"collision_group":1,"non_collision_mask":0,
        "linear_damping":0,"angular_damping":0.15,"restitution":0,"friction":0.5,"immobile":0}
        """;
    private static final String UNBOUND = """
        {"mode":"MODE_1_PHYSICS","shape":{"type":"capsule","radius":0.05,"half_height":0},"mass":0.1,
        "local_position":[0,0,0],"local_rotation":[0,0,0,2],"collision_group":1,"non_collision_mask":0,
        "linear_damping":0,"angular_damping":0,"restitution":0,"friction":0.5}
        """;
    private static final String CONE = """
        {"type":"CONE","twist_min":-180,"twist_max":180,"cone_half_angle":30}
        """;
    private static final String PYRAMID = """
        {"type":"SWING_TWIST","twist_min":-30,"twist_max":30,
        "swing_y_min":-30,"swing_y_max":30,"swing_z_min":-30,"swing_z_max":30}
        """;
    private static final String ZERO = "[0,0,0]";
    private static final double EPS = 1e-6;

    @TempDir Path temp;

    @Test
    void expandsBranchesCutsAndLeafOffsetsInDeclaredBoneOrder() throws Exception {
        var source = source();
        var branch = read(compile(source, chain("\"radius\":[[0.2,0.04],[0.8,0.02]]")).stagedContainer())
            .physicsUnsafe();
        var bodies = branch.rigidBodies();
        assertEquals(List.of("P", "F", "L", "R"), bodies.stream().map(body -> body.boneUnsafe()).toList());
        assertEquals(List.of(ShapeCase.NONE, ShapeCase.SPHERE, ShapeCase.SPHERE, ShapeCase.SPHERE),
            bodies.stream().map(body -> body.shapeCase()).toList());
        assertEquals(0.04, bodies.get(1).sphere().radius().orElseThrow(), EPS);
        assertEquals(0.02, bodies.get(2).sphere().radius().orElseThrow(), EPS);
        assertEquals(0.02, bodies.get(3).sphere().radius().orElseThrow(), EPS);
        assertEquals(List.of(0, 1, 1), branch.joints().stream().map(joint -> joint.bodyAUnsafe()).toList());
        assertEquals(List.of(1, 2, 3), branch.joints().stream().map(joint -> joint.bodyBUnsafe()).toList());
        for (var joint : branch.joints()) {
            assertVec(joint.translationLimitMin(), 0, 0, 0);
            assertVec(joint.translationLimitMax(), 0, 0, 0);
            assertTrue(joint.disableCollisions().orElseThrow());
        }
        assertVec(branch.joints().get(1).anchorPosition(), -0.25, 0.25, 0);
        var direction = branch.joints().get(0).anchorRotation();
        var xAxis = new Quaterniond(direction.xUnsafe(), direction.yUnsafe(), direction.zUnsafe(), direction.wUnsafe())
            .transform(new Vector3d(1, 0, 0));
        assertEquals(-1, xAxis.y, EPS);

        var trimmed = read(compile(source, chain("\"radius\":[0.05,0.02],\"ignore_bones\":[\"R\"]")).stagedContainer())
            .physicsUnsafe();
        assertEquals(List.of("P", "F", "L"), trimmed.rigidBodies().stream().map(body -> body.boneUnsafe()).toList());
        var capsule = trimmed.rigidBodies().get(1);
        assertEquals(ShapeCase.CAPSULE, capsule.shapeCase());
        assertVec(capsule.localPosition(), -0.125, 0.125, 0);
        assertEquals(Math.sqrt(0.125) / 2, capsule.capsule().halfHeight().orElseThrow(), EPS);
        var rotation = capsule.localRotation();
        var yAxis = new Quaterniond(rotation.xUnsafe(), rotation.yUnsafe(), rotation.zUnsafe(), rotation.wUnsafe())
            .transform(new Vector3d(0, 1, 0));
        assertEquals(-Math.sqrt(0.5), yAxis.x, EPS);
        assertEquals(Math.sqrt(0.5), yAxis.y, EPS);
        assertEquals(0.02, trimmed.rigidBodies().get(2).sphere().radius().orElseThrow(), EPS);

        var leaf = read(compile(source, chain("\"radius\":0.05,\"ignore_bones\":[\"L\",\"R\"]")).stagedContainer());
        assertEquals(ShapeCase.SPHERE, leaf.physicsUnsafe().rigidBodies().get(1).shapeCase());
        var offset = read(compile(source, chain(
            "\"radius\":0.05,\"ignore_bones\":[\"L\",\"R\"],\"endpoint_offset\":[0,0.2,0]")).stagedContainer())
            .physicsUnsafe().rigidBodies().get(1);
        assertEquals(ShapeCase.CAPSULE, offset.shapeCase());
        assertVec(offset.localPosition(), 0, 0.1, 0);
        assertEquals(0.1, offset.capsule().halfHeight().orElseThrow(), EPS);
    }

    @Test
    void preservesAdvancedOrderAndExpandsCollisionPolicies() throws Exception {
        var source = source();
        var data = """
            {"rigid_bodies":[%s],"colliders":[{"bone":"P","shape":{"type":"sphere","radius":0.1}}],
             "chains":[{"root_bone":"F","radius":0.04,"self_collision":false,"collide_with_body":false},
              {"root_bone":"Q","radius":0.03,"mode":"MODE_1_PHYSICS","immobile_type":"ALL_MOTION","immobile":0.4}]}
            """.formatted(UNBOUND);
        var model = read(compile(source, data).stagedContainer()).physicsUnsafe();
        var bodies = model.rigidBodies();
        assertFalse(bodies.get(0).hasBone());
        assertEquals(0, bodies.get(1).collisionGroup().orElseThrow());
        var firstChain = bodies.get(3);
        var secondChain = bodies.get(7);
        assertTrue(firstChain.nonCollisionSet().orElse(0) > 0);
        assertEquals(1, firstChain.nonCollisionMask().orElseThrow());
        assertEquals(0, secondChain.nonCollisionSet().orElse(0));
        assertEquals(0, secondChain.nonCollisionMask().orElseThrow());
        assertEquals("P", secondChain.immobileRefBoneUnsafe());
        assertEquals(0.4, secondChain.immobile().orElseThrow(), EPS);
        assertEquals(List.of(2, 3, 3, 6), model.joints().stream().map(joint -> joint.bodyAUnsafe()).toList());
        assertEquals(List.of("P.collider", "F.anchor", "F", "L", "R", "Q.anchor", "Q"),
            bodies.subList(1, bodies.size()).stream().map(body -> body.name().orElse("")).toList());
        assertEquals(List.of("P.F", "F.L", "F.R", "P.Q"),
            model.joints().stream().map(joint -> joint.name().orElse("")).toList());
    }

    @Test
    void supportsCaseInsensitiveEnumsDefaultsNameRefsAndArrayDamping() throws Exception {
        var source = source();
        var data = """
            {"rigid_bodies":[
               {"name":"root_anchor","mode":"mode_0_bone","bone":"P","shape":{"type":"none"}},
               {"name":"swing_body","mode":"Mode_2_Physics_Bone","bone":"F","shape":{"type":"sphere","radius":0.05},
                "mass":0.2,"non_collision_set":42}
             ],
             "joints":[
               {"body_a":"root_anchor","body_b":"swing_body","anchor_position":[0,0,0],
                "rotation_limit":{"type":"cone","cone_half_angle":40},
                "spring":{"type":"stiffness","angular_stiffness":[2,3,4],"linear_damping":[0.1,0.2,0.3],
                          "angular_damping":0.5},
                "target_pose":"animation"}
             ],
             "colliders":[
               {"name":"custom_head","bone":"P","shape":{"type":"sphere","radius":0.1}},
               {"bone":"P","shape":{"type":"sphere","radius":0.1}},
               {"bone":"P","shape":{"type":"sphere","radius":0.1},"non_collision_set":0}
             ],
             "chains":[{"root_bone":"Q","radius":0.03,"mode":"mode_1_physics","immobile_type":"all_motion",
                        "target_pose":"animation"}]}
            """;
        var model = read(compile(source, data).stagedContainer()).physicsUnsafe();
        var anchor = model.rigidBodies().get(0);
        assertEquals(0, anchor.collisionGroupUnsafe());
        assertEquals(0, anchor.nonCollisionMaskUnsafe());
        assertEquals(0.5, anchor.frictionUnsafe(), EPS);
        var swing = model.rigidBodies().get(1);
        assertEquals(42, swing.nonCollisionSet().orElseThrow());
        var joint = model.joints().get(0);
        assertEquals(0, joint.bodyAUnsafe());
        assertEquals(1, joint.bodyBUnsafe());
        assertVec(joint.translationLimitMin(), 0, 0, 0);
        assertVec(joint.translationLimitMax(), 0, 0, 0);
        assertEquals(-Math.PI, joint.cone().twistMinUnsafe(), EPS);
        assertEquals(Math.PI, joint.cone().twistMaxUnsafe(), EPS);
        assertVec(joint.stiffness().linearStiffness(), 0, 0, 0);
        assertEquals(0.1, joint.stiffness().linearDampingUnsafe().xUnsafe(), EPS);
        assertEquals(0.2, joint.stiffness().linearDampingUnsafe().yUnsafe(), EPS);
        assertEquals(0.3, joint.stiffness().linearDampingUnsafe().zUnsafe(), EPS);
        assertEquals(0.5, joint.stiffness().angularDampingUnsafe().xUnsafe(), EPS);
        assertEquals(0.5, joint.stiffness().angularDampingUnsafe().zUnsafe(), EPS);
        assertEquals("custom_head", model.rigidBodies().get(2).name().orElseThrow());
        assertEquals("P.collider", model.rigidBodies().get(3).name().orElseThrow());
        assertEquals("P.collider.2", model.rigidBodies().get(4).name().orElseThrow());
        assertEquals(0, model.rigidBodies().get(4).nonCollisionSet().orElse(-1));

        var minimalFrequency = read(compile(source, """
            {"rigid_bodies":[
               {"name":"a","mode":"MODE_0_BONE","bone":"P","shape":{"type":"none"}},
               {"name":"b","mode":"MODE_1_PHYSICS","bone":"F","shape":{"type":"sphere","radius":0.05},"mass":0.1}
             ],
             "joints":[
               {"body_a":"a","body_b":"b","anchor_position":[0,0,0],
                "rotation_limit":{"type":"CONE","cone_half_angle":30},
                "spring":{"type":"FREQUENCY","angular_frequency_hz":[2,2,2],"angular_damping_ratio":[1,1,1]}}
             ]}
            """).stagedContainer()).physicsUnsafe().joints().get(0);
        assertVec(minimalFrequency.frequency().linearFrequencyHz(), 0, 0, 0);
        assertVec(minimalFrequency.frequency().linearDampingRatio(), 0, 0, 0);

        assertTrue(assertThrows(UncheckedIOException.class, () -> compile(source, """
            {"rigid_bodies":[{"mode":"MODE_0_BONE","bone":"P","shape":{"type":"none"},"non_collision_set":-1}]}
            """)).getMessage().contains("non_collision_set"));

        assertTrue(assertThrows(UncheckedIOException.class, () -> compile(source, """
            {"rigid_bodies":[{"name":"a","mode":"MODE_0_BONE","bone":"P","shape":{"type":"none"}}],
             "joints":[{"body_a":"a","body_b":"missing","anchor_position":[0,0,0],
                        "rotation_limit":{"type":"CONE","cone_half_angle":30},
                        "spring":{"type":"FREQUENCY","angular_frequency_hz":[1,1,1],"angular_damping_ratio":[1,1,1]}}]}
            """)).getMessage().contains("unknown rigid body missing"));
        assertTrue(assertThrows(UncheckedIOException.class, () -> compile(source, """
            {"rigid_bodies":[{"name":"dup","mode":"MODE_0_BONE","bone":"P","shape":{"type":"none"}},
                             {"name":"dup","mode":"MODE_1_PHYSICS","shape":{"type":"sphere","radius":0.1},"mass":0.1}],
             "joints":[{"body_a":"dup","body_b":1,"anchor_position":[0,0,0],
                        "rotation_limit":{"type":"CONE","cone_half_angle":30},
                        "spring":{"type":"FREQUENCY","angular_frequency_hz":[1,1,1],"angular_damping_ratio":[1,1,1]}}]}
            """)).getMessage().contains("ambiguous rigid body name dup"));
    }

    @Test
    void expandsPerChainParameterCurvesAndMaterialOverrides() throws Exception {
        var source = source();
        var model = read(compile(source, chain("""
            "radius":[0.06,0.02],
            "pull":[0.8,0.2],
            "spring":[[0,0.1],[1,0.9]],
            "limit_angle":[20,80],
            "immobile":[0.6,0.1],
            "gravity":[0.5,1.5],
            "gravity_falloff":[0.4,0.0],
            "restitution":0.25,
            "friction":0.8
            """)).stagedContainer()).physicsUnsafe();
        var rootSeg = model.rigidBodies().get(1);
        var leafSeg = model.rigidBodies().get(2);
        assertEquals(0.6, rootSeg.immobile().orElseThrow(), EPS);
        assertEquals(0.1, leafSeg.immobile().orElseThrow(), EPS);
        assertEquals(0.5, rootSeg.gravityScale().orElseThrow(), EPS);
        assertEquals(1.5, leafSeg.gravityScale().orElseThrow(), EPS);
        assertEquals(0.4, rootSeg.gravityFalloff().orElseThrow(), EPS);
        assertEquals(0.0, leafSeg.gravityFalloff().orElseThrow(), EPS);
        assertEquals(0.25, rootSeg.restitutionUnsafe(), EPS);
        assertEquals(0.8, rootSeg.frictionUnsafe(), EPS);

        var rootJoint = model.joints().get(0);
        var leafJoint = model.joints().get(1);
        assertEquals(Math.toRadians(20), rootJoint.cone().coneHalfAngleUnsafe(), EPS);
        assertEquals(Math.toRadians(80), leafJoint.cone().coneHalfAngleUnsafe(), EPS);
        assertEquals(4.0, rootJoint.frequency().angularFrequencyHz().xUnsafe(), EPS);
        assertEquals(1.0, leafJoint.frequency().angularFrequencyHz().xUnsafe(), EPS);
        assertEquals(1.5 - 1.35 * 0.1, rootJoint.frequency().angularDampingRatio().xUnsafe(), EPS);
        assertEquals(1.5 - 1.35 * 0.9, leafJoint.frequency().angularDampingRatio().xUnsafe(), EPS);

        assertTrue(assertThrows(UncheckedIOException.class,
            () -> compile(source, chain("\"radius\":0.05,\"restitution\":-0.1"))).getMessage()
            .contains("physics.chains[0].restitution"));
        assertTrue(assertThrows(UncheckedIOException.class,
            () -> compile(source, chain("\"radius\":0.05,\"restitution\":1.5"))).getMessage()
            .contains("physics.chains[0].restitution"));
        assertTrue(assertThrows(UncheckedIOException.class,
            () -> compile(source, chain("\"radius\":0.05,\"friction\":-0.1"))).getMessage()
            .contains("physics.chains[0].friction"));
    }

    @Test
    void supportsSymmetricDefaultsCrossSectionNameRefsAndDistanceJoints() throws Exception {
        var source = source();
        var raw = """
            {
              "colliders":[{"name":"body_col","bone":"P","shape":{"type":"sphere","radius":0.1}}],
              "chains":[{"root_bone":"F","ignore_bones":["R"],"radius":0.04}],
              "joints":[{
                "name":"extra_hinge",
                "body_a":"body_col",
                "body_b":"L",
                "anchor_position":[0,0,0],
                "rotation_limit":{"type":"swing_twist"},
                "spring":{"type":"frequency","linear_frequency_hz":[1,1,1],"linear_damping_ratio":[0.5,0.5,0.5]}
              }],
              "distance_joints":[{
                "name":"cross_tether",
                "body_a":"body_col",
                "body_b":"L",
                "spring":{"type":"frequency","frequency_hz":3.0,"damping_ratio":0.9}
              }]
            }
            """;
        var model = read(compile(source, raw).stagedContainer()).physicsUnsafe();
        // bodies: [0]=body_col, [1]=F.anchor, [2]=F, [3]=L
        assertEquals(4, model.rigidBodies().size());
        assertEquals(3, model.joints().size());
        var extra = model.joints().get(0);
        assertEquals("extra_hinge", extra.name().orElseThrow());
        assertEquals(0, extra.bodyAUnsafe());
        assertEquals(3, extra.bodyBUnsafe());
        assertEquals(-(float)Math.PI, extra.swingTwist().twistMinUnsafe(), EPS);
        assertEquals((float)Math.PI, extra.swingTwist().swingZMaxUnsafe(), EPS);
        assertEquals(0f, extra.frequency().angularFrequencyHz().xUnsafe(), EPS);

        assertEquals(1, model.distanceJoints().size());
        var dj = model.distanceJoints().get(0);
        assertEquals("cross_tether", dj.name().orElseThrow());
        assertEquals(0, dj.bodyAUnsafe());
        assertEquals(3, dj.bodyBUnsafe());
        assertTrue(dj.minDistanceUnsafe() > 0f);
        assertEquals(dj.minDistanceUnsafe(), dj.maxDistanceUnsafe(), EPS);
        assertEquals(3.0f, dj.frequency().frequencyHzUnsafe(), EPS);

        assertTrue(assertThrows(UncheckedIOException.class, () -> compile(source, """
            {
              "colliders":[{"name":"body_col","bone":"P","shape":{"type":"sphere","radius":0.1}}],
              "chains":[{"root_bone":"F","ignore_bones":["R"],"radius":0.04}],
              "distance_joints":[{"body_a":"body_col","body_b":"L",
                                  "spring":{"type":"frequency","frequency_hz":0}}]
            }
            """)).getMessage().contains("frequency_hz must be positive"));
    }

    @Test
    void expandsChainLinksRingShearPairsAndRejectsBranchingChainLink() throws Exception {
        var bones = new StringBuilder("[{\"name\":\"waist\",\"pivot\":[0,16,0]}");
        var chainsJson = new StringBuilder("[");
        var ringNames = new StringBuilder("[");
        int panels = 12;
        for (int i = 0; i < panels; i++) {
            double angle = 2.0 * Math.PI * i / panels;
            double x = Math.cos(angle) * 4.0;
            double z = Math.sin(angle) * 4.0;
            String b0 = "s" + i + "_0", b1 = "s" + i + "_1", b2 = "s" + i + "_2";
            bones.append(",{\"name\":\"").append(b0).append("\",\"parent\":\"waist\",\"pivot\":[")
                .append(x).append(",12,").append(z).append("]}");
            bones.append(",{\"name\":\"").append(b1).append("\",\"parent\":\"").append(b0).append("\",\"pivot\":[")
                .append(x * 1.1).append(",8,").append(z * 1.1).append("]}");
            bones.append(",{\"name\":\"").append(b2).append("\",\"parent\":\"").append(b1).append("\",\"pivot\":[")
                .append(x * 1.2).append(",4,").append(z * 1.2).append("]}");
            if (i > 0) {
                chainsJson.append(",");
                ringNames.append(",");
            }
            chainsJson.append("{\"root_bone\":\"").append(b0).append("\",\"radius\":0.03}");
            ringNames.append("\"").append(b0).append("\"");
        }
        bones.append("]");
        chainsJson.append("]");
        ringNames.append("]");

        var dir = Files.createDirectories(temp.resolve("skirt_ring"));
        Files.writeString(dir.resolve("geo.json"),
            "{\"format_version\":\"1.12.0\",\"minecraft:geometry\":[{\"description\":{\"identifier\":\"geometry.skirt\","
                + "\"texture_width\":64,\"texture_height\":64},\"bones\":" + bones + "}]}");
        try (var image = Objects.requireNonNull(getClass().getResourceAsStream(
            "/assets/ysm/builtin/misc/1_alex/textures/gsl.png"))) {
            Files.copy(image, dir.resolve("tex.png"));
        }

        var raw = """
            {
              "chains":%s,
              "chain_links":[
                {"chains":%s,"loop":true,"start_depth":1,"shear":true,"stretch":[0.1,0.25],"compress":0.4,"pull":0.5,"spring":0.2},
                {"pairs":[["s0_0","s6_0"]],"hard_limit":true,"anchor":"pivot","disable_collisions":true}
              ]
            }
            """.formatted(chainsJson, ringNames);
        var model = read(compile(dir, raw).stagedContainer()).physicsUnsafe();
        // 12 panels * (2 horizontal depths [1,2] + 2 shear links between depths 1-2) + 1 explicit pair = 49
        assertEquals(49, model.distanceJoints().size());
        var last = model.distanceJoints().get(48);
        assertEquals("link.s0_0.s6_0", last.name().orElseThrow());
        assertFalse(last.hasFrequency());
        assertFalse(last.hasStiffness());
        assertTrue(last.disableCollisions().orElse(false));

        // Branching chain (splits into b1_l and b1_r at depth 1) is rejected when matched depth includes depth 1.
        var branchDir = Files.createDirectories(temp.resolve("branch_link"));
        Files.writeString(branchDir.resolve("geo.json"), """
            {"format_version":"1.12.0","minecraft:geometry":[{
              "description":{"identifier":"geometry.branch","texture_width":64,"texture_height":64},
              "bones":[{"name":"root","pivot":[0,16,0]},
                {"name":"a0","parent":"root","pivot":[4,12,0]},
                {"name":"a1_l","parent":"a0","pivot":[4,8,2]},
                {"name":"a1_r","parent":"a0","pivot":[4,8,-2]},
                {"name":"b0","parent":"root","pivot":[-4,12,0]},
                {"name":"b1","parent":"b0","pivot":[-4,8,0]}]
            }]}
            """);
        try (var image = Objects.requireNonNull(getClass().getResourceAsStream(
            "/assets/ysm/builtin/misc/1_alex/textures/gsl.png"))) {
            Files.copy(image, branchDir.resolve("tex.png"));
        }
        assertTrue(assertThrows(UncheckedIOException.class, () -> compile(branchDir, """
            {"chains":[{"root_bone":"a0","radius":0.04},{"root_bone":"b0","radius":0.04}],
             "chain_links":[{"chains":["a0","b0"],"start_depth":0}]}
            """)).getMessage().contains("branches at depth 1"));

        assertTrue(assertThrows(UncheckedIOException.class, () -> compile(dir, """
            {"chains":%s,
             "chain_links":[{"chains":%s,"loop":true,"start_depth":5}]}
            """.formatted(chainsJson, ringNames))).getMessage().contains("no chain segments matched start_depth"));
    }

    @Test
    void preservesVisibilityPresenceOnAdvancedBodiesCollidersAndEachChainBodyThroughExport() throws Exception {
        var unbound = JsonParser.parseString(UNBOUND).getAsJsonObject();
        unbound.addProperty("disable_when_hidden", false);
        var raw = """
            {"rigid_bodies":[%s,%s],"colliders":[
              {"bone":"P","shape":{"type":"sphere","radius":0.1},"disable_when_hidden":true}],
             "chains":[{"root_bone":"F","radius":0.04,"disable_when_hidden":false},
                       {"root_bone":"Q","radius":0.03}]}
            """.formatted(ANCHOR, unbound);
        var input = compile(source(), raw).stagedContainer();
        var output = temp.resolve("visibility.mxc");
        var handle = open(input);
        try {
            ModelExporter.export(handle, TestPreviews.blank(), output, null);
        } finally {
            handle.representation().close();
        }

        var expected =
            List.<Optional<Boolean>>of(Optional.empty(), Optional.of(false), Optional.of(true), Optional.of(false),
                Optional.of(false), Optional.of(false), Optional.of(false), Optional.empty(), Optional.empty());
        var expectedBones = List.of("P", "", "P", "P", "F", "L", "R", "P", "Q");
        for (var path : List.of(input, output)) {
            var bodies = read(path).physicsUnsafe().rigidBodies();
            assertEquals(expectedBones, bodies.stream().map(body -> body.bone().orElse("")).toList());
            assertEquals(expected, bodies.stream().map(PhysicsRigidBodyProto::disableWhenHidden).toList());
        }
    }

    @Test
    void rejectsUnsupportedCollidersAndInvalidChainRoots() throws Exception {
        var source = source();
        for (var type : List.of("Inside", "Plane")) {
            var invalid = """
                {"colliders":[{"bone":"P","shape":{"type":"%s","radius":0.1}}]}
                """.formatted(type);
            assertTrue(assertThrows(UncheckedIOException.class, () -> compile(source, invalid)).getMessage()
                .contains(type));
        }
        var root = assertThrows(UncheckedIOException.class,
            () -> compile(source, "{\"chains\":[{\"root_bone\":\"P\",\"radius\":0.1}]}"));
        assertTrue(root.getMessage().contains("root_bone"));
        assertTrue(root.getMessage().contains("start the chain at a child bone"));
        assertThrows(UncheckedIOException.class, () -> compile(source, chain("\"radius\":0.1,\"ignore_bones\":[\"F\"]")));
        assertThrows(UncheckedIOException.class, () -> compile(source, chain("\"radius\":0.1,\"ignore_bones\":[\"bad\"]")));
        assertThrows(UncheckedIOException.class, () -> compile(source, """
            {"rigid_bodies":[%s],"chains":[{"root_bone":"F","radius":0.05}]}
            """.formatted(MOVING)));
        assertThrows(UncheckedIOException.class, () -> compile(source, """
            {"rigid_bodies":[%s],"chains":[{"root_bone":"L","radius":0.05}]}
            """.formatted(MOVING)));
    }

    @Test
    void captureHashesPhysicsAndWarnsOnlyWhenCompilingAnUnsupportedMode2() throws Exception {
        var source = source();
        var importer = new RawModelImporter(DefaultAnimationFilter.keepAll());
        var noPhysics = compile(source, null);
        assertFalse(read(noPhysics.stagedContainer()).hasPhysics());
        var goodJoint = joint(0, 1, ZERO, ZERO, ZERO, CONE);
        var softJoint = joint(1, 2, ZERO, "[-0.1,0,0]", "[0.1,0,0]", PYRAMID);
        for (var supported : List.of(goodJoint, joint(0, 1, "[0.00001,0,0]", ZERO, ZERO, CONE))) {
            var compiled = compile(source, advanced(List.of(supported, softJoint)));
            assertTrue(compiled.diagnostics().isEmpty());
            assertNotEquals(noPhysics.modelHash(), compiled.modelHash());
        }
        var movingAnchor = joint(0, 1, "[0.001,0,0]", ZERO, ZERO, CONE);
        var loose = joint(0, 1, ZERO, "[-0.00625,0,0]", "[0.00625,0,0]", CONE);
        for (var orphan : List.of(List.of(movingAnchor, softJoint), List.of(loose, softJoint), List.of(softJoint))) {
            var raw = advanced(orphan);
            write(source, raw);
            try (var captured = importer.capture(source)) {
                assertTrue(captured.diagnostics().isEmpty());
                var changed = compile(source, advanced(List.of(goodJoint, softJoint)));
                assertNotEquals(captured.modelId(), changed.modelHash());
                var compiled = importer.convert(captured, Files.createDirectories(temp.resolve("captured")));
                assertEquals(captured.modelId(), compiled.modelHash());
                assertEquals(List.of(RawModelDiagnostic.unanchoredMode2("F")), compiled.diagnostics());
                var output = temp.resolve("exported.mxc");
                var handle = open(compiled.stagedContainer());
                try {
                    ModelExporter.export(handle, TestPreviews.blank(), output, null);
                } finally {
                    handle.representation().close();
                }
                var exported = read(output).physicsUnsafe();
                assertEquals(orphan.size(), exported.joints().size());
                assertEquals(read(compiled.stagedContainer()).physicsUnsafe(), exported);
            }
        }
    }

    @Test
    void javaProtobufOracleReadsExplicitDefaultsOneofsAndRadians() throws Exception {
        var source = source();
        var path = compile(source, advanced(List.of(joint(0, 1, ZERO, ZERO, ZERO, CONE),
            joint(1, 2, ZERO, ZERO, ZERO, PYRAMID)))).stagedContainer();
        var definition = read(path);
        var bytes = ProtoUtil.serializeToArray(definition);
        var reference = ProtobufJavaOracle.parse("mixel.asset.model.ModelData", bytes);
        assertEquals(4, field(reference, "physics").getNumber());
        var physics = (DynamicMessage)reference.getField(field(reference, "physics"));
        assertFalse(physics.hasField(field(physics, "gravity")));
        var anchor = repeated(physics, "rigid_bodies", 0);
        assertTrue(anchor.hasField(field(anchor, "mode")));
        assertEquals("MODE_0_BONE", anchor.getField(field(anchor, "mode")).toString());
        assertTrue(anchor.hasField(field(anchor, "none")));
        assertFalse(anchor.hasField(field(anchor, "mass")));
        var moving = repeated(physics, "rigid_bodies", 1);
        assertTrue(moving.hasField(field(moving, "immobile")));
        var rotation = (DynamicMessage)moving.getField(field(moving, "local_rotation"));
        assertEquals(Math.sqrt(0.5), (float)rotation.getField(field(rotation, "x")), EPS);
        assertTrue(rotation.hasField(field(rotation, "y")));
        assertEquals(0, (float)rotation.getField(field(rotation, "y")), EPS);
        var joint = repeated(physics, "joints", 0);
        assertTrue(joint.hasField(field(joint, "body_a")));
        assertFalse(joint.hasField(field(joint, "target_pose")));
        var cone = (DynamicMessage)joint.getField(field(joint, "cone"));
        assertEquals(Math.PI / 6, (float)cone.getField(field(cone, "cone_half_angle")), EPS);
        var second = repeated(physics, "joints", 1);
        var pyramid = (DynamicMessage)second.getField(field(second, "swing_twist"));
        assertEquals(-Math.PI / 6, (float)pyramid.getField(field(pyramid, "swing_y_min")), EPS);
        var spring = (DynamicMessage)joint.getField(field(joint, "stiffness"));
        var damping = (DynamicMessage)spring.getField(field(spring, "linear_damping"));
        assertTrue(damping.hasField(field(damping, "x")));
        assertFalse(damping.hasField(field(damping, "y")));
        assertEquals(definition.physicsUnsafe(), ModelDataProto.parseFrom(reference.toByteArray()).physicsUnsafe());

        var main = definition.geoModels().get("main").duplicate();
        var geoBytes = new byte[main.remaining()];
        main.get(geoBytes);
        var geoReference = ProtobufJavaOracle.parse("mixel.asset.model.data.GeoModel", geoBytes);
        var bone = repeated(geoReference, "bones", 0);
        assertTrue(field(bone, "pivot").getOptions().getPacked());
        var packed = CodedInputStream.newInstance(geoBytes);
        assertEquals(field(geoReference, "bones").getNumber(), WireFormat.getTagFieldNumber(packed.readTag()));
        var rawBone = CodedInputStream.newInstance(packed.readByteArray());
        boolean foundPivot = false;
        for (int tag = rawBone.readTag(); tag != 0; tag = rawBone.readTag()) {
            if (WireFormat.getTagFieldNumber(tag) == field(bone, "pivot").getNumber()) {
                assertEquals(WireFormat.WIRETYPE_LENGTH_DELIMITED, WireFormat.getTagWireType(tag));
                foundPivot = true;
            }
            rawBone.skipField(tag);
        }
        assertTrue(foundPivot);
    }

    @Test
    void convertedSourceReusesTheMode2Diagnostic() throws Exception {
        var source = source();
        write(source, advanced(List.of()));
        var inventory = assertInstanceOf(RootInventoryState.Complete.class,
            ModelSourceDiscovery.inventory(new ModelCatalogSource(CatalogRootKind.MODELS, temp, false)));
        var observation = inventory.sources().values().stream()
            .filter(value -> value.absolutePath().equals(source)).findFirst().orElseThrow();
        try (var cache = new AtomicSharedCache(temp.resolve("cache"))) {
            var resolver = new ModelSourceResolver(new RawModelImporter(DefaultAnimationFilter.keepAll()),
                new ConvertedSourceIndexStore(ConvertedScope.of(temp, "physics-test"), cache),
                new ConvertedObjectStore(cache));
            var cold = resolver.resolveMaterialized(observation);
            try (var ignored = cold.resolvedContent()) {
                assertEquals(List.of(RawModelDiagnostic.unanchoredMode2("F")), cold.diagnostics());
            }
            var warm = resolver.resolveMaterialized(observation);
            try (var ignored = warm.resolvedContent()) {
                assertEquals(cold.diagnostics(), warm.diagnostics());
                assertEquals(cold.entry().backingFile(), warm.entry().backingFile());
            }
        }
    }

    private Path source() throws Exception {
        var source = Files.createDirectories(temp.resolve("raw"));
        Files.writeString(source.resolve("geo.json"), GEO);
        try (var image = Objects.requireNonNull(getClass().getResourceAsStream(
            "/assets/ysm/builtin/misc/1_alex/textures/gsl.png"))) {
            Files.copy(image, source.resolve("tex.png"));
        }
        return source;
    }

    private RawCompileResult compile(Path source, String physics) throws Exception {
        write(source, physics);
        try (var vfs = new Directory(source)) {
            return ModelParser.compile(vfs, temp.resolve("staging"), DefaultAnimationFilter.keepAll());
        }
    }

    private static void write(Path source, String physics) throws Exception {
        Files.writeString(source.resolve("ysm.json"), PLAYER_FILES.formatted(
            physics == null ? "" : ",\"physics\":\"physics.json\""));
        if (physics != null) {
            Files.writeString(source.resolve("physics.json"), physics);
        }
    }

    private static ModelDataProto read(Path path) throws Exception {
        var handle = open(path);
        try {
            return handle.view().getPlayer().readDefinition(() -> false, handle.chunks());
        } finally {
            handle.representation().close();
        }
    }

    private static ManagedContainer open(Path path) throws Exception {
        return ManagedContainer.openDirect(path,
            new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("fixture.mxc")));
    }

    private static String chain(String options) {
        return "{\"chains\":[{\"root_bone\":\"F\"," + options + "}]}";
    }

    private static String advanced(List<String> joints) {
        return "{\"rigid_bodies\":[" + ANCHOR + "," + MOVING + "," + UNBOUND + "],\"joints\":["
            + String.join(",", joints) + "]}";
    }

    private static String joint(int bodyA, int bodyB, String position, String min, String max, String limit) {
        return """
            {"body_a":%d,"body_b":%d,"anchor_position":%s,"anchor_rotation":[0,0,0],
             "translation_limit_min":%s,"translation_limit_max":%s,"rotation_limit":%s,
             "spring":{"type":"STIFFNESS","linear_stiffness":[0,0,0],"angular_stiffness":[1,2,3],
                       "linear_damping":{"x":0}}}
            """.formatted(bodyA, bodyB, position, min, max, limit);
    }

    private static void assertVec(PhysicsVec3Proto actual, double x, double y, double z) {
        assertEquals(x, actual.xUnsafe(), EPS);
        assertEquals(y, actual.yUnsafe(), EPS);
        assertEquals(z, actual.zUnsafe(), EPS);
    }

    private static Descriptors.FieldDescriptor field(DynamicMessage message, String name) {
        return ProtobufJavaOracle.field(message.getDescriptorForType(), name);
    }

    private static DynamicMessage repeated(DynamicMessage message, String name, int index) {
        return (DynamicMessage)message.getRepeatedField(field(message, name), index);
    }
}
