package com.elfmcys.ysm.client.animation;

import com.elfmcys.ysm.capability.PlayerAnimatableCapability;
import com.elfmcys.ysm.capability.VehicleAnimatableCapability;
import com.elfmcys.ysm.client.renderer.replace.EntityRendererReplace;
import com.elfmcys.ysm.geckolib3.geo.PhysicsRenderRoot;
import com.elfmcys.ysm.geckolib3.geo.RiderPose;
import com.elfmcys.ysm.geckolib3.geo.animated.GeoModelState;
import com.elfmcys.ysm.util.RenderUtil;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import org.jetbrains.annotations.Nullable;

/** The main thread prepares the occupied seats. Only the vehicle task publishes their poses. */
public final class VehicleFrame {
    final VehicleAnimatableCapability owner;
    final Seat[] seats;
    private final float yaw;
    private final Object operation;
    @Nullable
    Seat first;
    private Object installation;
    private boolean returned;

    VehicleFrame(VehicleAnimatableCapability owner, float partialTick) {
        this.owner = owner;
        operation = owner.selectionOperation();
        var vehicle = owner.getEntity();
        yaw =
            EntityRendererReplace.getYaw(vehicle, Mth.lerp(partialTick, vehicle.yRotO, vehicle.getYRot()), partialTick);
        var passengers = vehicle.getPassengers();
        seats = new Seat[passengers.size()];
        for (int i = 0; i < seats.length; i++)
            seats[i] = new Seat(passengers.get(i));
    }

    /** Called inside the vehicle's exclusive window, before a draw can replace the native pose buffer. */
    public void publish(GeoModelState state, boolean matching) {
        var rotation = owner.getRotation();
        float pitch = rotation == null ? 0 : rotation.x;
        float roll = rotation == null ? 0 : rotation.z;
        for (int i = 0; i < seats.length; i++) {
            var seat = seats[i];
            seat.pose = RiderPose.capture(matching ? state.passengerPose(i) : null, yaw, seat.offset, pitch, roll);
        }
        installation = owner.projectionIdentity();
    }

    public final class Seat {
        final Entity passenger;
        private final double offset;
        @Nullable
        PlayerAnimatableCapability player;
        private RiderPose pose = RiderPose.NONE;
        private PhysicsRenderRoot.Body body;

        Seat(Entity passenger) {
            this.passenger = passenger;
            offset = RenderUtil.passengerPositionOffset(passenger, owner.getEntity());
        }

        VehicleFrame vehicle() {
            return VehicleFrame.this;
        }

        public void prepare(PhysicsRenderRoot.Body body) {
            this.body = body;
        }

        public boolean needsPose() {
            return body != null;
        }

        public PhysicsRenderRoot finishRoot() {
            return body.finish(pose);
        }

        RiderPose forDraw() {
            if (!returned) {
                owner.world.refreshPresentation();
                returned = true;
            }
            if (installation == null || owner.projectionIdentity() != installation
                || owner.selectionOperation() != operation || !owner.canEvaluate())
                return RiderPose.NONE;
            return pose;
        }
    }
}
