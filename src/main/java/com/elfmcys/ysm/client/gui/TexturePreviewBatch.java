package com.elfmcys.ysm.client.gui;

import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.client.animation.AnimationRegister;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator;
import com.elfmcys.ysm.client.demand.ClientDemandResources;
import com.elfmcys.ysm.client.demand.ModelResourceDemand;
import com.elfmcys.ysm.client.gui.button.CatalogTextureButton;
import com.elfmcys.ysm.model.domain.RenderTargetIds;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.model.service.ClientModelService;
import net.minecraft.client.gui.GuiGraphics;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** The texture screen owns the capture state and all resulting GPU images. */
final class TexturePreviewBatch implements AutoCloseable {
    private static final int MAX_PENDING = 4;

    private final ClientModelService service;
    private final ClientDemandResources access;
    private final List<CatalogTextureButton> cards;
    private final Set<CatalogTextureButton> unrequested = new HashSet<>();
    private final List<Pending> pending = new ArrayList<>(MAX_PENDING);
    private @Nullable CustomGuiPlayerEntity entity;

    TexturePreviewBatch(ClientModelService service, List<CatalogTextureButton> cards, boolean permitsContent) {
        this.service = service;
        access = new ClientDemandResources(service);
        this.cards = List.copyOf(cards);
        if (permitsContent)
            unrequested.addAll(cards);
        else
            cards.forEach(CatalogTextureButton::failPreview);
    }

    boolean hasWork(List<CatalogTextureButton> visible) {
        return !pending.isEmpty() || visible.stream().anyMatch(unrequested::contains);
    }

    void advance(ClientDemandCoordinator.PageScope page, List<CatalogTextureButton> visible, GuiGraphics graphics) {
        if (pending.size() < MAX_PENDING) {
            for (var card : visible) {
                if (unrequested.remove(card)) {
                    request(card);
                    break;
                }
            }
        }

        captureNext(page, graphics);
        if (unrequested.isEmpty() && pending.isEmpty())
            retireEntity();
    }

    private void request(CatalogTextureButton card) {
        var target = card.target();
        try {
            var request = service.resourceRequest(target.identity(), RenderTargetIds.PLAYER, target.texture(),
                ModelResourcePurpose.GUI, CustomGuiPlayerEntity.FakePlayer.class);
            pending.add(new Pending(card, new ModelResourceDemand(access, request)));
        } catch (RuntimeException failure) {
            fail(card, failure);
        }
    }

    private void captureNext(ClientDemandCoordinator.PageScope page, GuiGraphics graphics) {
        if (page.isClosed())
            return;
        var mode = page.resourceMode();
        for (var iterator = pending.iterator(); iterator.hasNext();) {
            var candidate = iterator.next();
            var demand = candidate.demand();
            var ready = demand.advance(mode);
            if (page.isClosed()) {
                if (ready != null)
                    ready.close();
                return;
            }
            if (ready != null) {
                iterator.remove();
                demand.close();
                capture(page, candidate.card(), demand.request(), ready, graphics);
                return;
            }
            if (demand.denied() || mode == ModelResourceDemand.Mode.ONLINE && !demand.hasUnfinishedWork()) {
                iterator.remove();
                demand.close();
                if (demand.failure() != null)
                    fail(candidate.card(), demand.failure());
                else
                    candidate.card().failPreview();
            }
        }
    }

    private void capture(ClientDemandCoordinator.PageScope page, CatalogTextureButton card, ResourceRequest request,
        ResourceLease lease, GuiGraphics graphics) {
        try {
            if (!lease.isCurrent(request)) {
                card.failPreview();
                return;
            }
            if (entity == null) {
                entity = new CustomGuiPlayerEntity();
            } else {
                // Ready pins the next target while reset drops the old session and its animation clock.
                entity.reset();
            }
            var receiving = lease;
            lease = null;
            if (entity.receiveReady(request, receiving) != ClientDemandCoordinator.InstallationResult.INSTALLED) {
                card.failPreview();
                return;
            }
            entity.getPreviewInfo().setPreview(AnimationRegister.IDLE);
            // The GUI and entity renderer share host buffers. Flush the GUI before changing its target.
            graphics.flush();
            var image = PreviewRenderHost.renderTextureCard(entity, CatalogTextureButton.WIDTH,
                CatalogTextureButton.PREVIEW_HEIGHT, CatalogTextureButton.BACKGROUND);
            if (page.isClosed()) {
                unrequested.add(card);
                if (image != null)
                    image.close();
            } else if (image == null) {
                card.failPreview();
            } else {
                card.setPreview(image);
                receiving.recordDelivery();
            }
        } catch (RuntimeException failure) {
            fail(card, failure);
        } finally {
            if (lease != null)
                lease.close();
        }
    }

    private void fail(CatalogTextureButton card, Throwable failure) {
        card.failPreview();
        if (failure instanceof java.util.concurrent.CancellationException)
            return;
        var trace = ClientTrace.context();
        if (trace.enabled(TraceCategory.RESOURCE))
            trace.error(TraceCategory.RESOURCE,
                "Texture preview failed for " + service.describeSelection(card.target()), failure);
    }

    private void retireEntity() {
        var retiring = entity;
        entity = null;
        if (retiring != null)
            retiring.retire();
    }

    void cancelPending() {
        for (var candidate : pending)
            unrequested.add(candidate.card());
        throwCleanup(closePending());
    }

    @Override
    public void close() {
        Throwable failure = closePending();
        unrequested.clear();
        for (var card : cards)
            failure = close(failure, card);
        try {
            retireEntity();
        } catch (RuntimeException | Error error) {
            failure = GuiFrameTasks.append(failure, error);
        }
        throwCleanup(failure);
    }

    private @Nullable Throwable closePending() {
        Throwable failure = null;
        for (var candidate : pending)
            failure = close(failure, candidate.demand());
        pending.clear();
        return failure;
    }

    private static void throwCleanup(@Nullable Throwable failure) {
        if (failure instanceof Error error)
            throw error;
        if (failure != null)
            throw (RuntimeException)failure;
    }

    private static @Nullable Throwable close(@Nullable Throwable failure, AutoCloseable resource) {
        try {
            resource.close();
        } catch (Exception | Error error) {
            return GuiFrameTasks.append(failure, error);
        }
        return failure;
    }

    private record Pending(CatalogTextureButton card, ModelResourceDemand demand) {
    }
}
