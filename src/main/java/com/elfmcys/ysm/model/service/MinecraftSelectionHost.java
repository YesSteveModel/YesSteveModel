package com.elfmcys.ysm.model.service;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.capability.AuthModelsCapabilityProvider;
import com.elfmcys.ysm.capability.PlayerAnimatableCapability;
import com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider;
import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.client.gui.overlay.DebugAnimationScreen;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.domain.RenderTargetIds;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.selection.ClientSelectionOwner;
import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.session.client.state.ActivationSnapshot;
import com.elfmcys.ysm.model.storage.PlayerPreferences;
import com.elfmcys.ysm.network.forge.ClientNetworkIngress;
import com.elfmcys.ysm.network.protocol.NegotiatedSessionPolicy;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;

final class MinecraftSelectionHost implements ClientSelectionOwner.Host {
    private final ClientModelService models;
    private final ClientModelSession session;
    private final Predicate<Connection> sameConnection;

    MinecraftSelectionHost(ClientModelService models, ClientModelSession session,
        Predicate<Connection> sameConnection) {
        this.models = models;
        this.session = session;
        this.sameConnection = sameConnection;
    }

    public Object authority() {
        if (session.state() == ClientModelSession.State.CLOSED)
            return null;
        return local() || session.businessActive() ? session : null;
    }

    public NegotiatedSessionPolicy businessPolicy() {
        return session.businessPolicy();
    }

    public boolean canSwitchModel() {
        return session.canSwitchModel();
    }

    public boolean local() {
        return session.state() == ClientModelSession.State.LOCAL;
    }

    public CatalogSnapshot localCatalog() {
        return models.catalog().catalog();
    }

    public UUID account() {
        var player = localPlayer();
        return player == null ? null : player.getUUID();
    }

    public PlayerAnimatableCapability player() {
        var player = localPlayer();
        return player == null || !player.isAddedToWorld() ? null
            : player.getCapability(PlayerAnimatableCapabilityProvider.CAP).orElse(null);
    }

    @Override
    public long playerInstanceId() {
        var player = localPlayer();
        return player == null ? 0 : ClientNetworkIngress.playerInstanceId(player);
    }

    TraceContext trace() {
        var player = player();
        return player == null ? ClientTrace.context() : player.traceContext();
    }

    private LocalPlayer localPlayer() {
        var minecraft = Minecraft.getInstance();
        var player = minecraft == null ? null : minecraft.player;
        return player != null && minecraft.level != null && player.connection != null
            && sameConnection.test(player.connection.getConnection()) ? player : null;
    }

    public Object member(SelectionTarget target) {
        if (target.identity().isIntrinsicDefault())
            return PublishedModelId.INTRINSIC_DEFAULT;
        if (local()) {
            var entry = models.catalog().find(target.modelId()).orElse(null);
            if (entry == null)
                return null;
            if (entry.authorizationRequired()) {
                var player = localPlayer();
                if (player == null || !player.getCapability(AuthModelsCapabilityProvider.AUTH_MODELS_CAP)
                    .map(auth -> auth.containModel(target.modelId())).orElse(false))
                    return null;
            }
            return models.catalogProjection().member(target.modelId());
        }
        var publication = session.remoteSnapshot().orElse(null);
        var entry = publication == null ? null : publication.entries().get(target.modelId());
        if (entry == null || entry.access() == CatalogAccess.AUTHORIZED && !session.grants().contains(target.modelId()))
            return null;
        return models.catalogProjection().member(target.modelId());
    }

    @Override
    public String directiveDenial(SelectionTarget target) {
        if (target.identity().isIntrinsicDefault())
            return null;
        if (session.state() == ClientModelSession.State.INTRINSIC_DEFAULT_ONLY)
            return "Current session only permits the intrinsic model";
        var activation = session.activationSnapshot().orElse(null);
        var state = activation == null ? null : activation.entries().get(target.modelId());
        if (state == null)
            return null;
        var entry = state.publication();
        if (!entry.runtimeContentAllowed()
            || entry.access() == CatalogAccess.AUTHORIZED && !session.grants().contains(target.modelId()))
            return "Current publication denies use of the assigned model";
        return state instanceof ActivationSnapshot.Failed failed ? failed.failure().message() : null;
    }

    public List<String> fields(SelectionTarget target) {
        if (target.identity().isIntrinsicDefault())
            return models.defaultAnimations().defaultSelfPlayerMain();
        var entry = models.catalog().find(target.modelId()).orElse(null);
        if (entry == null) {
            var state =
                session.activationSnapshot().map(snapshot -> snapshot.entries().get(target.modelId())).orElse(null);
            if (state instanceof ActivationSnapshot.Failed failed)
                throw new IllegalStateException(failed.failure().message());
            return null;
        }
        var descriptor = entry.displayRepresentation().view().getRenderTarget(RenderTargetIds.PLAYER);
        if (descriptor == null
            || !target.texture().isEmpty() && !descriptor.getTextureNames().contains(target.texture()))
            throw new IllegalArgumentException("Selected player target or texture is missing");
        return models.defaultAnimations().effectiveMain(target.identity(), descriptor);
    }

    public boolean fullReady(SelectionTarget target) {
        var request = models.resourceRequest(target.identity(), RenderTargetIds.PLAYER, target.texture(),
            ModelResourcePurpose.FULL, AbstractClientPlayer.class);
        return models.hasExactReady(request);
    }

    @Override
    public boolean localContent(SelectionTarget target) {
        var record = models.catalog().catalog().byModelId().get(target.modelId());
        return record != null && record.binding().content() instanceof ManagedContainer;
    }

    public PlayerPreferences.LocalSelection localFallback() {
        var target = models.defaultRenderTarget();
        return new PlayerPreferences.LocalSelection(PublishedModelId.model(target.modelHash()),
            target.info().getSettings().defaultTexture().orElse(""));
    }

    public void failure(SelectionTarget target, ClientSelectionOwner.FailureStage stage, Throwable cause) {
        if (stage == ClientSelectionOwner.FailureStage.PREPARATION)
            trace().error(TraceCategory.RESOURCE, "Model selection failed for " + models.describeSelection(target),
                cause);
        else if (stage != ClientSelectionOwner.FailureStage.INSTALLATION)
            YesSteveModel.LOGGER.warn("Model selection failed for {} during {}", models.describeSelection(target),
                stage, cause);
        message("message.yes_steve_model.selection.failure." + stage.name().toLowerCase(Locale.ROOT));
    }

    @Override
    public String describeSelection(SelectionTarget target) {
        return models.describeSelection(target);
    }

    @Override
    public void roamingOverflow(SelectionTarget target, int total, int synchronizedCount) {
        YesSteveModel.LOGGER.warn(
            "Model {} [{}] has {} roaming fields. Only the first {} can sync. The remaining {} stay local.",
            models.describeSelection(target), target.identity(), total, synchronizedCount, total - synchronizedCount);
    }

    public void readFailure(Throwable failure) {
        YesSteveModel.LOGGER.debug("Player preference read failed", failure);
        if (DebugAnimationScreen.isEnabled())
            message("message.yes_steve_model.preferences.failure");
    }

    public void writeFailure(Throwable failure) {
        YesSteveModel.LOGGER.warn("Player preference operation failed", failure);
        message("message.yes_steve_model.preferences.failure");
    }

    public void clearCompleted(boolean saved) {
        message(saved ? "message.yes_steve_model.preferences.clear.saved"
            : "message.yes_steve_model.preferences.clear.failed");
    }

    private void message(String key) {
        var player = localPlayer();
        if (player != null)
            player.sendSystemMessage(Component.translatable(key));
    }
}
