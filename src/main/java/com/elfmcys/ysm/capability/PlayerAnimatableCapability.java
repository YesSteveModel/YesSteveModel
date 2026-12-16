package com.elfmcys.ysm.capability;

import com.elfmcys.ysm.client.animation.AnimationParallelTicker;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.client.compat.FirstPersonCompat;
import com.elfmcys.ysm.client.compat.bettercombat.BetterCombatCompat;
import com.elfmcys.ysm.client.entity.CustomPlayerEntity;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.elfmcys.ysm.mixin.client.LivingEntityAccessor;
import it.unimi.dsi.fastutil.ints.Int2FloatMap;
import it.unimi.dsi.fastutil.ints.Int2FloatOpenHashMap;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import java.util.function.Supplier;

@OnlyIn(Dist.CLIENT)
public final class PlayerAnimatableCapability extends CustomPlayerEntity
    implements com.elfmcys.ysm.model.selection.ClientSelectionOwner.Player {
    private final ClientRoamingSession roamingSession;
    private @Nullable TraceContext stateOrigin;
    private @Nullable TraceContext stateTrace;

    public PlayerAnimatableCapability(Player player) {
        super(player, player instanceof LocalPlayer, true);
        roamingSession = new ClientRoamingSession(player, player instanceof LocalPlayer, this::selectionOperation);
    }

    @Override
    public void forceWorldIntrinsic() {
        world.forceWorldIntrinsic();
    }

    public void joined() {
        world.join();
    }

    public void physicsLocalTeleport() {
        world.acceptPhysicsDiscontinuity(null);
    }

    public @Nullable Vec3 physicsDiscontinuityTarget(double x, double y, double z) {
        return world.physicsDiscontinuityTarget(x, y, z, (LivingEntityAccessor)getEntity());
    }

    public void physicsRemoteTargetAccepted(Vec3 target) {
        world.acceptPhysicsDiscontinuity(target);
    }

    @Override
    public int entityId() {
        return getEntity().getId();
    }

    @Override
    protected boolean worldSubjectSamplePublisher(Player subject) {
        return true;
    }

    @Override
    protected PlayerStateTracker createStateTracker(Player entity) {
        return new PlayerStateTracker(entity, entity instanceof LocalPlayer);
    }

    public PlayerStateTracker getStateTracker() {
        return (PlayerStateTracker)super.getStateTracker();
    }

    @Override
    protected Runnable prepareRoleInstallation(ModelRenderTarget target,
        com.elfmcys.ysm.expression.aot.EntityExpressionRuntime.PreparedInstallation prepared) {
        return preparePlayerRole(target, prepared, roamingSession.captureLocalBaseline(target.publishedId()));
    }

    @Override
    protected RoleInstallation captureWorldRole(ResourceRequest request) {
        var baseline = roamingSession.captureLocalBaseline(request.modelId());
        return (target, prepared) -> preparePlayerRole(target, prepared, baseline);
    }

    private Runnable preparePlayerRole(ModelRenderTarget target, EntityExpressionRuntime.PreparedInstallation prepared,
        @Nullable ClientRoamingSession.LocalBaseline baseline) {
        var player = super.prepareRoleInstallation(target, prepared);
        var roaming = roamingSession.prepare(target.modelHash(), prepared, target.publishedId(),
            isLocalPlayer() ? traceContext() : null, baseline);
        return () -> {
            player.run();
            roaming.run();
            var selected = roamingSession.remoteSelection();
            if (selected != null && roamingSession.remoteOperation() == selectionOperation()
                && selected.model().equals(target.publishedId()))
                setRemoteAnimation(selected, roamingSession.remoteTrace(), "applied-on-install");
        };
    }

    @Override
    protected void onModelEnded() {
        super.onModelEnded();
        if (roamingSession != null && !hasInstalledModel())
            roamingSession.modelReset();
    }

    @Override
    protected void codeAnimation(AnimationEvent<? extends AnimatableEntity<Player>> animationEvent, boolean update) {
        super.codeAnimation(animationEvent, update);

        // 更新第一人称相机偏移与头部隐藏
        AnimatedGeoModel model = getLoadedGeoModel();
        if (model != null && isLocalPlayer()) {
            var ctx = animationEvent.getRenderContext();
            if (ctx.firstPersonMod()) {
                if (model.getFirstPersonAllHead() != null) {
                    model.getFirstPersonAllHead().setHidden(true);
                }
                if (model.getFirstPersonViewLocator() != null) {
                    FirstPersonCompat.setHeadPos(model.getFirstPersonViewLocator().getPivot().y * getHeightScale());
                } else if (update) {
                    var head = model.getFirstPersonHead();
                    if (head != null) {
                        FirstPersonCompat.setHeadPos(head.getPivotY() * getHeightScale());
                    }
                }
            }
        }
    }

    @Override
    protected void recoverLastCodedAnimation() {
        super.recoverLastCodedAnimation();

        AnimatedGeoModel model = getLoadedGeoModel();
        if (model != null && isLocalPlayer()) {
            if ((FirstPersonCompat.isInstalled() || BetterCombatCompat.isInstalled())
                && model.getFirstPersonAllHead() != null) {
                model.getFirstPersonAllHead().setHidden(false);
            }
        }
    }

    void applyRemoteAnimation(CommittedSelection selected, @Nullable TraceContext trace) {
        waitForAsyncUpdate();
        if (installedForSelection(roamingSession.remoteOperation()))
            setRemoteAnimation(selected, trace, "applied-to-installed");
    }

    private void setRemoteAnimation(CommittedSelection selected, @Nullable TraceContext trace, String result) {
        var animation = selected.animation();
        extraAnimationName = animation.isEmpty() ? "idle" : animation;
        isPlayingExtraAnimation = !animation.isEmpty();
        isExtraAnimationDirty = true;
        PlayerStateTrace.wheel(trace, entityId(), selected, result);
    }

    public CommittedSelection remoteSelection() {
        return roamingSession.remoteSelection();
    }

    public Object remoteSelectionOperation() {
        return roamingSession.remoteOperation();
    }

    @Nullable
    TraceContext stateTrace(@Nullable TraceContext incoming) {
        if (incoming == null)
            return null;
        if (stateOrigin != incoming) {
            stateOrigin = incoming;
            stateTrace = incoming.withSubject(traceSubject(), incoming.isGui());
        }
        return stateTrace;
    }

    void acceptRemoteSelection(CommittedSelection selected, Object operation, RemoteSyncBudget budget,
        @Nullable TraceContext trace) {
        var hash = selected.model() instanceof PublishedModelId.Model model ? model.hash() : null;
        updateModelSelection(hash, selected.texture(), operation);
        roamingSession.acceptSelection(getExpressionRuntime(), selected, operation, budget, trace);
        // A newly published installation applies the wheel state in preparePlayerRole.
        boolean updateInstalledAnimation = installedForSelection(operation);
        PlayerStateTrace.wheel(trace, entityId(), selected, "accepted");
        finishModelSelection();
        prepareStateInputs();
        if (updateInstalledAnimation)
            applyRemoteAnimation(selected, trace);
    }

    public void updateRemoteRoamingVars(com.elfmcys.ysm.network.protocol.RoamingValues values) {
        waitForAsyncUpdate();
        roamingSession.updateRemote(getExpressionRuntime(), values);
        prepareStateInputs();
    }

    public void acceptRemoteSync(com.elfmcys.ysm.expression.host.EventArguments arguments) {
        waitForAsyncUpdate();
        roamingSession.acceptSync(getExpressionRuntime(), arguments, this::dispatchRemoteSync);
    }

    private void dispatchRemoteSync(com.elfmcys.ysm.expression.host.EventArguments arguments) {
        dispatchSync(arguments, roamingSession.remoteTrace());
    }

    boolean ownsRemoteSelection(RemoteSyncBudget budget) {
        return roamingSession.ownsRemoteSelection(budget);
    }

    void clearRemoteSelection(RemoteSyncBudget budget) {
        if (!ownsRemoteSelection(budget))
            return;
        try {
            waitForAsyncUpdate();
        } finally {
            if (ownsRemoteSelection(budget))
                roamingSession.clearRemote();
        }
    }

    @Override
    protected void onEntityRetired() {
        roamingSession.clearRemote();
    }

    @Override
    protected void prepareStateInputs() {
        roamingSession.drain(getExpressionRuntime(), this::dispatchRemoteSync);
    }

    @Override
    protected boolean hasDeferredStateInputs() {
        return roamingSession.hasDeferredInputs();
    }

    @Override
    protected com.elfmcys.ysm.expression.aot.EntityExpressionRuntime.ProjectionSink prepareLocalProjection() {
        return roamingSession.prepareLocalProjection();
    }

    @Override
    protected Supplier<EntityExpressionRuntime.ProjectionSink> captureWorldProjection() {
        var destination = AnimationParallelTicker.vehicleProjection(getEntity());
        return () -> roamingSession.prepareLocalProjection(destination);
    }

    public RoamingSnapshot roamingSnapshot(com.elfmcys.ysm.model.domain.PublishedModelId authoritativeModelKey) {
        waitForAsyncUpdate();
        return roamingSession.snapshot(getExpressionRuntime(), authoritativeModelKey);
    }

    /** The roaming namespace of the applied model, or null before one is loaded. */
    public ModelId localRoamingKey() {
        return roamingSession.currentRoamingKey();
    }

    public record RoamingSnapshot(com.elfmcys.ysm.model.domain.PublishedModelId modelKey,
        dev.semaweave.RoamingPayload values,
        com.elfmcys.ysm.expression.aot.EntityExpressionRuntime.Installation installation, Object operation,
        boolean available) {
        public static RoamingSnapshot unavailable(com.elfmcys.ysm.model.domain.PublishedModelId key) {
            return new RoamingSnapshot(key, new dev.semaweave.RoamingPayload(new short[0], new float[0]), null, null,
                false);
        }
    }

}
