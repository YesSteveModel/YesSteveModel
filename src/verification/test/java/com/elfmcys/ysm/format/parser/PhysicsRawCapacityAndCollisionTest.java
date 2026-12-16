package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PhysicsRawCapacityAndCollisionTest {
    private static final String ADVANCED_BODY = """
        {"mode":"MODE_1_PHYSICS","shape":{"type":"sphere","radius":0.1},"mass":1,
         "local_position":[0,0,0],"local_rotation":[0,0,0],"collision_group":2,"non_collision_mask":8,
         "linear_damping":0,"angular_damping":0,"restitution":0,"friction":0}
        """;
    private static final String ADVANCED_JOINT = """
        {"body_a":0,"body_b":1,"anchor_position":[0,0,0],"anchor_rotation":[0,0,0],
         "translation_limit_min":[0,0,0],"translation_limit_max":[0,0,0],
         "rotation_limit":{"type":"CONE","twist_min":-180,"twist_max":180,"cone_half_angle":180},
         "spring":{"type":"STIFFNESS","linear_stiffness":[0,0,0],"angular_stiffness":[0,0,0]}}
        """;

    @TempDir
    Path temp;

    @Test
    void automaticGroupMovesAwayFromTheBodyGroupAndAllowsTheIntendedPairs() throws Exception {
        var source = source(3);
        var solo = compile(source, model(0, 0, collider(1, 0), chain(0, null, false, true, true)));
        assertNotEquals(1, solo.rigidBodies().get(2).collisionGroupUnsafe());
        assertTrue(solo.rigidBodies().get(2).nonCollisionSet().orElse(0) > 0);
        assertContact(solo, 2, 4, false);
        assertContact(solo, 2, 3, false);
        assertContact(solo, 2, 0, true);

        var multi = compile(source, model(1, 0, collider(1, 0), String.join(",", chain(0, null, false, true, true),
            chain(1, 2, false, true, true), chain(2, null, true, false, false))));
        assertEquals(2, multi.rigidBodies().get(0).collisionGroupUnsafe());
        assertEquals(8, multi.rigidBodies().get(0).nonCollisionMaskUnsafe());
        assertEquals(2, multi.rigidBodies().get(7).collisionGroupUnsafe());
        assertTrue(multi.rigidBodies().get(3).nonCollisionSet().orElse(0) > 0);
        assertTrue(multi.rigidBodies().get(7).nonCollisionSet().orElse(0) > 0);
        assertNotEquals(multi.rigidBodies().get(3).nonCollisionSet().orElse(0),
            multi.rigidBodies().get(7).nonCollisionSet().orElse(0));
        assertContact(multi, 3, 5, false);
        assertContact(multi, 7, 9, false);
        assertContact(multi, 11, 13, true);
        assertContact(multi, 3, 7, true);
        assertContact(multi, 3, 11, false);
        assertContact(multi, 7, 11, false);
        assertContact(multi, 1, 3, true);
        assertContact(multi, 1, 7, true);
        assertContact(multi, 1, 11, false);
    }

    @Test
    void aSharedExplicitGroupUsesEitherVetoAndKeepsFixedProxyMasks() throws Exception {
        var source = source(2);
        var shared = compile(source, model(0, 0, collider(1, 2) + "," + collider(3, 0),
            String.join(",", chain(0, 1, false, true, true), chain(1, 1, true, false, true))));
        assertEquals(2, shared.rigidBodies().get(0).nonCollisionMaskUnsafe());
        assertEquals(1, shared.rigidBodies().get(3).collisionGroupUnsafe());
        assertEquals(1, shared.rigidBodies().get(7).collisionGroupUnsafe());
        assertContact(shared, 3, 5, false);
        assertContact(shared, 7, 9, true);
        assertContact(shared, 3, 7, false);
        assertContact(shared, 0, 3, false);
        assertContact(shared, 0, 7, false);
        assertContact(shared, 1, 3, true);
        assertContact(shared, 1, 7, true);

        var coexisting = compile(source, model(0, 0, collider(1, 0),
            String.join(",", chain(0, 1, false, true, true), chain(1, 1, true, true, true))));
        assertContact(coexisting, 2, 4, false);
        assertContact(coexisting, 6, 8, true);
        assertContact(coexisting, 2, 6, true);
        assertContact(coexisting, 0, 2, true);
        assertContact(coexisting, 0, 6, true);

        var impossible = model(0, 0, collider(1, 0),
            String.join(",", chain(0, 1, true, false, true), chain(1, 1, true, false, true)));
        assertRejected(source, impossible, "collision policies");
    }

    @Test
    void nonCollisionSetAllowsMoreThanSixteenInterCollidingChainsAndSkipsExplicitSets() throws Exception {
        var source = source(20);
        var chains = new ArrayList<String>();
        for (int i = 0; i < 20; ++i)
            chains.add(chain(i, null, false, true, true));
        var explicitCollider = """
            {"bone":"body","shape":{"type":"sphere","radius":0.1},"collision_group":0,"non_collision_set":1}
            """;
        var model = compile(source, model(0, 0, explicitCollider, String.join(",", chains)));
        for (int a = 0; a < 20; ++a) {
            int chainIndex = a;
            int bodyA = 1 + a * 4 + 1;
            int setA = model.rigidBodies().get(bodyA).nonCollisionSet().orElse(0);
            assertTrue(setA > 1, () -> "chain " + chainIndex + " should skip explicit set 1, got " + setA);
            assertContact(model, bodyA, bodyA + 2, false);
            assertContact(model, 0, bodyA, true);
            for (int b = a + 1; b < 20; ++b) {
                int bodyB = 1 + b * 4 + 1;
                assertContact(model, bodyA, bodyB, true);
            }
        }
    }

    @Test
    void automaticChainAvoidsGroupOccupiedByAdvancedBodyWithSelfMask() throws Exception {
        var source = source(1);
        var physics = """
            {"rigid_bodies":[{"mode":"MODE_1_PHYSICS","shape":{"type":"sphere","radius":0.1},"mass":1,
                              "collision_group":1,"non_collision_mask":2}],
             "colliders":[{"bone":"body","shape":{"type":"sphere","radius":0.1},"collision_group":0}],
             "chains":[{"root_bone":"root0","radius":0.05,"self_collision":false,"inter_chain_collision":true}]}
            """;
        var model = compile(source, physics);
        assertNotEquals(1, model.rigidBodies().get(3).collisionGroupUnsafe());
        assertContact(model, 0, 3, true);
        assertContact(model, 1, 3, true);
        assertContact(model, 3, 5, false);
    }

    @Test
    void isolatedSelfCollidingChainsExhaustExactlySixteenGroups() throws Exception {
        var source = source(17);
        var chains = new ArrayList<String>();
        for (int i = 0; i < 16; ++i)
            chains.add(chain(i, null, true, false, true));
        var model = compile(source, model(0, 0, "", String.join(",", chains)));
        for (int a = 0; a < 16; ++a) {
            assertContact(model, a * 4 + 1, a * 4 + 3, true);
            for (int b = a + 1; b < 16; ++b)
                assertContact(model, a * 4 + 1, b * 4 + 1, false);
        }
        chains.add(chain(16, null, true, false, true));
        assertRejected(source, model(0, 0, "", String.join(",", chains)), "collision policies");
    }

    @Test
    void automaticAssignmentRevisitsItsEarlierChoiceWhenALaterChainNeedsThatGroup() throws Exception {
        var source = source(2);
        var proxies = new ArrayList<String>();
        for (int group = 0; group < 16; ++group) {
            if (group != 1)
                proxies.add(collider(group, 0));
        }
        var model = compile(source, model(0, 0, String.join(",", proxies),
            String.join(",", chain(0, null, true, false, true), chain(1, null, true, false, false))));
        assertNotEquals(1, model.rigidBodies().get(16).collisionGroupUnsafe());
        assertEquals(1, model.rigidBodies().get(20).collisionGroupUnsafe());
        assertContact(model, 16, 20, false);
        assertContact(model, 16, 18, true);
        assertContact(model, 20, 22, true);
        for (int proxy = 0; proxy < proxies.size(); ++proxy) {
            assertContact(model, 16, proxy, true);
            assertContact(model, 20, proxy, false);
        }
    }

    @Test
    void advancedBodiesProxiesAnchorsAndSegmentsShareTheBudget() throws Exception {
        var source = source(2);
        var leaf = """
            {"root_bone":"root0","radius":0.1,"ignore_bones":["middle0"]}
            """;
        var collider = collider(0, 0);
        var exact = compile(source, model(509, 1023, collider, leaf));
        assertEquals(512, exact.rigidBodies().size());
        assertEquals(1024, exact.joints().size());

        assertRejected(source, model(510, 1023, collider, leaf), "rigid body count exceeds 512");
        assertRejected(source, model(509, 1023, collider + "," + collider, leaf), "rigid body count exceeds 512");
        assertRejected(source, model(509, 1023, collider, leaf + "," + chain(1, null, true, true, true)),
            "rigid body count exceeds 512");
        var twoSegments = leaf.replace("middle0", "tip0");
        assertRejected(source, model(509, 1022, collider, twoSegments), "rigid body count exceeds 512");
        assertRejected(source, model(508, 1024, collider, leaf), "joint count exceeds 1024");

        // The preflight accounts for all declared anchors before parsing any of their definitions.
        assertRejected(source, model(511, 0, collider, "null"), "rigid body count exceeds 512");
    }

    @Test
    void multiRootLimitsCountEveryAnchorAndEveryLink() throws Exception {
        var source = source(257);
        var names = new ArrayList<String>();
        var pairs = new ArrayList<String>();
        for (int i = 0; i < 256; ++i)
            names.add("\"tip" + i + "\"");
        var raw = """
            {"chains":[{"root_bones":[%s],"radius":0.02,"self_collision":false}],
             "chain_links":[{"pairs":[%s]}]}
            """;
        for (int i = 0; i < 4; ++i) {
            for (int j = i + 1; j < names.size() && pairs.size() < 768; ++j)
                pairs.add("[" + names.get(i) + "," + names.get(j) + "]");
        }
        var roots = String.join(",", names);
        var exact = raw.formatted(roots, String.join(",", pairs));
        var model = compile(source, exact);
        assertEquals(512, model.rigidBodies().size());
        assertEquals(256, model.joints().size());
        assertEquals(768, model.distanceJoints().size());
        var mixed = """
            {"chains":[{"root_bones":[%s],"radius":0.02}],
             "joints":[{"body_a":"tip250","body_b":"tip251","anchor_position":[0,0,0],
              "rotation_limit":{"type":"SWING_TWIST"},"spring":{"type":"FREQUENCY"}}],
             "distance_joints":[{"body_a":"tip252","body_b":"tip253"}],
             "chain_links":[{"pairs":[%s]}]}
            """;
        var both = compile(source, mixed.formatted(roots, String.join(",", pairs.subList(0, 766))));
        assertEquals(257, both.joints().size());
        assertEquals(767, both.distanceJoints().size());
        assertRejected(source, mixed.formatted(roots, String.join(",", pairs.subList(0, 767))),
            "joint count exceeds 1024");
        pairs.add("[\"tip254\",\"tip255\"]");
        assertRejected(source, raw.formatted(roots, String.join(",", pairs)), "joint count exceeds 1024");
        assertRejected(source, exact.replace(roots, roots + ",\"tip256\""), "rigid body count exceeds 512");
        assertRejected(source, exact.replace("\"chains\"", "\"colliders\":[" + collider(0, 0) + "],\"chains\""),
            "rigid body count exceeds 512");
    }

    @Test
    void multiRootPoliciesAreSolvedBeforeAdditionalVetoes() throws Exception {
        var source = source(17);
        var names = new ArrayList<String>();
        for (int i = 0; i < 16; i++)
            names.add("\"root" + i + "\"");
        var raw = """
            {"chains":[{"root_bones":[%s],"radius":0.1,"inter_chain_collision":false,"collide_groups":[]%s}]}
            """;
        var model = compile(source, raw.formatted(String.join(",", names), ""));
        assertEquals(16, model.rigidBodies().stream().map(b -> b.collisionGroupUnsafe()).distinct().count());
        names.add("\"root16\"");
        assertRejected(source, raw.formatted(String.join(",", names), ""), "collision policies");
        assertRejected(source, raw.formatted("\"root0\",\"root1\"", ",\"collision_group\":2"), "collision policies");
        var valid =
            compile(source, model(0, 0, "", chain(0, 2, true, false, true) + "," + chain(1, 3, true, false, true)));
        assertContact(valid, 1, 5, false);
        assertContact(valid, 1, 3, true);
    }

    @Test
    void namedMasksArePerChainAndLeaveAnchorsAndPoliciesAlone() throws Exception {
        var source = source(2);
        var raw = """
            {"collision_groups":{"body":0,"skirt":2,"hair":3,"tail":4,"calf":6,"arm":7,"last":15},
             "colliders":[{"bone":"body","collision_group":"arm","shape":{"type":"sphere","radius":0.01},
               "collide_groups":["body",2,3,"tail"]}],
             "chains":[{"root_bone":"root0","radius":0.1,"collision_group":"skirt",
               "ignore_groups":["hair",4,"calf",7,"arm"]},
               {"root_bone":"root1","radius":0.1,"collision_group":2,"ignore_groups":["last"]}]}
            """;
        var model = compile(source, raw);
        var bodies = model.rigidBodies();
        assertEquals(65506, bodies.get(0).nonCollisionMaskUnsafe());
        assertEquals(0, bodies.get(1).nonCollisionMaskUnsafe());
        assertEquals(216, bodies.get(2).nonCollisionMaskUnsafe());
        assertEquals(32768, bodies.get(6).nonCollisionMaskUnsafe());
        assertContact(model, 0, 2, false);
        assertContact(model, 0, 6, true);
        assertContact(model, 2, 6, true);
        assertContact(model, 2, 3, false);
        assertContact(compile(source, raw.replace("\"ignore_groups\":[\"last\"]", "\"collide_groups\":[7]")), 2, 6,
            false);
        assertContact(compile(source, raw.replace("\"ignore_groups\":[\"last\"]", "\"collide_with_body\":false")), 0, 6,
            false);
        assertContact(compile(source, raw.replace("\"body\",2,3", "\"body\",3")), 0, 6, false);
        for (var invalid : new String[] {"\"body\":0,\"body\":1", "\"body\":0,\"other\":0", "\" \":0", "\"a\":16"})
            assertRejected(source, "{\"collision_groups\":{" + invalid + "}}", "collision_groups");
        assertRejected(source, raw.replace("\"hair\",4", "\"Hair\",4"), "ignore_groups[0]");
        assertRejected(source,
            raw.replace("\"ignore_groups\":[\"last\"]", "\"collide_groups\":[],\"ignore_groups\":[]"),
            "collide_groups");
    }

    private Path source(int chainCount) throws Exception {
        var source = Files.createDirectories(temp.resolve("raw"));
        var bones = new ArrayList<String>();
        bones.add("""
            {"name":"body","pivot":[0,0,0]}
            """);
        for (int i = 0; i < chainCount; ++i) {
            bones.add("""
                {"name":"root%1$d","parent":"body","pivot":[0,4,0]},
                {"name":"middle%1$d","parent":"root%1$d","pivot":[0,8,0]},
                {"name":"tip%1$d","parent":"middle%1$d","pivot":[%1$d,12,0]}
                """.formatted(i));
        }
        Files.writeString(source.resolve("geo.json"), """
            {"format_version":"1.12.0","minecraft:geometry":[{
              "description":{"identifier":"geometry.chain","texture_width":64,"texture_height":64},
              "bones":[%s]}]}
            """.formatted(String.join(",", bones)));
        Files.writeString(source.resolve("ysm.json"), """
            {"spec":2,"files":{"player":{"model":{"main":"geo.json","arm":"geo.json"},
             "texture":["tex.png"],"physics":"physics.json"}}}
            """);
        try (var image = Objects
            .requireNonNull(getClass().getResourceAsStream("/assets/ysm/builtin/misc/1_alex/textures/gsl.png"))) {
            Files.copy(image, source.resolve("tex.png"));
        }
        return source;
    }

    private PhysicsModelProto compile(Path source, String physics) throws Exception {
        Files.writeString(source.resolve("physics.json"), physics);
        try (var vfs = new Directory(source)) {
            var compiled = ModelParser.compile(vfs, temp.resolve("staging"), DefaultAnimationFilter.keepAll());
            var handle = ManagedContainer.openDirect(compiled.stagedContainer(),
                new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("fixture.mxc")));
            try {
                return handle.view().getPlayer().readDefinition(() -> false, handle.chunks()).physics().get("main");
            } finally {
                handle.representation().close();
            }
        }
    }

    private void assertRejected(Path source, String physics, String diagnostic) {
        var failure = assertThrows(UncheckedIOException.class, () -> compile(source, physics));
        assertTrue(failure.getMessage().contains(diagnostic), failure::getMessage);
    }

    private static void assertContact(PhysicsModelProto model, int a, int b, boolean expected) {
        var first = model.rigidBodies().get(a);
        var second = model.rigidBodies().get(b);
        assertFalse(first.hasNone() || second.hasNone());
        boolean jointBlocks = model.joints().stream().anyMatch(
            joint -> joint.disableCollisions().orElse(false) && (joint.bodyAUnsafe() == a && joint.bodyBUnsafe() == b
                || joint.bodyAUnsafe() == b && joint.bodyBUnsafe() == a))
            || model.distanceJoints().stream()
                .anyMatch(joint -> joint.disableCollisions().orElse(false)
                    && (joint.bodyAUnsafe() == a && joint.bodyBUnsafe() == b
                        || joint.bodyAUnsafe() == b && joint.bodyBUnsafe() == a));
        boolean masked = (first.nonCollisionMaskUnsafe() & (1 << second.collisionGroupUnsafe())) != 0
            || (second.nonCollisionMaskUnsafe() & (1 << first.collisionGroupUnsafe())) != 0;
        int setA = first.nonCollisionSet().orElse(0);
        int setB = second.nonCollisionSet().orElse(0);
        boolean sameSet = setA != 0 && setA == setB;
        assertEquals(expected, !jointBlocks && !masked && !sameSet, () -> "collision bodies " + a + " and " + b);
    }

    private static String model(int bodies, int joints, String colliders, String chains) {
        return """
            {"rigid_bodies":[%s],"joints":[%s],"colliders":[%s],"chains":[%s]}
            """.formatted(String.join(",", Collections.nCopies(bodies, ADVANCED_BODY)),
            String.join(",", Collections.nCopies(joints, ADVANCED_JOINT)), colliders, chains);
    }

    private static String collider(int group, int mask) {
        return """
            {"bone":"body","shape":{"type":"sphere","radius":0.1},"collision_group":%d,"non_collision_mask":%d}
            """.formatted(group, mask);
    }

    private static String chain(int index, Integer group, boolean within, boolean between, boolean body) {
        return """
            {"root_bone":"root%d","radius":0.05,"self_collision":%b,"inter_chain_collision":%b,"collide_with_body":%b%s}
            """.formatted(index, within, between, body, group == null ? "" : ",\"collision_group\":" + group);
    }
}
