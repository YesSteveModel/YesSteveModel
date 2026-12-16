package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.entity.PlayerPhysicsSession.Frame;
import com.elfmcys.ysm.client.physics.debug.PhysicsObservation;
import com.elfmcys.ysm.client.physics.debug.PhysicsObservation.Failure;
import com.elfmcys.ysm.client.physics.debug.PhysicsObservation.Reason;
import com.elfmcys.ysm.geckolib3.core.controller.PlaybackCapture;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.Action;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.Quat;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot.Vec3;
import java.util.UUID;
import org.jetbrains.annotations.Nullable;

/**
 * One installed owner's side of a [world observation](docs/architecture/rendering/overview.md#穿戴物理调试叠加). The same
 * exclusive window as the solver protects the pending result. Only handoff sees the consumer.
 */
final class PhysicsCapture {
    final UUID id;
    private final long firstFrame;
    private final long start = System.nanoTime();
    private final int bones;
    private final int slots;
    private long frame;
    private boolean tick;
    private boolean continuous;
    private @Nullable PlaybackCapture playback;
    private @Nullable Object identity;
    private @Nullable PhysicsObservation.Result result;

    PhysicsCapture(UUID id, long firstFrame, PhysicsObservation.Header header) {
        this.id = id;
        this.firstFrame = firstFrame;
        bones = header.bones().size();
        slots = header.slots().size();
    }

    void begin(long frame, boolean tick) {
        this.frame = frame;
        this.tick = tick;
    }

    PlaybackCapture startPlayback() {
        return playback = new PlaybackCapture();
    }

    void failure(Reason reason, @Nullable NativePhysicsWorld.InvalidInputDiagnostic diagnostic) {
        result = new Failure(reason, diagnostic);
    }

    void success(Object identity, Frame frame, @Nullable Frame previous, double dt, float[] attributes,
        NativePhysicsWorld.Sample sample, @Nullable PhysicsDebugSnapshot snapshot) {
        // A new identity without a complete result ends the recording only if it is still current at handoff.
        this.identity = identity;
        var delta = sample.delta();
        if (snapshot == null || !snapshot.hasGravityFactors() || delta == null || delta.size() != slots
            || attributes.length != bones * AnimatedGeoModel.BONE_ATTRIBUTE_COUNT || tick && playback == null)
            return;
        var root = frame.root();
        boolean reset = sample.result() == NativePhysicsWorld.Result.RESET;
        Vec3 displacement = null;
        if (!reset && continuous && previous != null) {
            var prior = previous.root();
            displacement =
                new Vec3((float)(root.x() - prior.x()), (float)(root.y() - prior.y()), (float)(root.z() - prior.z()));
        }
        result = new PhysicsObservation.Sample(reset ? Action.RESET : Action.ADVANCE, reset ? 0 : dt,
            new Quat(root.qx(), root.qy(), root.qz(), root.qw()), displacement,
            playback == null ? null : playback.samples(), new PhysicsObservation.Pose(attributes),
            new PhysicsObservation.Delta(delta), snapshot);
    }

    /** Consume even a cancelled pass. Events survive releaseWorld, successful steps require the exact live sample. */
    boolean handoff(@Nullable Object current, PhysicsObservation.Receiver receiver) {
        var completed = result;
        var sample = identity;
        result = null;
        identity = null;
        playback = null;
        if (sample != null) {
            continuous = sample == current;
            if (!continuous)
                return true;
            if (completed == null) {
                receiver.ended(id, PhysicsObservation.End.INCOMPLETE);
                return false;
            }
        } else if (completed == null) {
            return true;
        } else {
            continuous = false;
        }
        return receiver.accept(
            new PhysicsObservation.Update(id, frame - firstFrame, (System.nanoTime() - start) * 1e-9, completed))
            && !(completed instanceof Failure failure && failure.terminal());
    }
}
