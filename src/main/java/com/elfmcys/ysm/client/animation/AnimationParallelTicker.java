package com.elfmcys.ysm.client.animation;

import com.elfmcys.ysm.capability.PlayerAnimatableCapability;
import com.elfmcys.ysm.capability.VehicleAnimatableCapability;
import com.elfmcys.ysm.capability.VehicleAnimatableCapabilityProvider;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.client.entity.PhysicsLodScheduler;
import com.elfmcys.ysm.client.entity.VehicleTaskGroup;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.geckolib3.geo.RiderPose;
import com.elfmcys.ysm.util.CleanupFailures;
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
 * before leaving the invocation, including when scheduling fails. Each task owns one entity. Riders consume the seats
 * published by the vehicle before their own physics evaluation.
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
    private static final Reference2ObjectOpenHashMap<Entity, VehicleFrame.Seat> SEATS =
        new Reference2ObjectOpenHashMap<>(4);
    private static final ReferenceArrayList<VehicleFrame> OCCUPIED = new ReferenceArrayList<>(4);
    private static boolean invocationActive;
    private static boolean worldPaused;
    private static Throwable invocationFailure;
    private static long worldFrame;
    private static long worldInvocation;

    /** Distinct world renders may share the same frame number and animation time. */
    public static long worldInvocation() {
        return worldInvocation;
    }

    public static void beginFrame() {
        worldFrame++;
        PhysicsLodScheduler.observeEnabled();
    }

    public static long worldFrame() {
        return worldFrame;
    }

    public static boolean isInvocationActive() {
        return invocationActive;
    }

    /** Task submission publishes this sample until the last world worker has joined. */
    public static boolean isWorldPaused() {
        return worldPaused;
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
        worldInvocation++;
        frameEffects = FrameEffects.open();
        invocationFailure = null;
        final Minecraft mc = Minecraft.getInstance();
        worldPaused = mc != null && mc.isPaused();
        final LocalPlayer localPlayer = mc == null ? null : mc.player;
        if (localPlayer == null) {
            return;
        }
        if (!ClientConfig.DISABLE_VEHICLE_MODEL.get())
            sampleVehicleProjections(partialTick);
        scheduleOwners(VEHICLE_LIST, partialTick);
        PhysicsLodScheduler.beginFrame(ANIMATABLE_LIST, partialTick, worldFrame);
        if (!OCCUPIED.isEmpty())
            scheduleOccupiedVehicles(partialTick);
        scheduleOwners(ANIMATABLE_LIST, partialTick);
    }

    private static void scheduleOccupiedVehicles(float partialTick) {
        // Only registered owners with a possible world sample need a dependency, including first installations.
        VehicleFrame local = null;
        for (var reference : ANIMATABLE_LIST) {
            if (reference.get() instanceof PlayerAnimatableCapability player) {
                var seat = SEATS.get(player.getEntity());
                if (seat != null && player.isActive()
                    && PhysicsLodScheduler.modeFor(player) != PhysicsLodScheduler.LodMode.SUSPENDED) {
                    seat.player = player;
                    var vehicle = seat.vehicle();
                    if (player.isLocalPlayer()) {
                        local = vehicle;
                        vehicle.first = seat;
                    } else if (vehicle.first == null) {
                        vehicle.first = seat;
                    }
                }
            }
        }
        if (local != null)
            scheduleVehicle(local, partialTick);
        for (var vehicle : OCCUPIED)
            if (vehicle != local)
                scheduleVehicle(vehicle, partialTick);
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
            if (!SEATS.isEmpty() && animatable instanceof PlayerAnimatableCapability player) {
                var seat = SEATS.get(player.getEntity());
                if (seat != null && seat.player == player)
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
                if (!SEATS.isEmpty() && animatable instanceof VehicleAnimatableCapability vehicle) {
                    var first = SEATS.get(vehicle.getEntity().getFirstPassenger());
                    if (first != null) {
                        OCCUPIED.add(first.vehicle());
                        continue;
                    }
                }
                animatable.world.submit(partialTick);
            } catch (RuntimeException | Error failure) {
                invocationFailure = CleanupFailures.merge(invocationFailure, failure);
            }
        }
    }

    private static void scheduleVehicle(VehicleFrame frame, float partialTick) {
        var group = frame.first == null ? null : new VehicleTaskGroup();
        try {
            frame.owner.world.submit(partialTick, group, frame, null);
            if (group == null)
                return;
            if (!frame.owner.hasPendingUpdate())
                group = null;
            var first = frame.first;
            first.player.world.submit(partialTick, group, null, first);
            for (var seat : frame.seats)
                if (seat != first && seat.player != null)
                    seat.player.world.submit(partialTick, group, null, seat);
        } catch (RuntimeException | Error failure) {
            invocationFailure = CleanupFailures.merge(invocationFailure, failure);
        } finally {
            if (group != null)
                group.dispatch();
        }
    }

    private static void sampleVehicleProjections(float partialTick) {
        for (var reference : VEHICLE_LIST) {
            if (!(reference.get() instanceof VehicleAnimatableCapability vehicle) || !vehicle.isActive())
                continue;
            try {
                var subject = vehicle.getEntity();
                var passenger = subject.getFirstPassenger();
                if (passenger == null)
                    continue;
                vehicle.world.refreshPresentation();
                if (!vehicle.isPresentationAllowed())
                    continue;
                var frame = new VehicleFrame(vehicle, partialTick);
                for (var seat : frame.seats)
                    SEATS.put(seat.passenger, seat);
                if (vehicle.canEvaluate()) {
                    VEHICLE_PROJECTIONS.put(passenger,
                        new VehicleProjection(subject, vehicle, vehicle.projectionIdentity()));
                }
            } catch (RuntimeException | Error failure) {
                invocationFailure = CleanupFailures.merge(invocationFailure, failure);
            }
        }
    }

    /** The dispatcher and the player renderer consume the same snapshot, even when the vehicle draws first. */
    public static RiderPose captureRiderPose(Entity rider, float partialTick) {
        var vehicle = rider.getVehicle();
        if (vehicle == null || ClientConfig.DISABLE_VEHICLE_MODEL.get())
            return RiderPose.NONE;
        var seat = SEATS.get(rider);
        if (seat != null && seat.vehicle().owner.getEntity() == vehicle)
            return seat.forDraw();
        if (invocationActive)
            return RiderPose.NONE;

        var owner = vehicle.getCapability(VehicleAnimatableCapabilityProvider.CAP).orElse(null);
        if (owner == null || !owner.isActive())
            return RiderPose.NONE;
        owner.world.refreshPresentation();
        if (!owner.canEvaluate())
            return RiderPose.NONE;
        var state = owner.outputs.previousModelState();
        int index = vehicle.getPassengers().indexOf(rider);
        if (state == null || index < 0)
            return RiderPose.NONE;
        var frame = new VehicleFrame(owner, partialTick);
        frame.publish(state, owner.hasMatchingInstallation());
        return frame.seats[index].forDraw();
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
        SEATS.clear();
        OCCUPIED.clear();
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
