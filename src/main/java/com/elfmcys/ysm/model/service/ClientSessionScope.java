package com.elfmcys.ysm.model.service;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.capability.ClientPlayerStateOwner;
import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator;
import com.elfmcys.ysm.client.demand.ClientDemandResources;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.resource.client.preview.PreviewRepairBatch;
import com.elfmcys.ysm.model.selection.ClientSelectionOwner;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.session.client.RemoteCatalogActivation;
import com.elfmcys.ysm.model.session.client.RemoteCatalogPublication;
import com.elfmcys.ysm.model.session.client.RemoteRuntimePermissions;
import com.elfmcys.ysm.model.storage.ModelStorageInfra;
import com.elfmcys.ysm.network.forge.ClientConnectionProtocol;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import org.jetbrains.annotations.Nullable;

/** World- and connection-owned work. All domain operations run on the client owner thread. */
final class ClientSessionScope implements AutoCloseable, ClientConnectionProtocol.Events {
    private final ClientModelService models;
    private final ClientModelSession session;
    private final ClientConnectionProtocol protocol;
    private final Map<String, Hash256> expectedAnimations;
    private final ClientDemandCoordinator demands;
    private final ClientSelectionOwner selection;
    private ClientPlayerStateOwner playerState;
    private Object resourceOwner;
    private RemoteCatalogActivation activation;
    private PreviewRepairBatch previewRepair;
    private long noticeDeadline;
    private boolean catalogFailureNotified;
    private boolean closed;

    ClientSessionScope(ClientModelService models, Connection connection, ClientModelSession session,
        ModelStorageInfra storage) {
        this.models = models;
        this.session = session;
        protocol = new ClientConnectionProtocol(connection, this);
        expectedAnimations = models.builtinContract().animationPayloadHashes();
        demands = new ClientDemandCoordinator(() -> System.nanoTime() / 1_000_000L, new ClientDemandResources(models),
            () -> ClientConfig.MODEL_SCREEN_EAGER_LOADING.get());
        var selectionHost = new MinecraftSelectionHost(models, session, protocol::matches);
        selection = new ClientSelectionOwner(selectionHost, storage.preferences(), protocol.gateway(),
            () -> System.nanoTime() / 1_000_000L, selectionHost::trace);
        playerState = new ClientPlayerStateOwner(connection, selection);
    }

    void start(Object owner, boolean missingServerNotice) throws IOException {
        resourceOwner = owner;
        if (session.state() == ClientModelSession.State.NEGOTIATING) {
            protocol.openCatalog();
            activation = models.beginRemoteActivation(protocol.metadata(), protocol.chunks(), owner);
        }
        if (missingServerNotice)
            noticeDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
    }

    @Override
    public Optional<ClientModelSession.Response> hello(String version, boolean syncRoaming) {
        var phase = session.state();
        boolean hadBusiness = session.businessActive();
        var response = session.onServerHello(version, syncRoaming);
        if (session.state() == ClientModelSession.State.INTRINSIC_DEFAULT_ONLY
            && (phase != session.state() || hadBusiness && !session.businessActive()))
            retireProtocolOwners();
        return response;
    }

    @Override
    public void acceptSent() {
        session.commitAcceptedSession();
    }

    @Override
    public void runtimePermissions(RemoteRuntimePermissions publication) {
        if (!session.applyRuntimePermissions(publication))
            protocolFailed();
    }

    @Override
    public void catalogPublication(long transferId, RemoteCatalogPublication publication) {
        try {
            var result = session.applyCatalogPublication(publication, expectedAnimations);
            switch (result.status()) {
                case APPLIED -> {
                    if (result.missingRemovals() != 0)
                        YesSteveModel.LOGGER.debug(
                            "Applied model-session delta with {} already-absent removal(s) transfer={}",
                            result.missingRemovals(), transferId);
                    publicationChanged();
                }
                case BASELINE_DRIFT -> {
                    YesSteveModel.LOGGER.warn("Discarding model-session delta for stale baseline transfer={}",
                        transferId, result.cause());
                    catalogRejected(true);
                }
                case INVALID -> {
                    YesSteveModel.LOGGER.warn("Rejecting invalid model-session publication transfer={}", transferId,
                        result.cause());
                    catalogRejected(false);
                }
            }
        } catch (RuntimeException failure) {
            YesSteveModel.LOGGER.warn("Failed to publish model-session collection", failure);
            failCatalog();
        }
    }

    @Override
    public void invalidCatalogWire() {
        catalogRejected(false);
    }

    private void catalogRejected(boolean baselineDrift) {
        if (!baselineDrift)
            failCatalog();
        if (!catalogFailureNotified) {
            catalogFailureNotified = true;
            showMessage(Component.translatable(baselineDrift ? "message.yes_steve_model.client.catalog_delta_drift"
                : "message.yes_steve_model.client.catalog_delta_invalid"));
        }
    }

    private void publicationChanged() {
        models.refreshCatalog();
        if (session.state() == ClientModelSession.State.ACTIVE && activation != null)
            activation.activate(session.activationSnapshot().orElseThrow(), ClientTrace.context());
    }

    @Override
    public void startPreviewRepair() {
        var transport = protocol.previewRepairs();
        if (transport == null || session.state() != ClientModelSession.State.ACTIVE)
            return;
        if (previewRepair != null && !previewRepair.terminal()) {
            showMessage(Component.translatable("message.yes_steve_model.gen_preview.busy"));
            return;
        }
        previewRepair = new PreviewRepairBatch(session, transport, models::managementPreview,
            item -> showMessage(Component.translatable("message.yes_steve_model.gen_preview.item", item.path(),
                Component.translatable(
                    "message.yes_steve_model.gen_preview." + item.outcome().name().toLowerCase(Locale.ROOT)),
                item.reason())),
            summary -> showMessage(Component.translatable("message.yes_steve_model.gen_preview.summary",
                summary.total(), summary.success(), summary.failed(), summary.skipped(), summary.unprocessed())),
            failure -> showMessage(Component.translatable("message.yes_steve_model.gen_preview.query_failed",
                String.valueOf(failure.getMessage()))));
    }

    @Override
    public void previewAvailable(ModelFileIdentity identity) {
        session.invalidatePreview(identity);
        if (previewRepair != null)
            previewRepair.repaired(identity);
    }

    @Override
    public @Nullable ClientPlayerStateOwner playerState() {
        return session.businessActive() ? entityModels() : null;
    }

    @Override
    public @Nullable ClientPlayerStateOwner entityModels() {
        return closed ? null : playerState;
    }

    @Override
    public void serverFlags(boolean allowed) {
        session.serverFlags(allowed);
    }

    @Override
    public void protocolFailed() {
        session.failProtocol();
        retireProtocolOwners();
    }

    private void retireProtocolOwners() {
        var retiring = playerState;
        playerState = null;
        Throwable failure = ClientModelService.closeOwned(retiring, null);
        failure = ClientModelService.closeOwned(selection::businessRetired, failure);
        failure = ClientModelService.closeOwned(this::retireCatalogOwners, failure);
        if (failure != null)
            throw ClientModelService.sneakyThrow(failure);
    }

    private void failCatalog() {
        session.failCompleteTransfer();
        retireCatalogOwners();
    }

    private void retireCatalogOwners() {
        Throwable failure = closeCatalogOwners(null);
        failure = ClientModelService.closeOwned(protocol::closeCatalog, failure);
        failure = ClientModelService.closeOwned(models::refreshCatalog, failure);
        if (failure instanceof RuntimeException)
            YesSteveModel.LOGGER.warn("Failed to retire model-session directory owners", failure);
        else if (failure != null)
            throw ClientModelService.sneakyThrow(failure);
    }

    private Throwable closeCatalogOwners(Throwable failure) {
        var repair = previewRepair;
        var remoteActivation = activation;
        previewRepair = null;
        activation = null;
        return ClientModelService.closeOwned(remoteActivation, ClientModelService.closeOwned(repair, failure));
    }

    void reopenCatalog() {
        if (activation != null && session.state() == ClientModelSession.State.ACTIVE
            && !session.retryTransient(null).isEmpty())
            publicationChanged();
    }

    void tick() {
        protocol.tick();
        if (previewRepair != null) {
            previewRepair.tick();
            if (previewRepair.terminal())
                previewRepair = null;
        }
        session.drainPreviewObservations();
        if (activation != null) {
            try {
                var snapshot = activation.poll();
                if (snapshot != null) {
                    session.publishActivation(snapshot);
                    models.refreshCatalog();
                }
            } catch (RuntimeException failure) {
                YesSteveModel.LOGGER.warn("Failed to activate remote catalog", failure);
                failCatalog();
            }
        }
        if (noticeDeadline != 0 && System.nanoTime() - noticeDeadline >= 0) {
            noticeDeadline = 0;
            var player = Minecraft.getInstance().player;
            if (player != null && player.connection.isAcceptingMessages()
                && session.state() == ClientModelSession.State.LOCAL && !protocol.channelPresent())
                showMessage(Component.translatable("message.yes_steve_model.client.server_not_found"));
        }
    }

    private void showMessage(Component message) {
        var minecraft = Minecraft.getInstance();
        var player = minecraft == null ? null : minecraft.player;
        if (player == null || player.connection == null || !matches(player.connection.getConnection()))
            return;
        try {
            player.sendSystemMessage(message);
        } catch (RuntimeException failure) {
            YesSteveModel.LOGGER.warn("Failed to show a model-session notice", failure);
        }
    }

    boolean matches(Connection candidate) {
        return protocol.matches(candidate);
    }

    ClientModelSession session() {
        return session;
    }

    ClientConnectionProtocol protocol() {
        return protocol;
    }

    ClientSelectionOwner selection() {
        return selection;
    }

    void swingHand(InteractionHand hand) {
        if (!closed && session.businessActive())
            protocol.gateway().swingHand(hand);
    }

    ClientDemandCoordinator demands() {
        return demands;
    }

    @Override
    public void close() {
        if (closed)
            return;
        closed = true;
        Throwable failure = ClientModelService.closeOwned(protocol, null);
        failure = ClientModelService.closeOwned(session::close, failure);
        var retiring = playerState;
        playerState = null;
        failure = ClientModelService.closeOwned(retiring, failure);
        failure = closeCatalogOwners(failure);
        failure = ClientModelService.closeOwned(selection, failure);
        failure = ClientModelService.closeOwned(demands, failure);
        var owner = resourceOwner;
        resourceOwner = null;
        failure = ClientModelService.closeOwned(() -> models.releaseSessionResources(owner), failure);
        if (failure != null)
            throw ClientModelService.sneakyThrow(failure);
    }
}
