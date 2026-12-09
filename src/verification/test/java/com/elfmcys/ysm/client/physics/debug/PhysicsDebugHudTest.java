package com.elfmcys.ysm.client.physics.debug;

import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController.Kind;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController.Layer;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController.Selection;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController.View;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.InvalidInputDiagnostic;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.InvalidInputReason;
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
import net.minecraft.network.chat.contents.TranslatableContents;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PhysicsDebugHudTest {
    @Test
    void nodeAndPairLinesReflectNonCollisionSetAndIgnoreSelfPair() {
        var model = PhysicsModelProto.newBuilder()
            .addRigidBodies(body("a", 5))
            .addRigidBodies(body("b", 5))
            .addRigidBodies(body("c", 0))
            .build();

        var nodeWithSet = keys(PhysicsDebugHud.lines(new View(model, null, Layer.ALL, new Selection(Kind.NODE, 0, -1), 1)));
        assertTrue(nodeWithSet.contains("hud.ysm.physics.non_collision_set"));

        var nodeWithoutSet = keys(PhysicsDebugHud.lines(new View(model, null, Layer.ALL, new Selection(Kind.NODE, 2, -1), 1)));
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
        var tether = PhysicsDistanceJointProto.newBuilder()
            .setName("link.a.c")
            .setBodyA(0).setBodyB(2)
            .setAnchorA(PhysicsVec3Proto.newBuilder().setX(0).setY(0).setZ(0).build())
            .setAnchorB(PhysicsVec3Proto.newBuilder().setX(1).setY(0).setZ(0).build())
            .setMinDistance(0.5f).setMaxDistance(1.2f)
            .setFrequency(PhysicsDistanceFrequencySpringProto.newBuilder().setFrequencyHz(3f).setDampingRatio(0.9f).build())
            .setDisableCollisions(true)
            .build();
        var model = PhysicsModelProto.newBuilder()
            .addRigidBodies(body("a", 0))
            .addRigidBodies(body("b", 0))
            .addRigidBodies(body("c", 0))
            .addDistanceJoints(tether)
            .build();

        var diag = new InvalidInputDiagnostic(InvalidInputReason.NON_UNIFORM_SCALE, 2, "UpperBody");
        var overview = keys(PhysicsDebugHud.lines(new View(model, null, Layer.ALL, new Selection(Kind.ALL, -1, -1), 1, diag)));
        assertTrue(overview.contains("hud.ysm.physics.invalid_input"));

        var blockedPair = PhysicsDebugHud.lines(new View(model, null, Layer.ALL, new Selection(Kind.PAIR, 0, 2), 1));
        assertTrue(keys(blockedPair).contains("hud.ysm.physics.pair.joint_blocks"));
        assertTrue(permissionKey(blockedPair).equals("hud.ysm.physics.pair.blocked"));

        var distanceLines = keys(PhysicsDebugHud.lines(new View(model, null, Layer.ALL, new Selection(Kind.CONSTRAINT, 0, -1), 1)));
        assertTrue(distanceLines.contains("hud.ysm.physics.joint.distance_bounds"));
        assertTrue(distanceLines.contains("hud.ysm.physics.spring.distance_frequency"));
    }

    private static PhysicsRigidBodyProto body(String name, int nonCollisionSet) {
        var builder = PhysicsRigidBodyProto.newBuilder()
            .setName(name)
            .setMode(PhysicsMode.MODE_1_PHYSICS)
            .setSphere(PhysicsSphereProto.newBuilder().setRadius(0.1f).build())
            .setLocalPosition(PhysicsVec3Proto.newBuilder().setX(0).setY(0).setZ(0).build())
            .setLocalRotation(PhysicsQuatProto.newBuilder().setX(0).setY(0).setZ(0).setW(1).build())
            .setCollisionGroup(1)
            .setNonCollisionMask(0)
            .setMass(0.1f)
            .setLinearDamping(0)
            .setAngularDamping(0)
            .setRestitution(0)
            .setFriction(0.5f);
        if (nonCollisionSet != 0) {
            builder.setNonCollisionSet(nonCollisionSet);
        }
        return builder.build();
    }

    private static List<String> keys(List<Component> lines) {
        return lines.stream()
            .map(Component::getContents)
            .filter(TranslatableContents.class::isInstance)
            .map(content -> ((TranslatableContents)content).getKey())
            .toList();
    }

    private static String permissionKey(List<Component> lines) {
        for (var line : lines) {
            if (line.getContents() instanceof TranslatableContents content
                && content.getKey().equals("hud.ysm.physics.pair.permission")
                && content.getArgs().length == 1
                && content.getArgs()[0] instanceof Component arg
                && arg.getContents() instanceof TranslatableContents inner) {
                return inner.getKey();
            }
        }
        throw new AssertionError("Missing pair.permission line");
    }
}
