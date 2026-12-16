package com.elfmcys.ysm.client.physics.debug;

import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController.Kind;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController.Layer;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController.Selection;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController.View;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.InvalidInputDiagnostic;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.InvalidInputReason;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsDistanceFrequencySpringProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsDistanceJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsMode;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuatProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsRigidBodyProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSphereProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto;
import java.util.List;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.network.chat.contents.TranslatableContents;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class PhysicsDebugHudTest {
    @Test
    void nodeAndPairLinesReflectNonCollisionSetAndIgnoreSelfPair() {
        var model = PhysicsModelProto.newBuilder().addRigidBodies(body("a", 5)).addRigidBodies(body("b", 5))
            .addRigidBodies(body("c", 0)).build();

        var nodeWithSet =
            keys(PhysicsDebugHud.lines(new View(model, null, Layer.ALL, new Selection(Kind.NODE, 0, -1), 1)));
        assertTrue(nodeWithSet.contains("hud.ysm.physics.non_collision_set"));

        var nodeWithoutSet =
            keys(PhysicsDebugHud.lines(new View(model, null, Layer.ALL, new Selection(Kind.NODE, 2, -1), 1)));
        assertFalse(nodeWithoutSet.contains("hud.ysm.physics.non_collision_set"));

        var sharedPair = PhysicsDebugHud.lines(new View(model, null, Layer.ALL, new Selection(Kind.PAIR, 0, 1), 1));
        assertTrue(keys(sharedPair).contains("hud.ysm.physics.pair.non_collision_set"));
        assertTrue(permissionKey(sharedPair).equals("hud.ysm.physics.pair.blocked"));

        var selfPair = PhysicsDebugHud.lines(new View(model, null, Layer.ALL, new Selection(Kind.PAIR, 0, 0), 1));
        assertTrue(keys(selfPair).contains("hud.ysm.physics.pair.no_collision_layer"));
        assertFalse(keys(selfPair).contains("hud.ysm.physics.pair.non_collision_set"));
        assertTrue(permissionKey(selfPair).equals("hud.ysm.physics.pair.blocked"));
    }

    @Test
    void distanceJointAndInvalidInputDiagnosticRenderInHud() {
        var tether = PhysicsDistanceJointProto.newBuilder().setName("link.a.c").setBodyA(0).setBodyB(2)
            .setAnchorA(PhysicsVec3Proto.newBuilder().setX(0).setY(0).setZ(0).build())
            .setAnchorB(PhysicsVec3Proto.newBuilder().setX(1).setY(0).setZ(0).build()).setMinDistance(0.5f)
            .setMaxDistance(1.2f)
            .setFrequency(
                PhysicsDistanceFrequencySpringProto.newBuilder().setFrequencyHz(3f).setDampingRatio(0.9f).build())
            .setDisableCollisions(true).build();
        var model = PhysicsModelProto.newBuilder().addRigidBodies(body("a", 0)).addRigidBodies(body("b", 0))
            .addRigidBodies(body("c", 0)).addDistanceJoints(tether).build();

        var diag = new InvalidInputDiagnostic(InvalidInputReason.NON_UNIFORM_SCALE, 2, "UpperBody");
        var overview =
            keys(PhysicsDebugHud.lines(new View(model, null, Layer.ALL, new Selection(Kind.ALL, -1, -1), 1, diag)));
        assertTrue(overview.contains("hud.ysm.physics.invalid_input"));

        var blockedPair = PhysicsDebugHud.lines(new View(model, null, Layer.ALL, new Selection(Kind.PAIR, 0, 2), 1));
        assertTrue(keys(blockedPair).contains("hud.ysm.physics.pair.joint_blocks"));
        assertTrue(permissionKey(blockedPair).equals("hud.ysm.physics.pair.blocked"));

        var distanceLines =
            keys(PhysicsDebugHud.lines(new View(model, null, Layer.ALL, new Selection(Kind.CONSTRAINT, 0, -1), 1)));
        assertTrue(distanceLines.contains("hud.ysm.physics.no_sample"));
        assertFalse(distanceLines.contains("hud.ysm.physics.spring.distance_frequency"));
        assertFalse(keys(blockedPair).contains("hud.ysm.physics.contact"));
        var node = keys(PhysicsDebugHud.lines(new View(model, null, Layer.ALL, new Selection(Kind.NODE, 0, -1), 1)));
        assertTrue(node.contains("hud.ysm.physics.no_sample"));
        assertFalse(node.contains("hud.ysm.physics.material"));
    }

    @Test
    void repeatedPagingKeepsWrappedRowsAndClampsAfterWithdrawal() {
        var rows = List.of("a", "b", "c", "d", "e").stream()
            .map(value -> FormattedCharSequence.forward(value, Style.EMPTY)).toList();
        for (int index : new int[] {1, 2, 3, 4, 2, 1}) {
            var page = PhysicsDebugHud.paginate(120, 0.75f, rows, 3, index);
            assertEquals(3, page.count());
            int first = Math.min(2, index - 1) * 2;
            assertEquals(rows.subList(first, Math.min(first + 2, 5)), page.rows());
            assertEquals(Math.min(index, 3), args(List.of(page.footer()), "page")[0]);
        }
        var withdrawn = PhysicsDebugHud.paginate(120, 1, rows.subList(0, 2), 3, 3);
        assertEquals(1, withdrawn.count());
        assertEquals(rows.subList(0, 2), withdrawn.rows());
    }

    public static void checkResolved(PhysicsModelProto model, PhysicsDebugSnapshot snapshot) {
        assertFalse(model.rigidBodies().get(1).hasMass());
        assertFalse(model.joints().get(0).swingTwist().hasTwistMin());
        var node = PhysicsDebugHud.lines(new View(model, snapshot, Layer.ALL, new Selection(Kind.NODE, 1, -1), 1));
        assertEquals(0.25, scalar(node, "mass_decay", 0));
        var joint =
            PhysicsDebugHud.lines(new View(model, snapshot, Layer.ALL, new Selection(Kind.CONSTRAINT, 0, -1), 1));
        assertEquals("[-25.0000°, 10.0000°]", args(joint, "joint.twist_limit")[0]);
    }

    public static void checkCompletedSample(PhysicsModelProto model, PhysicsDebugSnapshot snapshot, int n) {
        var node = PhysicsDebugHud.lines(new View(model, snapshot, Layer.ALL, new Selection(Kind.NODE, 1, -1), 1));
        assertTrue(keys(node).contains(n == 1 ? "hud.ysm.physics.author_off" : "hud.ysm.physics.author_on"));
        var reason = switch (n) {
            case 1 -> "author";
            case 2 -> "zero_scale";
            case 3 -> "hidden";
            default -> "none";
        };
        assertEquals("hud.ysm.physics.body." + reason, nested(node, "body.state", 1));
        assertEquals("(" + n + ".00000, 0, 0)", args(node, "world_gravity")[0]);
        assertEquals(1.5, scalar(node, "material", 0));
        assertEquals(0.25, scalar(node, "material", 1));
        assertEquals(Math.log(2), scalar(node, "mass_decay", 1), 1e-5);
        assertEquals(-2, scalar(node, "gravity", 0));
        assertEquals(0.75, scalar(node, "gravity", 1));
        assertEquals(0.5, scalar(node, "immobile", 0));

        var pair = PhysicsDebugHud.lines(new View(model, snapshot, Layer.ALL, new Selection(Kind.PAIR, 0, 1), 1));
        assertEquals("hud.ysm.physics.pair.allowed", permissionKey(pair));
        assertEquals("hud.ysm.physics.contact." + (n == 1 ? "unsampled" : n < 4 ? "no_manifold" : "touching"),
            nested(pair, "contact", 0));
        var joint =
            PhysicsDebugHud.lines(new View(model, snapshot, Layer.ALL, new Selection(Kind.CONSTRAINT, 0, -1), 1));
        var edge =
            PhysicsDebugHud.lines(new View(model, snapshot, Layer.ALL, new Selection(Kind.CONSTRAINT, 1, -1), 1));
        for (var lines : List.of(joint, edge)) {
            assertTrue(
                keys(lines).contains("hud.ysm.physics.joint." + (n == 1 ? "author" : n < 4 ? "endpoint" : "enabled")));
        }
        assertEquals(n >= 4, keys(joint).contains("hud.ysm.physics.joint.target_rotation"));
        assertEquals("hud.ysm.physics.target." + (n == 4 ? "animation" : "rest_pose"),
            nested(joint, "joint.target", 0));
        assertEquals(n * 10, Double.parseDouble(args(joint, "joint.cone_limit")[0].toString().replace("°", "")), 1e-4);
        assertEquals("(1.00000, 2.00000, 3.00000)", args(joint, "spring.stiffness_angular")[0]);
        assertEquals("(0, 0, 4.00000)", args(joint, "spring.stiffness_angular")[1]);
        String window = n >= 4 ? "joint.distance_live" : "joint.distance_preview";
        assertEquals(n < 3 ? 0 : 0.1, scalar(edge, window, 0));
        assertEquals(n < 3 ? 0 : 0.4, scalar(edge, window, 1));
        assertEquals(3, scalar(edge, "spring.distance_frequency", 0));
        assertEquals(0.5, scalar(edge, "spring.distance_frequency", 1));
    }

    private static double scalar(List<Component> lines, String key, int index) {
        return Double.parseDouble(args(lines, key)[index].toString());
    }

    private static String nested(List<Component> lines, String key, int index) {
        var component = (Component)args(lines, key)[index];
        return ((TranslatableContents)component.getContents()).getKey();
    }

    private static Object[] args(List<Component> lines, String key) {
        for (var line : lines)
            if (line.getContents() instanceof TranslatableContents text
                && text.getKey().equals("hud.ysm.physics." + key))
                return text.getArgs();
        throw new AssertionError("Missing line " + key);
    }

    private static PhysicsRigidBodyProto body(String name, int nonCollisionSet) {
        var builder = PhysicsRigidBodyProto.newBuilder().setName(name).setMode(PhysicsMode.MODE_1_PHYSICS)
            .setSphere(PhysicsSphereProto.newBuilder().setRadius(0.1f).build())
            .setLocalPosition(PhysicsVec3Proto.newBuilder().setX(0).setY(0).setZ(0).build())
            .setLocalRotation(PhysicsQuatProto.newBuilder().setX(0).setY(0).setZ(0).setW(1).build())
            .setCollisionGroup(1).setNonCollisionMask(0).setMass(0.1f).setLinearDamping(0).setAngularDamping(0)
            .setRestitution(0).setFriction(0.5f);
        if (nonCollisionSet != 0) {
            builder.setNonCollisionSet(nonCollisionSet);
        }
        return builder.build();
    }

    private static List<String> keys(List<Component> lines) {
        return lines.stream().map(Component::getContents).filter(TranslatableContents.class::isInstance)
            .map(content -> ((TranslatableContents)content).getKey()).toList();
    }

    private static String permissionKey(List<Component> lines) {
        return nested(lines, "pair.permission", 0);
    }
}
