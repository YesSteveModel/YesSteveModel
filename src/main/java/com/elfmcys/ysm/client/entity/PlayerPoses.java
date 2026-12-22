package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime.Evaluation;
import com.elfmcys.ysm.client.physics.debug.PhysicsObservation.Reason;
import com.elfmcys.ysm.geckolib3.geo.GeoRenderData;
import com.elfmcys.ysm.geckolib3.geo.PhysicsRenderRoot;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.Action;
import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.natives.render.NativePhysicsBinding;
import com.elfmcys.ysm.natives.render.NativePhysicsTemplate;
import java.util.EnumMap;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import static com.elfmcys.ysm.util.CleanupFailures.attemptCleanup;
import static com.elfmcys.ysm.util.CleanupFailures.throwCleanupFailure;

/**
 * One installation lends its working bones and parameter buffer to one source at a time. Each source owns its published
 * geometry and optional physics history. Only the geometry is retired by a compatible texture change.
 */
final class PlayerPoses implements AutoCloseable {
    record Request(PlayerPoseSource source, long id, float partialTick, @Nullable PlayerPhysicsSession.Frame physics) {
        boolean carriesWorldUpdate(RenderContext pass) {
            return source == PlayerPoseSource.WORLD && (pass.isWorldBody() || sharedShadow(pass));
        }

        static boolean sharedShadow(RenderContext pass) {
            return pass.irisShadow() && !pass.offScreen() && !pass.firstPersonMod() && !pass.inventory()
                && !pass.paperDoll();
        }

        Request withRoot(PhysicsRenderRoot root) {
            return new Request(source, id, partialTick,
                new PlayerPhysicsSession.Frame(id, physics.dimension(), physics.worldTicks(), physics.event(),
                    physics.interpolating(), root, physics.bodyYaw(), physics.headYaw(), physics.seated(),
                    physics.debugSelection(), physics.lod(), physics.epoch()));
        }
    }

    private final EnumMap<PlayerPoseSource, Slot> slots = new EnumMap<>(PlayerPoseSource.class);
    private final @Nullable Configuration physics;
    final Slot world;
    @Nullable
    PhysicsCapture capture;
    private @Nullable Slot working;

    PlayerPoses(@Nullable ModelRenderTarget.Physics prepared) {
        physics = prepared == null ? null : new Configuration(prepared);
        world = slot(PlayerPoseSource.WORLD);
    }

    /** All four histories, including ones first requested after a rejection, consult this one installation decision. */
    static final class Configuration implements AutoCloseable {
        final ModelRenderTarget.Physics prepared;
        final @Nullable float[] parameters;
        // A template is pending, an asset is usable and null permanently disables this installation.
        @Nullable
        NativePhysicsBinding current;

        Configuration(ModelRenderTarget.Physics prepared) {
            this.prepared = prepared;
            current = prepared.binding();
            parameters = prepared.sample() == null ? null : prepared.sample().newSample();
        }

        @Override
        public void close() {
            var retired = current;
            current = null;
            if (retired != null && retired != prepared.binding())
                retired.close();
        }
    }

    Slot slot(PlayerPoseSource source) {
        var slot = slots.get(source);
        if (slot == null) {
            slot = new Slot(source, physics);
            slots.put(source, slot);
        }
        return slot;
    }

    void discardWorkingPose() {
        working = null;
    }

    Step begin(Request request, boolean pending, boolean initial) {
        var slot = slot(request.source());
        boolean main = slot == world;
        boolean tick = pending && (main || initial);
        if (capture != null)
            capture.begin(request.id(), tick);
        boolean landing = slot.physics != null && slot.physics.needsDiscontinuitySample(request.physics());
        // Observations and landing-only resamples must leave the same frame available for the first real tick.
        var action = slot.physics == null ? null : slot.physics.decide(request.physics(),
            tick || landing || !main && !(physics.current instanceof NativePhysicsTemplate));
        var step = new Step(slot, tick, tick || !main || landing || slot != working, action);
        working = null;
        return step;
    }

    /** A failed or cancelled round simply drops this decision. Nothing here outlives the owner's call. */
    final class Step {
        final Slot slot;
        final boolean tick;
        final boolean evaluate;
        private final @Nullable Action action;
        private @Nullable float[] initial;
        private boolean valid = true;

        private Step(Slot slot, boolean tick, boolean evaluate, @Nullable Action action) {
            this.slot = slot;
            this.tick = tick;
            this.evaluate = evaluate;
            this.action = action;
        }

        void capturePlayback(Evaluation evaluation) {
            if (capture != null && slot == world && (action == Action.RESET || action == Action.ADVANCE))
                evaluation.capturePlayback(capture.startPlayback());
        }

        void sample(Evaluation evaluation) {
            if (action != Action.RESET && action != Action.ADVANCE)
                return;
            if (physics.current instanceof NativePhysicsTemplate) {
                var plan = physics.prepared.initial();
                initial = plan.newSample();
                if (!plan.evaluate(evaluation, initial)) {
                    // A definite parameter error survives cancellation of the enclosing animation round.
                    physics.current = null;
                    if (capture != null)
                        capture.failure(Reason.INITIAL_VALUES, null);
                    return;
                }
            }
            var plan = physics.prepared.sample();
            valid = plan == null || plan.evaluate(evaluation, physics.parameters);
        }

        void complete(Request request, float[] attributes, int entityId) {
            working = slot;
            if (action == null || physics.current == null)
                return;
            // Even a rejected first dynamic batch has consumed its script effects and cannot undo legal initial values.
            if (initial != null) {
                try {
                    physics.current = ((NativePhysicsTemplate)physics.current).resolve(initial);
                } catch (NativePhysicsTemplate.ConfigurationFailure failure) {
                    physics.current = null;
                    if (capture != null)
                        capture.failure(Reason.CONFIGURATION, null);
                    return;
                }
            }
            slot.physics.complete(request.physics(), action, attributes, entityId,
                action == Action.RESET || action == Action.ADVANCE ? physics.parameters : null, valid,
                slot == world ? capture : null);
        }
    }

    void suspend() {
        if (physics != null)
            for (var slot : slots.values())
                slot.physics.suspend();
    }

    void clearOutputs() {
        Throwable failure = null;
        for (var slot : slots.values())
            failure = attemptCleanup(failure, slot::clear);
        throwCleanupFailure(failure);
    }

    @Override
    public void close() {
        capture = null;
        var failure = attemptCleanup(null, this::clearOutputs);
        for (var slot : slots.values())
            if (slot.physics != null)
                failure = attemptCleanup(failure, slot.physics::close);
        if (physics != null)
            failure = attemptCleanup(failure, physics::close);
        throwCleanupFailure(failure);
    }

    static final class Slot {
        final PlayerPoseSource source;
        final @Nullable PlayerPhysicsSession physics;
        @Nullable
        GeoRenderData output;
        private long revision;
        private long frame;
        private @Nullable PlayerPhysicsSession.Frame input;

        private Slot(PlayerPoseSource source, @Nullable Configuration configuration) {
            this.source = source;
            physics = configuration == null ? null : new PlayerPhysicsSession(configuration);
        }

        void clear() {
            var old = output;
            output = null;
            input = null;
            if (old != null)
                old.modelState.close();
        }

        /** Revoke stale views before reusing native storage, even if locator publication subsequently fails. */
        @Nullable
        GeoRenderData extract(Request request, AnimatedGeoModel model, @Nullable short[] starBones) {
            revision++;
            if (output == null)
                output = new GeoRenderData();
            output.installation = null;
            input = request.physics();
            frame = request.id();
            var sample = physics == null ? null : physics.sample(input.dimension(), input.event(), input.epoch());
            if (!output.modelState.extract(model, sample == null ? null : sample.delta(), starBones))
                return null;
            output.physicsSample =
                sample == null ? null : physics.sampleIdentity(input.dimension(), input.event(), input.epoch());
            output.physicsRoot =
                sample == null ? null : physics.renderRoot(frame, input.dimension(), input.event(), input.epoch());
            return output;
        }

        boolean reusable(Request request) {
            if (source == PlayerPoseSource.INVENTORY || output == null || output.installation == null
                || !output.modelState.isValid() || frame != request.id())
                return false;
            var next = request.physics();
            return physics == null || (next.enabled() || output.physicsSample == null)
                && current(next.dimension(), next.event(), next.epoch()) && !physics.needsDiscontinuitySample(next);
        }

        boolean current(ResourceLocation dimension, @Nullable PlayerPhysicsSession.Discontinuity event,
            @Nullable Object epoch) {
            return physics == null || input.dimension().equals(dimension) && input.event() == event
                && output.physicsSample == physics.sampleIdentity(dimension, event, epoch);
        }

        GeoRenderData draw(RenderContext pass) {
            return new Draw(this, pass);
        }
    }

    static final class Draw extends GeoRenderData {
        final Slot slot;
        private final long revision;

        private Draw(Slot slot, RenderContext pass) {
            super(slot.output, pass);
            this.slot = slot;
            revision = slot.revision;
        }

        boolean current(long frame, ResourceLocation dimension, @Nullable PlayerPhysicsSession.Discontinuity event,
            @Nullable Object epoch) {
            return slot.frame == frame && slot.revision == revision && slot.output != null
                && slot.output.modelState == modelState && slot.current(dimension, event, epoch);
        }
    }
}
