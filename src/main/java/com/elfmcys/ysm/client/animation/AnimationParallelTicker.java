package com.elfmcys.ysm.client.animation;

import com.elfmcys.ysm.capability.VehicleAnimatableCapability;
import com.elfmcys.ysm.capability.VehicleAnimatableCapabilityProvider;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.client.entity.PhysicsLodScheduler;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.util.CleanupFailures;
import com.elfmcys.ysm.util.RenderUtil;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.lang.ref.WeakReference;

/**
 * Coordinates one world's ordinary animation invocation and its final projection window.
 *
 * <p>
 * Execution: the host invokes this coordinator on the main thread. The host must pair scheduleAll() with waitAll()
 * before leaving the invocation, including when scheduling fails. Scheduled tasks own separate entity state and receive
 * rider root inputs sampled before submission.
 *
 * <p>
 * Ownership: registrations are weak. The invocation retains scheduled owners until every task and final projection is
 * drained.
 *
 * <p>
 * Seam: implements the ordinary invocation portion of [execution authority and task
 * handoff](docs/architecture/animation/entity-lifecycle.md#执行权与任务交接).
 */
public class AnimationParallelTicker {
    private static final ReferenceArrayList<WeakReference<AnimatableEntity<?>>> VEHICLE_LIST =
        new ReferenceArrayList<>(4);
    private static final ReferenceArrayList<WeakReference<AnimatableEntity<?>>> ANIMATABLE_LIST =
        new ReferenceArrayList<>(64);
    private static final ReferenceArrayList<AnimatableEntity<?>> TASK_LIST = new ReferenceArrayList<>(16);
    private static FrameEffects frameEffects;
    // Task submission publishes the samples. Only the main thread mutates the map, before submission and after drain.
    private static final Reference2ObjectOpenHashMap<Entity, VehicleProjection> VEHICLE_PROJECTIONS =
        new Reference2ObjectOpenHashMap<>(4);
    // Draws and synchronous samples share this main-thread map. Workers receive their values directly.
    private static final Reference2ObjectOpenHashMap<Entity, RiderRoot> RIDER_ROOTS =
        new Reference2ObjectOpenHashMap<>(4);
    private static boolean invocationActive;
    private static Throwable invocationFailure;
    private static long worldFrame;

    public static void beginFrame() {
        worldFrame++;
    }

    public static long worldFrame() {
        return worldFrame;
    }

    public static boolean isInvocationActive() {
        return invocationActive;
    }

    /**
     * Retains an owner until the complete invocation drain, including after scheduling failure or retirement.
     *
     * <p>
     * Requires: the invocation is open. The owner's retainForAnimationInvocation() calls this method once per
     * invocation, on the main thread. The owner maintains registration; this queue does not deduplicate entries.
     */
    public static void retainForFinalProjection(AnimatableEntity<?> owner) {
        TASK_LIST.add(owner);
    }

    /** Requires one registration after the assigned subject has successfully joined the level. */
    public static void add(AnimatableEntity<?> instance) {
        var owners = instance instanceof VehicleAnimatableCapability ? VEHICLE_LIST : ANIMATABLE_LIST;
        owners.add(new WeakReference<>(instance));
    }

    public static void retireLevel(Level level) {
        PhysicsLodScheduler.reset();
        var failure = retireLevel(level, VEHICLE_LIST, null);
        throwFailure(retireLevel(level, ANIMATABLE_LIST, failure));
    }

    private static @Nullable Throwable retireLevel(Level level,
        ReferenceArrayList<WeakReference<AnimatableEntity<?>>> owners, @Nullable Throwable failure) {
        var iterator = owners.iterator();
        while (iterator.hasNext()) {
            var animatable = iterator.next().get();
            if (animatable == null) {
                iterator.remove();
            } else if (animatable.getEntity().level() == level) {
                iterator.remove();
                try {
                    animatable.retire();
                } catch (RuntimeException | Error next) {
                    failure = CleanupFailures.merge(failure, next);
                }
            }
        }
        return failure;
    }

    /** The host render call can fail after its animation workers have already started. */
    public static void renderWorld(float partialTick, Runnable render) {
        if (invocationActive)
            throw new IllegalStateException("Recursive world animation invocation");
        Throwable renderFailure = null;
        com.elfmcys.ysm.util.RenderUtil.setRenderingLevel(true);
        try {
            scheduleAll(partialTick);
            render.run();
        } catch (RuntimeException | Error error) {
            renderFailure = error;
            throw error;
        } finally {
            try {
                waitAll();
            } catch (RuntimeException | Error cleanup) {
                var failure = CleanupFailures.merge(renderFailure, cleanup);
                if (failure != renderFailure)
                    throwFailure(failure);
            } finally {
                com.elfmcys.ysm.util.RenderUtil.setRenderingLevel(false);
            }
        }
    }

    /**
     * Opens one invocation and schedules active registered owners.
     *
     * <p>
     * Failure: owner scheduling failures accumulate for waitAll(). An empty world still requires waitAll() to close the
     * invocation. Recursive invocation is a caller violation.
     */
    public static void scheduleAll(final float partialTick) {
        if (invocationActive)
            throw new IllegalStateException("Recursive world animation invocation");
        invocationActive = true;
        frameEffects = FrameEffects.open();
        invocationFailure = null;
        final Minecraft mc = Minecraft.getInstance();
        final LocalPlayer localPlayer = mc == null ? null : mc.player;
        if (localPlayer == null) {
            return;
        }
        if (!ClientConfig.DISABLE_VEHICLE_MODEL.get())
            sampleVehicleProjections();
        scheduleOwners(VEHICLE_LIST, partialTick);
        PhysicsLodScheduler.beginFrame(ANIMATABLE_LIST, partialTick, worldFrame);
        scheduleOwners(ANIMATABLE_LIST, partialTick);
    }

    private static void scheduleOwners(ReferenceArrayList<WeakReference<AnimatableEntity<?>>> owners,
        float partialTick) {
        var iterator = owners.iterator();
        while (iterator.hasNext()) {
            final AnimatableEntity<?> animatable = iterator.next().get();
            if (animatable == null) {
                iterator.remove();
                continue;
            }
            if (!animatable.isActive()) {
                // Client entity revival is outside this scheduler's lifecycle contract.
                iterator.remove();
                try {
                    animatable.retire();
                } catch (RuntimeException | Error failure) {
                    invocationFailure = CleanupFailures.merge(invocationFailure, failure);
                }
                continue;
            }

            try {
                schedule(animatable, partialTick);
            } catch (RuntimeException | Error failure) {
                invocationFailure = CleanupFailures.merge(invocationFailure, failure);
            }
        }
    }

    private static void sampleVehicleProjections() {
        for (var reference : VEHICLE_LIST) {
            if (!(reference.get() instanceof VehicleAnimatableCapability vehicle) || !vehicle.isActive())
                continue;
            try {
                var subject = vehicle.getEntity();
                var passenger = subject.getFirstPassenger();
                if (passenger == null)
                    continue;
                vehicle.refreshPresentation();
                if (vehicle.isPresentationAllowed() && vehicle.canEvaluate()) {
                    VEHICLE_PROJECTIONS.put(passenger,
                        new VehicleProjection(subject, vehicle, vehicle.projectionIdentity()));
                }
            } catch (RuntimeException | Error failure) {
                invocationFailure = CleanupFailures.merge(invocationFailure, failure);
            }
        }
    }

    /** Borrows the corresponding vehicle's completed pose on the main thread. */
    public static RiderPose captureRiderPose(Entity rider) {
        var vehicle = rider.getVehicle();
        if (vehicle == null || ClientConfig.DISABLE_VEHICLE_MODEL.get()) {
            if (!RIDER_ROOTS.isEmpty())
                RIDER_ROOTS.remove(rider);
            return RiderPose.NONE;
        }
        var captured = RIDER_ROOTS.get(rider);
        if (captured != null && captured.vehicle() == vehicle && captured.current())
            return captured.pose();
        RIDER_ROOTS.remove(rider);
        var owner = vehicle.getCapability(VehicleAnimatableCapabilityProvider.CAP).orElse(null);
        if (owner == null || !owner.isAssigned() || !owner.isActive())
            return RiderPose.NONE;
        // The vehicle can install its first replacement while returning the frame's task.
        owner.refreshPresentation();
        if (!owner.isPresentationAllowed() || !owner.canEvaluate() || !vehicle.getPassengers().contains(rider))
            return RiderPose.NONE;
        var rotation = owner.getRotation();
        // A retained vehicle can still render its tilt while the requested replacement is pending.
        boolean adjustSeat = owner.hasMatchingInstallation();
        var pose = new RiderPose(adjustSeat ? RenderUtil.passengerPositionOffset(rider, vehicle) : 0,
            rotation == null ? 0 : rotation.x, rotation == null ? 0 : rotation.z);
        if (invocationActive)
            RIDER_ROOTS.put(rider, new RiderRoot(vehicle, owner, owner.projectionIdentity(), adjustSeat, pose));
        return pose;
    }

    private record RiderRoot(Entity vehicle, VehicleAnimatableCapability owner, Object installation, boolean adjustSeat,
        RiderPose pose) {
        boolean current() {
            return owner.isActive() && owner.projectionIdentity() == installation && owner.isPresentationAllowed()
                && owner.hasMatchingInstallation() == adjustSeat && owner.canEvaluate();
        }
    }

    /** Frame-local identity carries only values into the worker and the physics timeline. */
    public record RiderPose(double offsetY, float pitch, float roll) {
        public static final RiderPose NONE = new RiderPose(0, 0, 0);
    }

    public static @Nullable VehicleProjection vehicleProjection(Entity passenger) {
        if (invocationActive)
            return VEHICLE_PROJECTIONS.get(passenger);
        var vehicle = passenger.getVehicle();
        if (vehicle == null || vehicle.getFirstPassenger() != passenger)
            return null;
        var owner = vehicle.getCapability(VehicleAnimatableCapabilityProvider.CAP).orElse(null);
        return owner == null || !owner.isPresentationAllowed() || !owner.canEvaluate() ? null
            : new VehicleProjection(vehicle, owner, owner.projectionIdentity());
    }

    public record VehicleProjection(Entity vehicle, VehicleAnimatableCapability owner, Object installation) {
        public boolean current(Entity passenger) {
            return passenger.getVehicle() == vehicle && vehicle.getFirstPassenger() == passenger
                && owner.canAdoptProjection(installation);
        }
    }

    /**
     * Adds one owner to the open invocation before starting its update.
     *
     * <p>
     * Requires: scheduleAll() has opened the invocation. The caller schedules each owner at most once in this
     * invocation and preserves the matching waitAll() obligation after failure. The task list retains an owner whenever
     * a submitted task still needs its terminal handoff.
     */
    public static void schedule(AnimatableEntity<?> owner, float partialTick) {
        if (!invocationActive)
            throw new IllegalStateException("Asynchronous animation requires a world invocation");
        owner.beginAsyncUpdate(partialTick);
    }

    /**
     * Drains every retained task, then attempts every final projection, before closing the invocation.
     *
     * <p>
     * Failure: an owner failure does not skip other owners. The method clears invocation state before reporting a fatal
     * failure or, in its absence, the first ordinary failure with later failures suppressed.
     *
     * <p>
     * Execution: can block on each corresponding task get; completion of an individual future is not an owner-access
     * handoff.
     */
    public static void waitAll() {
        Throwable failure = invocationFailure;
        for (var animatable : TASK_LIST) {
            try {
                if (animatable.hasPendingUpdate())
                    animatable.waitForAsyncUpdate();
            } catch (RuntimeException | Error next) {
                failure = CleanupFailures.merge(failure, next);
            }
        }
        for (var animatable : TASK_LIST) {
            try {
                animatable.finishProjections(true);
            } catch (RuntimeException | Error next) {
                failure = CleanupFailures.merge(failure, next);
            }
        }
        for (var animatable : TASK_LIST)
            animatable.releaseAnimationInvocation();
        TASK_LIST.clear();
        PhysicsLodScheduler.endFrame();
        VEHICLE_PROJECTIONS.clear();
        RIDER_ROOTS.clear();
        invocationFailure = null;
        invocationActive = false;
        var effects = frameEffects;
        frameEffects = null;
        if (effects != null) {
            try {
                effects.close();
            } catch (RuntimeException | Error next) {
                failure = CleanupFailures.merge(failure, next);
            }
        }
        throwFailure(failure);
    }

    private static void throwFailure(@Nullable Throwable failure) {
        if (failure instanceof RuntimeException error)
            throw error;
        if (failure instanceof Error error)
            throw error;
    }
}
