package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.entity.PhysicsLodScheduler.LodMode;
import com.elfmcys.ysm.client.physics.debug.PhysicsObservation.Reason;
import com.elfmcys.ysm.natives.render.NativePhysicsAsset;
import com.elfmcys.ysm.natives.render.NativePhysicsTemplate;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.Action;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.InvalidInputDiagnostic;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot;
import com.elfmcys.ysm.geckolib3.geo.PhysicsRenderRoot;
import net.minecraft.world.phys.Vec3;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

/**
 * One pose source owns its world for the installation's lifetime. The installation serializes decisions, completion and
 * draws, and pins the asset even when the first eligible sample is deferred.
 */
final class PlayerPhysicsSession implements AutoCloseable {
    private static final double JUMP_DISTANCE_SQUARED = 16 * 16;
    private static final double RESET_TICKS = 5;

    record Discontinuity(@Nullable Vec3 remoteTarget) {
    }

    record Frame(long id, ResourceLocation dimension, double worldTicks, @Nullable Discontinuity event,
        boolean interpolating, @Nullable PhysicsRenderRoot root, float bodyYaw, float headYaw, boolean seated,
        @Nullable Object debugSelection, LodMode lod, @Nullable Object epoch) {
        boolean enabled() {
            return epoch != null && lod != LodMode.SUSPENDED;
        }
    }

    private @Nullable PlayerPoses.Configuration pending;
    private NativePhysicsWorld world;
    private Frame processed;
    private Frame history;
    private NativePhysicsWorld.Sample sample;
    private Object sampleIdentity;
    private @Nullable Object debugSelection;
    private PhysicsDebugSnapshot debugSnapshot;
    private @Nullable InvalidInputDiagnostic lastInvalidInput;
    private boolean held;
    private boolean reportedInvalid;

    PlayerPhysicsSession(NativePhysicsWorld world) {
        this.world = world;
    }

    PlayerPhysicsSession(PlayerPoses.Configuration configuration) {
        pending = configuration;
    }

    static boolean longJump(double distanceSquared) {
        return distanceSquared >= JUMP_DISTANCE_SQUARED;
    }

    @Nullable
    Frame processedFrame(long frame, ResourceLocation dimension, @Nullable Discontinuity event) {
        return processed != null && processed.id() == frame && processed.dimension().equals(dimension)
            && processed.event() == event ? processed : null;
    }

    boolean needsDiscontinuitySample(Frame frame) {
        // A pending installation cannot use a landing-only pass. Its next real tick still goes through decide.
        if (pending != null && pending.current instanceof NativePhysicsTemplate)
            return false;
        return canSample() && frame.enabled() && frame.event() != null && !frame.interpolating() && (processed == null
            || processed.event() != frame.event() || processed.interpolating() && !alreadyProcessed(frame));
    }

    private boolean alreadyProcessed(Frame frame) {
        // Only a successful HOLD may yield to its own landing in the same frame. An invalid pose must wait.
        return processedFrame(frame.id(), frame.dimension(), frame.event()) != null
            && !(held && !frame.interpolating());
    }

    boolean canSample() {
        return world != null || pending != null && pending.current != null;
    }

    /** Revocation never grants another step or consumes a pending landing. */
    void suspend() {
        history = null;
        sample = null;
        sampleIdentity = null;
        debugSnapshot = null;
    }

    /**
     * Called even without a fresh pose. A non-null decision needs completion after animation cleanup if the
     * installation remains eligible. Only RESET and ADVANCE need parameter evaluation within the animation borrow.
     */
    @Nullable
    Action decide(Frame frame, boolean eligible) {
        if (!frame.enabled()) {
            suspend();
            return null;
        }
        if (history != null && sample(frame.dimension(), frame.event(), frame.epoch()) == null)
            suspend();
        if (!eligible || !canSample() || alreadyProcessed(frame))
            return null;
        if (history == null)
            return frame.interpolating() ? Action.HOLD : Action.RESET;
        double ticks = frame.worldTicks() - history.worldTicks();
        if (longJump(frame.root().distanceSquared(history.root())) || ticks >= RESET_TICKS)
            return Action.RESET;
        if (frame.lod() == LodMode.REUSE_ONLY && frame.id() - history.id() == 1) {
            // If animation missed the preferred parity, the next admitted sample must still advance.
            processed = frame;
            return null;
        }
        return ticks <= 0 ? Action.REUSE : Action.ADVANCE;
    }

    /** Borrows the coded pose and parameter batch synchronously. An invalid batch consumes the attempt without JNI. */
    void complete(Frame frame, Action action, float[] attributes, int entityId, @Nullable float[] parameters,
        boolean valid, @Nullable PhysicsCapture capture) {
        processed = frame;
        held = false;
        if (!valid) {
            invalidInput(entityId, null, capture);
            return;
        }
        var root = Objects.requireNonNull(frame.root());
        var previous = history;
        double dt = previous == null ? 0 : (frame.worldTicks() - previous.worldTicks()) / 20;
        NativePhysicsWorld.Sample result;
        PhysicsDebugSnapshot captured = null;
        try {
            if (world == null) {
                if (pending.current instanceof NativePhysicsTemplate template) {
                    // Only HOLD reaches here before initialization. Keep the landing eligible on successful validation.
                    var invalid = template.validateInput(0, root.x(), root.y(), root.z(), root.qx(), root.qy(),
                        root.qz(), root.qw(), attributes);
                    if (invalid != null)
                        invalidInput(entityId, invalid, capture);
                    else
                        held = true;
                    return;
                }
                world = NativePhysicsWorld.create((NativePhysicsAsset)pending.current);
                pending = null;
                if (debugSelection != null)
                    world.setDebugContactCapture(true);
            }
            // Revoke the previous draw before JNI can overwrite its source, even if debug capture later fails.
            if (action == Action.RESET || action == Action.ADVANCE)
                suspend();
            result = world.processBorrowed(action, dt, root.x(), root.y(), root.z(), root.qx(), root.qy(), root.qz(),
                root.qw(), attributes, parameters);
            if (result.result() == NativePhysicsWorld.Result.OK || result.result() == NativePhysicsWorld.Result.RESET) {
                sampleIdentity = new Object();
                if (debugSelection != null && debugSelection == frame.debugSelection()) {
                    if (capture == null) {
                        captured = world.readDebugSnapshot();
                    } else {
                        try {
                            captured = world.readRecordingSnapshot();
                        } catch (IllegalStateException failure) {
                            // A missing diagnostic ends the observation without invalidating a solved pose.
                            YesSteveModel.LOGGER.warn("Failed to capture physics for entity {}", entityId, failure);
                        }
                    }
                }
                if (capture != null)
                    capture.success(sampleIdentity, frame, previous, dt, attributes, result, captured);
            }
        } catch (NativePhysicsWorld.CreationFailure failure) {
            if (capture != null)
                capture.failure(Reason.WORLD_CREATION, null);
            releaseWorld();
            YesSteveModel.LOGGER.warn("Could not initialize visual physics for entity {}", entityId);
            return;
        } catch (OutOfMemoryError failure) {
            // JNI can run out of memory after mutating the solver, before returning the new sample.
            close();
            throw failure;
        }
        switch (result.result()) {
            case OK, RESET -> {
                history = frame;
                sample = result;
                debugSnapshot = captured;
                lastInvalidInput = null;
            }
            case SKIPPED -> held = action == Action.HOLD;
            case INVALID_INPUT -> invalidInput(entityId, world.lastInvalidInput(), capture);
            case SOLVER_FAULT -> {
                if (capture != null)
                    capture.failure(Reason.SOLVER_FAULT, null);
                releaseWorld();
                YesSteveModel.LOGGER.warn("Visual physics solver failed for entity {}", entityId);
            }
        }
    }

    private void invalidInput(int entityId, @Nullable InvalidInputDiagnostic diagnostic,
        @Nullable PhysicsCapture capture) {
        if (capture != null)
            capture.failure(Reason.INVALID_INPUT, diagnostic);
        suspend();
        lastInvalidInput = diagnostic;
        if (reportedInvalid)
            return;
        reportedInvalid = true;
        if (diagnostic != null)
            YesSteveModel.LOGGER.warn("Invalid visual physics input for entity {}: {}", entityId,
                diagnostic.describe());
        else
            YesSteveModel.LOGGER.warn("Invalid visual physics input for entity {}", entityId);
    }

    /** Borrows the slot's current values until the next update. Draws retain only the publication identity. */
    @Nullable
    NativePhysicsWorld.Sample sample(ResourceLocation dimension, @Nullable Discontinuity event,
        @Nullable Object epoch) {
        return history != null && history.dimension().equals(dimension) && history.event() == event
            && history.epoch() == epoch ? sample : null;
    }

    @Nullable
    Object sampleIdentity(ResourceLocation dimension, @Nullable Discontinuity event, @Nullable Object epoch) {
        return sample(dimension, event, epoch) == null ? null : sampleIdentity;
    }

    @Nullable
    PhysicsRenderRoot renderRoot(long frame, ResourceLocation dimension, @Nullable Discontinuity event,
        @Nullable Object epoch) {
        var captured = processedFrame(frame, dimension, event);
        return captured != null && sample(dimension, event, epoch) != null ? captured.root() : null;
    }

    @Nullable
    PhysicsDebugSnapshot debugSnapshot() {
        return debugSnapshot;
    }

    @Nullable
    InvalidInputDiagnostic lastInvalidInput() {
        return lastInvalidInput;
    }

    boolean hasDebugSelection(Object selection) {
        return debugSelection == selection;
    }

    void startDebug(Object selection) {
        if (world != null) {
            world.setDebugContactCapture(true);
            try {
                // A paused installation can already have complete geometry, but the new listener has no contact
                // history.
                if (sample != null)
                    debugSnapshot = world.readDebugSnapshot();
            } catch (RuntimeException | Error failure) {
                world.setDebugContactCapture(false);
                throw failure;
            }
        }
        debugSelection = selection;
    }

    void stopDebug(Object selection) {
        if (debugSelection != selection)
            return;
        debugSelection = null;
        debugSnapshot = null;
        if (world != null)
            world.setDebugContactCapture(false);
    }

    @Override
    public void close() {
        debugSelection = null;
        releaseWorld();
    }

    // A solver fault ends the world, but the selected installation can still report that it has no sample.
    private void releaseWorld() {
        var retired = world;
        pending = null;
        world = null;
        processed = null;
        suspend();
        lastInvalidInput = null;
        if (retired != null)
            retired.close();
    }
}
