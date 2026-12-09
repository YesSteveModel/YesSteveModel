package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.entity.PhysicsLodScheduler.LodMode;
import com.elfmcys.ysm.natives.render.NativePhysicsAsset;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.Action;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.InvalidInputDiagnostic;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot;
import com.elfmcys.ysm.geckolib3.geo.PhysicsRenderRoot;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/** Mutable physics state confined to its animation installation's execution window. */
final class PlayerPhysicsSession implements AutoCloseable {
    private static final double JUMP_DISTANCE_SQUARED = 16 * 16;
    private static final double RESET_TICKS = 5;

    record Discontinuity(@Nullable Vec3 remoteTarget) {
    }

    record Frame(long id, ResourceKey<Level> dimension, double worldTicks, @Nullable Discontinuity event,
        boolean interpolating, PhysicsRenderRoot root, float bodyYaw, float headYaw, boolean seated,
        @Nullable Object debugSelection, LodMode lod) {
        Frame(long id, ResourceKey<Level> dimension, double worldTicks, @Nullable Discontinuity event,
            boolean interpolating, PhysicsRenderRoot root, float bodyYaw, float headYaw, boolean seated,
            @Nullable Object debugSelection) {
            this(id, dimension, worldTicks, event, interpolating, root, bodyYaw, headYaw, seated, debugSelection,
                LodMode.FULL);
        }
    }

    private NativePhysicsAsset pendingAsset;
    private NativePhysicsWorld world;
    private Frame processed;
    private Frame history;
    private NativePhysicsWorld.Sample sample;
    private @Nullable Object debugSelection;
    private PhysicsDebugSnapshot debugSnapshot;
    private @Nullable InvalidInputDiagnostic lastInvalidInput;
    private boolean needsReset;
    private boolean reportedInvalid;

    PlayerPhysicsSession(NativePhysicsWorld world) {
        this.world = world;
    }

    PlayerPhysicsSession(NativePhysicsAsset asset) {
        pendingAsset = asset;
    }

    static boolean longJump(double distanceSquared) {
        return distanceSquared >= JUMP_DISTANCE_SQUARED;
    }

    @Nullable
    Frame processedFrame(long frame, ResourceKey<Level> dimension, @Nullable Discontinuity event) {
        return processed != null && processed.id() == frame && processed.dimension() == dimension
            && processed.event() == event ? processed : null;
    }

    boolean needsDiscontinuitySample(Frame frame) {
        return canSample() && frame.event() != null && !frame.interpolating()
            && processedFrame(frame.id(), frame.dimension(), frame.event()) == null
            && (processed == null || processed.event() != frame.event() || processed.interpolating())
            && (history == null || history.event() != frame.event());
    }

    boolean canSample() {
        return world != null || pendingAsset != null;
    }

    void process(Frame frame, float[] attributes, int entityId) {
        if (processedFrame(frame.id(), frame.dimension(), frame.event()) != null)
            return;
        if (frame.lod() == LodMode.SUSPENDED) {
            processed = frame;
            sample = null;
            debugSnapshot = null;
            needsReset = true;
            return;
        }
        if (world == null) {
            if (pendingAsset == null)
                return;
            // A presentation-only pass can install animation before the canonical sample exists.
            try {
                world = NativePhysicsWorld.create(pendingAsset);
            } catch (NativePhysicsWorld.CreationFailure failure) {
                YesSteveModel.LOGGER.warn("Could not initialize visual physics for entity {}", entityId);
            }
            pendingAsset = null;
            if (world == null)
                return;
            if (debugSelection != null) {
                try {
                    world.setDebugContactCapture(true);
                } catch (OutOfMemoryError failure) {
                    close();
                    throw failure;
                }
            }
        }
        var root = frame.root();
        double ticks = history == null ? 0 : frame.worldTicks() - history.worldTicks();
        Action action;
        if (frame.interpolating() && (history == null || history.event() != frame.event())) {
            action = Action.HOLD;
        } else if (history == null || needsReset || history.event() != frame.event()
            || history.dimension() != frame.dimension() || longJump(root.distanceSquared(history.root()))
            || ticks >= RESET_TICKS) {
            action = Action.RESET;
        } else if (frame.lod() == LodMode.REUSE_ONLY && sample != null) {
            // Reduced-rate LOD reuses the prior completed sample without crossing JNI.
            processed = frame;
            return;
        } else {
            action = ticks <= 0 ? Action.REUSE : Action.ADVANCE;
        }

        NativePhysicsWorld.Sample result;
        PhysicsDebugSnapshot captured = null;
        try {
            result = world.process(action, ticks / 20, root.x(), root.y(), root.z(), root.qx(), root.qy(), root.qz(),
                root.qw(), attributes);
            if (result.result() == NativePhysicsWorld.Result.RESET)
                result = new NativePhysicsWorld.Sample(result.result(), result.delta());
            if (debugSelection != null && debugSelection == frame.debugSelection()
                && (result.result() == NativePhysicsWorld.Result.OK
                    || result.result() == NativePhysicsWorld.Result.RESET))
                captured = world.readDebugSnapshot();
        } catch (OutOfMemoryError failure) {
            // JNI can run out of memory after mutating the solver, before returning the new sample.
            close();
            throw failure;
        }
        processed = frame;
        switch (result.result()) {
            case OK, RESET -> {
                history = frame;
                sample = result;
                debugSnapshot = captured;
                lastInvalidInput = null;
                needsReset = false;
            }
            case SKIPPED -> {
                if (action == Action.HOLD) {
                    sample = null;
                    debugSnapshot = null;
                }
            }
            case INVALID_INPUT -> {
                sample = null;
                debugSnapshot = null;
                lastInvalidInput = world.lastInvalidInput();
                needsReset = true;
                if (!reportedInvalid) {
                    reportedInvalid = true;
                    if (lastInvalidInput != null) {
                        YesSteveModel.LOGGER.warn("Invalid visual physics input for entity {}: {}", entityId,
                            lastInvalidInput.describe());
                    } else {
                        YesSteveModel.LOGGER.warn("Invalid visual physics input for entity {}", entityId);
                    }
                }
            }
            case SOLVER_FAULT -> {
                YesSteveModel.LOGGER.warn("Visual physics solver failed for entity {}", entityId);
                close();
            }
        }
    }

    @Nullable
    NativePhysicsWorld.Sample sample(ResourceKey<Level> dimension, @Nullable Discontinuity event) {
        return sample != null && history.dimension() == dimension && history.event() == event ? sample : null;
    }

    @Nullable
    PhysicsRenderRoot renderRoot(long frame, ResourceKey<Level> dimension, @Nullable Discontinuity event) {
        var captured = processedFrame(frame, dimension, event);
        return captured != null && sample(dimension, event) != null ? captured.root() : null;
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
        var retired = world;
        pendingAsset = null;
        world = null;
        sample = null;
        debugSelection = null;
        debugSnapshot = null;
        lastInvalidInput = null;
        if (retired != null)
            retired.close();
    }
}
