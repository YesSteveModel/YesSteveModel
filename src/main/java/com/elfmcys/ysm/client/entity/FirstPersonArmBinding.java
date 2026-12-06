package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.capability.PlayerAnimatableCapability;
import com.elfmcys.ysm.client.animation.FrameEffects;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.service.ClientModelService;
import com.elfmcys.ysm.model.session.client.ClientCatalogSnapshot;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import org.jetbrains.annotations.Nullable;

/** Owns the local arm installation between main-thread body handoffs and hand draws. */
public final class FirstPersonArmBinding {
    private CustomFirstPersonArmEntity armEntity;
    private LocalPlayer observedPlayer;
    private Object attemptedBodyInstallation;
    private ClientCatalogSnapshot attemptedCatalog;
    private boolean awaitingReady;

    /** Reconciles the independent arm use after the body has returned private state to the main thread. */
    public void align(LocalPlayer player, PlayerAnimatableCapability body) {
        if (!canPresent(player, body)) {
            release();
            return;
        }
        if (body.hasPendingUpdate())
            return;
        if (armEntity != null && armEntity.isPairedWith(body))
            return;
        if (armEntity != null || observedPlayer != player)
            release();

        var request = body.installedResourceRequest();
        var content = body.installedResourceContent();
        var service = ClientModelService.current().orElse(null);
        if (request == null || request.purpose() != ModelResourcePurpose.FULL || content == null || service == null
            || !body.canEvaluate())
            return;
        var catalog = service.catalog();
        var bodyInstallation = body.projectionIdentity();
        if (attemptedBodyInstallation == bodyInstallation && attemptedCatalog == catalog
            && (!awaitingReady || !service.hasReadyForEntity(request)))
            return;
        observedPlayer = player;
        attemptedBodyInstallation = bodyInstallation;
        attemptedCatalog = catalog;
        awaitingReady = false;

        var published = catalog.catalog().binding(request.modelId()).orElse(null);
        if (published == null || !catalog.permitsRuntimeContent(request.modelId())
            || !published.content().representation().identity().equals(content.representation().identity()))
            return;

        var bodyTarget = body.getModelRenderTarget();
        var lease = service.findReadyForEntity(request).orElse(null);
        if (lease == null) {
            awaitingReady = true;
            return;
        }
        CustomFirstPersonArmEntity candidate = null;
        try {
            if (!(lease.poll() instanceof AcquireResult.Ready ready)
                || ready.target() != bodyTarget && (ready.target().stateIdentity() == null
                    || !ready.target().stateIdentity().hasSameInputs(bodyTarget.stateIdentity())))
                return;
            candidate = new CustomFirstPersonArmEntity(player, body, bodyInstallation);
            if (candidate.installBodyResource(request, lease))
                armEntity = candidate;
        } finally {
            if (candidate == null)
                FrameEffects.publish(lease::close);
            else if (candidate != armEntity)
                candidate.retire();
        }
    }

    public @Nullable CustomFirstPersonArmEntity pairedArm(LocalPlayer player, PlayerAnimatableCapability body) {
        var owner = armEntity;
        return owner != null && canPresent(player, body) && owner.isPairedWith(body) ? owner : null;
    }

    private static boolean canPresent(LocalPlayer player, PlayerAnimatableCapability cap) {
        return YesSteveModel.isAvailable() && !ClientConfig.DISABLE_SELF_MODEL.get()
            && !ClientConfig.DISABLE_SELF_HANDS.get() && player != null && player == Minecraft.getInstance().player
            && cap.isPresentationAllowed();
    }

    public void release() {
        var previous = armEntity;
        armEntity = null;
        observedPlayer = null;
        attemptedBodyInstallation = null;
        attemptedCatalog = null;
        awaitingReady = false;
        if (previous != null)
            previous.retire();
    }

    public void releaseForPlayer(LocalPlayer player) {
        if (observedPlayer == player)
            release();
    }
}
