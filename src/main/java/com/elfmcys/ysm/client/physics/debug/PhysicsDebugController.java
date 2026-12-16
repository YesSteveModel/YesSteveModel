package com.elfmcys.ysm.client.physics.debug;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.animation.FrameEffects;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.client.physics.debug.PhysicsObservation.End;
import com.elfmcys.ysm.client.physics.debug.PhysicsObservation.Receiver;
import com.elfmcys.ysm.geckolib3.geo.GeoRenderData;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.InvalidInputDiagnostic;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.Connection;
import net.minecraft.util.Mth;
import org.jetbrains.annotations.Nullable;

/** Main-thread selection. The owner's execution window controls the listener and publishes detached samples. */
public final class PhysicsDebugController {
    public enum Kind {
        ALL, NODE, PAIR, CONSTRAINT
    }

    public enum Layer {
        ALL, BODIES, JOINTS, LIMITS, CONTACTS
    }

    public record Selection(Kind kind, int first, int second) {
    }

    public record View(PhysicsModelProto definition, @Nullable PhysicsDebugSnapshot snapshot, Layer layer,
        Selection selection, int page, @Nullable InvalidInputDiagnostic lastInvalidInput) {
        public View(PhysicsModelProto definition, @Nullable PhysicsDebugSnapshot snapshot, Layer layer,
            Selection selection, int page) {
            this(definition, snapshot, layer, selection, page, null);
        }
    }

    private record Target(AnimatableEntity<?> owner, Object token, PhysicsModelProto definition) {
    }

    private record Observation(UUID id, ClientPacketListener connection, Receiver receiver) {
    }

    private static final Selection ALL = new Selection(Kind.ALL, -1, -1);
    private static @Nullable Target active;
    private static boolean manual;
    private static @Nullable Observation observation;
    private static Selection selection = ALL;
    private static Layer layer = Layer.ALL;
    private static int page = 1;
    private static int pageCount = 1;

    private PhysicsDebugController() {}

    public static @Nullable AnimatableEntity<?> target() {
        return active == null ? null : active.owner();
    }

    public static @Nullable Object tokenFor(AnimatableEntity<?> entity) {
        var target = active;
        return target != null && target.owner() == entity ? target.token() : null;
    }

    public static boolean enable(AnimatableEntity<?> owner) {
        if (target() != owner) {
            disable(End.TARGET_CHANGED);
            if (!select(owner))
                return false;
        }
        manual = true;
        PhysicsDebugHud.get().show();
        return true;
    }

    private static boolean select(AnimatableEntity<?> owner) {
        var token = new Object();
        var definition = owner.world == null ? null : owner.world.startPhysicsDebug(token);
        if (definition == null)
            return false;
        active = new Target(owner, token, definition);
        return true;
    }

    public static void disable() {
        disable(End.DEBUG_OFF);
    }

    private static void disable(End reason) {
        var previous = active;
        clearSelection(reason);
        if (previous != null)
            previous.owner().world.stopPhysicsDebug(previous.token());
    }

    public static void retire(AnimatableEntity<?> owner) {
        if (target() == owner)
            clearSelection(End.RETIRED);
    }

    public static void disconnected(@Nullable Connection connection) {
        // Forge may announce logout before Minecraft replaces its current listener.
        if (observation != null && observation.connection().getConnection() == connection)
            disable(End.LEFT_WORLD);
    }

    public static void replaced(AnimatableEntity<?> owner) {
        if (target() == owner)
            clearSelection(End.REPLACED);
    }

    private static void clearSelection(End reason) {
        var previous = observation;
        observation = null;
        active = null;
        manual = false;
        selection = ALL;
        layer = Layer.ALL;
        resetPage();
        PhysicsDebugHud.get().hide();
        if (previous != null) {
            try {
                previous.receiver().ended(previous.id(),
                    previous.connection() == Minecraft.getInstance().getConnection() ? reason : End.LEFT_WORLD);
            } catch (RuntimeException failure) {
                YesSteveModel.LOGGER.warn("Could not end physics observation", failure);
            }
        }
    }

    private static boolean currentPlayer(AnimatableEntity<?> owner, ClientPacketListener connection) {
        var client = Minecraft.getInstance();
        var entity = owner.getEntity();
        return client.getConnection() == connection && client.level != null && owner.isActive()
            && client.level.getEntity(entity.getId()) == entity;
    }

    /**
     * Main thread only. Rejection leaves a manual selection untouched. The caller supplies a fresh ID and can end this
     * exact observation even after a compatible texture change.
     */
    public static @Nullable PhysicsObservation.Header observe(AnimatableEntity<?> owner, UUID id, Receiver receiver) {
        var held = active;
        var connection = Minecraft.getInstance().getConnection();
        if (owner.world == null || connection == null || observation != null || held != null && held.owner() != owner)
            return null;
        // Drain even an already selected player. The old task cannot count towards the new observation.
        owner.waitForAsyncUpdate();
        if (active != held || observation != null || !currentPlayer(owner, connection))
            return null;
        if (held == null && !select(owner))
            return null;
        var target = active;
        try {
            var header = owner.world.startPhysicsObservation(target.token(), id);
            if (header != null) {
                observation = new Observation(id, connection, receiver);
                if (held == null)
                    PhysicsDebugHud.get().show();
            }
            return header;
        } finally {
            releaseTemporary(target);
        }
    }

    /** Revoke reception before waiting. Handoff may run as part of the wait itself. */
    public static void stopObserving(UUID id) {
        if (observation == null || !observation.id().equals(id))
            return;
        var target = active;
        observation = null;
        try {
            target.owner().world.stopPhysicsObservation(id);
        } finally {
            releaseTemporary(target);
        }
    }

    /** Called only after joining this owner's update, before its projections are published. */
    public static @Nullable Receiver receiverFor(AnimatableEntity<?> owner, UUID id) {
        if (target() != owner || observation == null || !observation.id().equals(id))
            return null;
        if (!currentPlayer(owner, observation.connection())) {
            clearSelection(End.LEFT_WORLD);
            return null;
        }
        return observation.receiver();
    }

    public static void finished(UUID id) {
        if (observation != null && observation.id().equals(id)) {
            observation = null;
            releaseTemporary(active);
        }
    }

    private static void releaseTemporary(Target target) {
        if (active != target || manual || observation != null)
            return;
        FrameEffects.publish(() -> {
            // A manual command or a new recording may have adopted the token while other owners were reading.
            if (active == target && !manual && observation == null) {
                clearSelection(End.DEBUG_OFF);
                target.owner().world.releasePhysicsDebug(target.token());
            }
        });
    }

    public static @Nullable PhysicsModelProto definition() {
        return active == null ? null : active.definition();
    }

    public static void setSelection(Selection value) {
        if (!selection.equals(value))
            resetPage();
        selection = value;
    }

    public static void setLayer(Layer value) {
        layer = value;
    }

    public static int pageCount() {
        return pageCount;
    }

    public static void setPage(int value) {
        page = Mth.clamp(value, 1, pageCount);
    }

    public static void stepPage(int delta) {
        setPage(page + delta);
    }

    public static void publishPageCount(int value) {
        pageCount = value;
        setPage(page);
    }

    private static void resetPage() {
        page = 1;
        pageCount = 1;
    }

    public static @Nullable View worldView(AnimatableEntity<?> owner, GeoRenderData draw) {
        var target = active;
        if (target == null || target.owner() != owner || !draw.ctx.isWorldBody())
            return null;
        var snapshot = owner.world.readPhysicsDebugSnapshot(target.token(), draw);
        return snapshot == null ? null : view(target, snapshot, owner.world.lastPhysicsInvalidInput(target.token()));
    }

    public static @Nullable View hudView() {
        var target = active;
        if (target == null || !target.owner().world.canObservePhysicsDebug(target.token()))
            return null;
        return view(target, target.owner().world.readPhysicsDebugSnapshot(target.token(), null),
            target.owner().world.lastPhysicsInvalidInput(target.token()));
    }

    private static View view(Target target, @Nullable PhysicsDebugSnapshot snapshot,
        @Nullable InvalidInputDiagnostic lastInvalidInput) {
        return new View(target.definition(), snapshot, layer, selection, page, lastInvalidInput);
    }
}
