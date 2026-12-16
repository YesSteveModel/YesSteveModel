package com.elfmcys.ysm.geckolib3.geo;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class PhysicsRenderRootTest {
    @Test
    void largeWorldMotionRetainsSmallModelOffsetsAndAnInPlaceTurn() {
        var scratch = new PhysicsRenderRoot.Scratch();
        var position = new Vec3(29_999_900, 80, -29_999_900);
        var before = scratch.capture(position, Vec3.ZERO);
        scratch.pose.translate(.03125, 0, -.015625);
        var moved = scratch.capture(position, Vec3.ZERO);
        scratch.pose.mulPose(new Quaternionf().rotationY(1.1f));
        var turned = scratch.capture(position, Vec3.ZERO);
        assertEquals(.03125, moved.x() - before.x());
        assertEquals(-.015625, moved.z() - before.z());
        assertEquals(0, turned.distanceSquared(moved));
        assertEquals(Math.sin(.55), turned.qy(), 1e-6);
    }

    @Test
    void aLaterCaptureCannotChangeTheRidersPublishedTransform() {
        var scratch = new PhysicsRenderRoot.Scratch();
        var rider = RiderPose.capture(new Matrix4f(), 180, -0.5, 0.2f, -0.4f);
        scratch.pose.translate(1, 2, 3);
        scratch.pose.mulPose(new Quaternionf().rotationY(0.8f));
        var body = new PhysicsRenderRoot.Body(new Vec3(10, 20, 30), new Vec3(1, 0, -1), scratch.pose.last().pose());
        var root = body.finish(rider);
        assertSame(rider, root.riderPose());

        assertTrue(scratch.reset());
        var next = scratch.capture(Vec3.ZERO, Vec3.ZERO);
        assertEquals(new PhysicsRenderRoot(0, 0, 0, 0, 0, 0, 0, 0, 0, 1, RiderPose.NONE), next);
        assertEquals(new Matrix3f(), scratch.pose.last().normal());

        var draw = new PoseStack();
        root.apply(draw, scratch.rotation);
        var expected = new Matrix4f().translation(1, 2, 3).rotateY(0.8f)
            .rotate(new Quaternionf().rotateZYX(rider.roll(), 0, rider.pitch()).invert()).translate(0, 0.01f, 0);
        assertEquals(11 + expected.m30(), root.x(), 1e-5);
        assertEquals(19.5 + expected.m31(), root.y(), 1e-5);
        assertEquals(29 + expected.m32(), root.z(), 1e-5);
        assertTrue(expected.equals(draw.last().pose(), 1e-5f));
        scratch.rotateRider(scratch.pose, -0.7f, 0.6f);
        assertTrue(expected.equals(draw.last().pose(), 1e-5f));
    }

    @ParameterizedTest
    @ValueSource(floats = {1f, 0.7f, -1.5f})
    void seatPrecedesBodyAndTheDrawAppliesItOnlyOnce(float scale) {
        var seat = new Matrix4f().translation(1, -2, 3).rotateZ(0.5f).scale(scale, 1.2f, 0.8f).rotateX(0.25f);
        var body = new Matrix4f().translation(0.6f, 0.7f, 0.8f).rotateY(1.1f);
        float angle = (float)Math.toRadians(180 - 37);
        var expected = new Matrix4f().rotationY(angle).mul(seat).rotateY(-angle).translate(0, -1.25f, 0).mul(body)
            .rotate(new Quaternionf().rotateZYX(0.2f, 0, -0.1f).invert()).translate(0, 0.01f, 0);
        var rider = RiderPose.capture(seat, 37, -1.25, -0.1f, 0.2f);
        var captured = new PhysicsRenderRoot.Body(new Vec3(30_000_000, 64, -30_000_000), new Vec3(1, 2, 3), body);
        body.identity();
        var root = captured.finish(rider);
        var draw = new PoseStack();
        rider.applySeat(draw);
        root.apply(draw, new Quaternionf());
        assertTrue(expected.equals(draw.last().pose(), 1e-5f));
        assertTrue(expected.normal(new Matrix3f()).equals(draw.last().normal(), 1e-5f));
        assertEquals(30_000_001d + expected.m30(), root.x(), 1e-5);
        assertEquals(66d + expected.m31(), root.y(), 1e-5);
        assertEquals(-29_999_997d + expected.m32(), root.z(), 1e-5);
        var rigid = new Quaternionf(root.qx(), root.qy(), root.qz(), root.qw());
        assertEquals(1, rigid.lengthSquared(), 1e-6);
        assertTrue(
            expected.getColumn(2, new Vector3f()).normalize().equals(rigid.transformPositiveZ(new Vector3f()), 1e-5f));
        assertTrue(expected.getColumn(1, new Vector3f()).dot(rigid.transformPositiveY(new Vector3f())) > 0);
    }

    @Test
    void missingSeatKeepsTheHostOffsetAndRetainedTilt() {
        assertSame(RiderPose.NONE, RiderPose.capture(null, 80, -3, 0, 0));
        var tilt = RiderPose.capture(null, 80, -3, 0.2f, 0);
        var draw = new PoseStack();
        tilt.applySeat(draw);
        assertEquals(new Matrix4f(), draw.last().pose());
        var root = new PhysicsRenderRoot.Body(Vec3.ZERO, Vec3.ZERO, new Matrix4f()).finish(tilt);
        root.apply(draw, new Quaternionf());
        assertTrue(new Matrix4f().rotationX(-0.2f).translate(0, 0.01f, 0).equals(draw.last().pose(), 1e-5f));
    }

    @Test
    void unbalancedHostTransformsCannotBeReused() {
        var scratch = new PhysicsRenderRoot.Scratch();
        scratch.pose.pushPose();
        assertFalse(scratch.reset());
    }
}
