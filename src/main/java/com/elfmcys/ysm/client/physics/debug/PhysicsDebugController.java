package com.elfmcys.ysm.client.physics.debug;

import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.geckolib3.geo.GeoRenderData;
import com.elfmcys.ysm.natives.render.NativePhysicsWorld.InvalidInputDiagnostic;
import com.elfmcys.ysm.natives.render.PhysicsDebugSnapshot;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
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

    private static final Selection ALL = new Selection(Kind.ALL, -1, -1);
    private static @Nullable Target active;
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
        if (target() == owner)
            return true;
        disable();
        var token = new Object();
        var definition = owner.startPhysicsDebug(token);
        if (definition == null)
            return false;
        active = new Target(owner, token, definition);
        return true;
    }

    public static void disable() {
        var previous = active;
        clearSelection();
        if (previous != null)
            previous.owner().stopPhysicsDebug(previous.token());
    }

    public static void retire(AnimatableEntity<?> owner) {
        if (target() == owner)
            clearSelection();
    }

    private static void clearSelection() {
        active = null;
        selection = ALL;
        layer = Layer.ALL;
        resetPage();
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
        var snapshot = owner.readPhysicsDebugSnapshot(target.token(), draw);
        return snapshot == null ? null : view(target, snapshot, owner.lastPhysicsInvalidInput(target.token()));
    }

    public static @Nullable View hudView() {
        var target = active;
        if (target == null || !target.owner().canObservePhysicsDebug(target.token()))
            return null;
        return view(target, target.owner().readPhysicsDebugSnapshot(target.token(), null),
            target.owner().lastPhysicsInvalidInput(target.token()));
    }

    private static View view(Target target, @Nullable PhysicsDebugSnapshot snapshot,
        @Nullable InvalidInputDiagnostic lastInvalidInput) {
        return new View(target.definition(), snapshot, layer, selection, page, lastInvalidInput);
    }
}
