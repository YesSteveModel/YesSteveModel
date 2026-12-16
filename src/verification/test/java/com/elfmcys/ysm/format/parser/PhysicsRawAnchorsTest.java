package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.command.sub.ModelCommand;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.domain.ModelScanReport;
import com.elfmcys.ysm.model.domain.ModelScanWarning;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class PhysicsRawAnchorsTest {
    private static final String ANCHOR = """
        {"mode":"MODE_0_BONE","name":"base","bone":"P","shape":{"type":"sphere","radius":"0.12"},
         "local_position":[0.02,"0.03",0.04]}
        """;
    private static final String SKIRT = """
        {"mode":"MODE_2_PHYSICS_BONE","name":"skirt","bone":"LeftClothe","shape":{"type":"sphere","radius":0.03},
         "mass":"0.1","local_position":[0,0,0.1]}
        """;
    private static final String FREE = """
        {"mode":"MODE_1_PHYSICS","name":"free","shape":{"type":"box","half_extents":[0.01,0.02,"0.03"]},
         "mass":0.2,"local_position":[0.3,0,0]}
        """;
    private static final String BODIES = ANCHOR + "," + SKIRT + "," + FREE;
    private static final String LEFT = "[-0.29375,1.29375,-0.00625]";
    private static final double EPS = 1e-6;
    @TempDir
    Path temp;
    Path folder;

    @BeforeEach
    void createModel() throws Exception {
        folder = Files.createDirectories(temp.resolve("source"));
        Files.writeString(folder.resolve("ysm.json"), """
            {"spec":2,"files":{"player":{"model":{"main":"geo.json","arm":"geo.json"},
             "texture":["tex.png"],"physics":"physics.json"}}}
            """);
        Files.writeString(folder.resolve("geo.json"), """
            {"format_version":"1.12.0","minecraft:geometry":[{
              "description":{"identifier":"geometry.anchors","texture_width":64,"texture_height":64},
              "bones":[{"name":"P","pivot":[0,0,0]},
               {"name":"LeftClothe","parent":"P","pivot":[4.7,20.7,-0.1]},
               {"name":"Pin","pivot":[0,0,0],"rotation":[0,0,90]},
               {"name":"Sleeve","parent":"Pin","pivot":[-16,0,0]}]
            }]}
            """);
        try (var image = Objects
            .requireNonNull(getClass().getResourceAsStream("/assets/ysm/builtin/misc/1_alex/textures/gsl.png"))) {
            Files.copy(image, folder.resolve("tex.png"));
        }
    }

    @Test
    void inferAfterResolutionAndKeepModelOffsetsIndependentOfBindRotation() throws Exception {
        for (var endpoints : List.of("0,1", "1,0", "1,2", "2,1")) {
            var parts = endpoints.split(",");
            var joint = read(joint(BODIES, parts[0], parts[1], "")).joints().get(0);
            point(joint.anchorPosition(), -0.29375, 1.29375, -0.00625);
        }
        var explicit = joint(BODIES, "0", "1", "\"anchor_bone\":\"LeftClothe\",");
        point(read(explicit).joints().get(0).anchorPosition(), -0.29375, 1.29375, -0.00625);
        var offset = joint(BODIES, "0", "1", "\"anchor_bone\":\"Sleeve\",\"anchor_offset\":[0.1,0,0],");
        var pivot = read(offset).joints().get(0);
        point(pivot.anchorPosition(), 0.1, 1, 0);
        assertEquals(1, pivot.bodyBUnsafe());
        assertEquals(1, compile(offset).diagnostics().size());
        var both = SKIRT + "," + SKIRT.replace("LeftClothe", "Sleeve");
        point(read(joint(both, "0", "1", "")).joints().get(0).anchorPosition(), 0, 1, 0);
        point(read(joint(both, "1", "0", "")).joints().get(0).anchorPosition(), -0.29375, 1.29375, -0.00625);
        var parentChild = SKIRT.replace("LeftClothe", "P") + "," + SKIRT;
        point(read(joint(parentChild, "1", "0", "")).joints().get(0).anchorPosition(), -0.29375, 1.29375, -0.00625);
        reject(joint(BODIES, "0", "2", ""), "anchor_bone");
        reject(joint(BODIES, "0", "1", "\"anchor_bone\":\"missing\","), "missing");
        for (var field : List.of("\"anchor_bone\":\"P\",", "\"anchor_offset\":[0,0,0],"))
            reject(joint(BODIES, "0", "1", field + "\"anchor_position\":" + LEFT + ","), "anchor_position");
    }

    @Test
    void onlyTheMatchingSupportErrorSuggestsMirroringAndOnlyLocally() throws Exception {
        var mirrored = "\"anchor_position\":[0.29375,1.29375,-0.00625],";
        var raw = joint(BODIES, "0", "1", mirrored);
        var converted = compile(raw);
        var local = converted.diagnostics().get(0);
        assertEquals(RawModelDiagnostic.Kind.PHYSICS_MODE2_UNANCHORED, local.kind());
        for (var expected : List.of("LeftClothe", "-0.293", "1.293", "-0.006", "body: P", "translation to zero",
            "unmirrored X", "anchor_bone"))
            assertTrue(local.detail().contains(expected), local.detail());
        var warn = new ModelScanWarning(CatalogRootKind.MODELS, "fixture", converted.modelHash(),
            ModelScanWarning.Kind.PHYSICS_MODE2_UNANCHORED,
            List.of(new ModelScanWarning.Detail(local.location(), -1, -1, local.detail())));
        var feedback = new ArrayList<String>();
        ModelCommand.reportErrors("Server", new ModelScanReport(Instant.EPOCH, Instant.EPOCH, List.of(), List.of(warn)),
            feedback::add);
        assertEquals(List.of("Server model scan: 0 error(s), 1 warning(s).",
            "fixture / physics.json: Mode 2 physics bone has no anchor"), feedback);
        for (var other : List.of(raw.replace("1.29375", "1.39"), joint(BODIES, "1", "2", mirrored),
            joint(BODIES, "0", "1", mirrored + "\"translation_limit_max\":[0.1,0,0],"))) {
            var reason = compile(other).diagnostics().get(0).detail();
            assertFalse(reason.contains("unmirrored X"), reason);
        }
        assertTrue(compile(joint(BODIES, "0", "1", "")).diagnostics().isEmpty());
    }

    @Test
    void variableCenterRequiresItsOwnFixedDistanceAnchorOrWholePivotPair() throws Exception {
        var distance = """
            {"rigid_bodies":[%s],"distance_joints":[{"body_a":"base","body_b":"skirt","anchor_a":[0.3,0,0]}]}
            """.formatted(BODIES);
        var edge = read(distance).distanceJoints().get(0);
        point(edge.anchorA(), 0.3, 0, 0);
        point(edge.anchorB(), -0.29375, 1.29375, 0.09375);
        reject(distance.replace("\"anchor_a\":[0.3,0,0]", "\"min_distance\":1,\"max_distance\":1"), "anchor_a");
        reject(distance.replace("\"base\",\"body_b\":\"skirt\"", "1,\"body_b\":0"), "anchor_b");
        var pairs = """
            {"rigid_bodies":[%s],"chain_links":[{"pairs":[["base","skirt"],["free","base"]],"anchor":"PIVOT"}]}
            """.formatted(BODIES);
        var links = read(pairs).distanceJoints();
        point(links.get(0).anchorA(), 0, 0, 0);
        point(links.get(0).anchorB(), -0.29375, 1.29375, -0.00625);
        point(links.get(1).anchorA(), 0.3, 0, 0);
        point(links.get(1).anchorB(), 0, 0, 0);
        reject(pairs.replace("PIVOT", "CENTER"), "PIVOT");
        reject(pairs.replace(",\"anchor\":\"PIVOT\"", ""), "PIVOT");
        read(pairs.replace("\"0.03\"", "0.03").replace("PIVOT", "CENTER"));
    }

    @Test
    void animationLimitCompletesOnlyAnAbsentTarget() throws Exception {
        var limit = "\"limit_pose\":\"ANIMATION\",";
        var follow = joint(BODIES, "0", "1", limit);
        var joint = read(follow).joints().get(0);
        assertEquals(PhysicsTargetPose.ANIMATION, joint.limitPoseUnsafe());
        assertEquals(PhysicsTargetPose.ANIMATION, joint.targetPoseUnsafe());
        var explicit = read(joint(BODIES, "0", "1", "\"target_pose\":\"ANIMATION\",")).joints().get(0);
        assertFalse(explicit.hasLimitPose());
        var dynamic = read(joint(BODIES, "0", "1", limit + "\"target_pose\":{\"animation_if\":\"r.move\"},"));
        assertFalse(dynamic.joints().get(0).hasTargetPose());
        for (var invalid : List.of(joint(BODIES, "1", "2", limit), follow.replace("ANIMATION", "v.follow"),
            joint(BODIES, "0", "1", limit + "\"target_pose\":\"REST_POSE\","),
            joint(BODIES, "0", "1", limit + "\"translation_limit_min\":[0,-0.1,0],")))
            assertThrows(UncheckedIOException.class, () -> compile(invalid));
    }

    @Test
    void aliasesAreStrictAndNumericNamesRemainStrings() throws Exception {
        var input = """
            {"rigid_bodies":[{"collision_group":"0","ignore_groups":["arm",3,"tail",6,7],%s}],
             "colliders":[{"bone":"P","collide_groups":[0,"0",3,4],"shape":{"type":"sphere","radius":0.05}}],
             "collision_groups":{"0":2,"arm":7,"tail":4}}
            """.formatted(SKIRT.substring(SKIRT.indexOf('{') + 1, SKIRT.lastIndexOf('}')));
        var bodies = read(input).rigidBodies();
        assertEquals(2, bodies.get(0).collisionGroupUnsafe());
        assertEquals(216, bodies.get(0).nonCollisionMaskUnsafe());
        assertEquals(65506, bodies.get(1).nonCollisionMaskUnsafe());
        for (var bad : List.of("{\"0\":2,\"arm\":7,\"tail\":4,\"arm\":6}", "{\"0\":2,\"arm\":7,\"tail\":7}",
            "{\"0\":2,\"arm\":7,\"tail\":16}", "[\"arm\",\"arm\",\"0\",\"tail\"]", "[\"arm\",\"0\",\"tail\",\" \"]",
            "[\"ARM\",\"0\",\"tail\"]", "null"))
            reject(input.replace("{\"0\":2,\"arm\":7,\"tail\":4}", bad), "group");
        reject(input.replace("\"ignore_groups\"", "\"collide_groups\":[],\"ignore_groups\""), "ignore_groups");
        reject(input.replace("\"ignore_groups\"", "\"non_collision_mask\":0,\"ignore_groups\""), "ignore_groups");
    }

    private static String joint(String bodies, String a, String b, String extra) {
        return """
            {"rigid_bodies":[%s],"joints":[{"body_a":%s,"body_b":%s,%s
            "rotation_limit":{"type":"CONE","cone_half_angle":35},"spring":{"type":"FREQUENCY"}}]}
            """.formatted(bodies, a, b, extra);
    }

    private void reject(String physics, String field) {
        var failure = assertThrows(UncheckedIOException.class, () -> compile(physics));
        assertTrue(failure.getMessage().contains(field), failure::getMessage);
    }

    private RawCompileResult compile(String physics) throws Exception {
        Files.writeString(folder.resolve("physics.json"), physics);
        try (var directory = new Directory(folder)) {
            return ModelParser.compile(directory, temp.resolve("staging"), DefaultAnimationFilter.keepAll());
        }
    }

    private PhysicsModelProto read(String physics) throws Exception {
        var file = compile(physics).stagedContainer();
        var h = ManagedContainer.openDirect(file,
            new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("fixture.mxc")));
        try (var representation = h.representation()) {
            return h.view().getPlayer().readDefinition(() -> false, h.chunks()).physics().get("main");
        }
    }

    private static void point(PhysicsVec3Proto v, double x, double y, double z) {
        assertEquals(x, v.xUnsafe(), EPS);
        assertEquals(y, v.yUnsafe(), EPS);
        assertEquals(z, v.zUnsafe(), EPS);
    }
}
