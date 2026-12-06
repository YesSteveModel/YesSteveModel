package com.elfmcys.ysm.client.gui.button;

import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.client.entity.EntityModelDemand;
import com.elfmcys.ysm.client.animation.AnimationRegister;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator;
import com.elfmcys.ysm.client.demand.ModelResourceDemand;
import com.elfmcys.ysm.client.gui.CustomGuiPlayerEntity;
import com.elfmcys.ysm.client.gui.GuiFrameInput;
import com.elfmcys.ysm.geckolib3.geo.GeoRenderData;
import com.elfmcys.ysm.client.texture.TextureHolder;
import com.elfmcys.ysm.format.schema.model.ModelManifestLookup;
import com.elfmcys.ysm.model.catalog.client.entry.ClientCatalogEntry;
import com.elfmcys.ysm.model.domain.RenderTargetIds;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.asset.PageImages;
import org.jetbrains.annotations.Nullable;

/** Keeps presentation animation inputs; demand and image state belong to their owners. */
final class CatalogModelCardState implements AutoCloseable, ClientDemandCoordinator.CardDisplay {
    private final CatalogPageFrame frame;
    private final CustomGuiPlayerEntity entity;
    private final ClientDemandCoordinator.PageScope page;
    private final SelectionTarget target;
    private @Nullable EntityModelDemand scope;
    private boolean active;
    private final CatalogCardImages images;
    private final CatalogModelPreviewAnimationState previewAnimations = new CatalogModelPreviewAnimationState();
    private ModelRenderTarget configuredTarget;
    private boolean deactivationPending;
    private boolean closed;
    private GuiFrameInput frameInput;
    private GeoRenderData prepared;

    CatalogModelCardState(CatalogPageFrame frame, ClientDemandCoordinator.PageScope page, ClientCatalogEntry entry,
        CustomGuiPlayerEntity entity) {
        this(frame, page, entry, new SelectionTarget(entry.modelHash(), ""), entity, true);
    }

    CatalogModelCardState(CatalogPageFrame frame, ClientDemandCoordinator.PageScope page, ClientCatalogEntry entry,
        SelectionTarget target, CustomGuiPlayerEntity entity, boolean independentPreview) {
        this.frame = frame;
        this.entity = entity;
        this.page = page;
        this.target = target;
        var manifest = entry.displayRepresentation().view().getManifest();
        var settings = manifest.info().settings();
        var texture = target.texture();
        page.card(this, target, texture.isEmpty()
            || texture.equals(ModelManifestLookup.chooseTexture(manifest, RenderTargetIds.PLAYER, "")));
        images = new CatalogCardImages(frame.images(), entry.modelHash(), settings.hasGuiBackground(),
            settings.hasGuiForeground(), page.eagerLoading(), independentPreview);
        images.displayModel(false);
        frame.register(this);
    }

    @Override
    public boolean hasInstallation() {
        return active && entity.hasMatchingInstallation();
    }

    @Nullable
    ModelRenderTarget renderTarget() {
        return !closed && active ? entity.displayedModel() : null;
    }

    SelectionTarget target() {
        return target;
    }

    @Nullable
    TextureHolder preview() {
        return images.preview();
    }

    enum Presentation {
        MODEL, IMAGE, PREPARING, ABSENT, FAILED, IDLE;

        static Presentation resolve(boolean model, boolean image, boolean preparing, boolean absent, boolean failed) {
            if (failed)
                return FAILED;
            if (model)
                return MODEL;
            if (image)
                return IMAGE;
            if (preparing)
                return PREPARING;
            return absent ? ABSENT : IDLE;
        }
    }

    Presentation presentation() {
        if (closed())
            return Presentation.IDLE;
        var preparing =
            images.previewLoading() || active && scope != null && (scope.hasUnfinishedWork() || page.preparing(target));
        return Presentation.resolve(renderTarget() != null, images.previewReady(), preparing, images.previewAbsent(),
            loadError() != null);
    }

    @Nullable
    TextureHolder background() {
        return images.background();
    }

    @Nullable
    TextureHolder foreground() {
        return images.foreground();
    }

    @Nullable
    Throwable loadError() {
        var failure = scope == null ? null : scope.failure();
        if (failure == null && active)
            failure = page.preparationFailure(target);
        if (failure == null && active)
            failure = entity.modelLoadFailure();
        if (failure == null)
            failure = images.failure();
        return failure;
    }

    void updatePreviewAnimations(GuiFrameInput input) {
        var previewInfo = entity.getPreviewInfo();
        var installed = entity.hasMatchingInstallation() ? entity.getModelRenderTarget() : null;
        if (installed == null)
            return;
        if (!images.usesIndependentPreview()) {
            if (!previewInfo.hasPreview(AnimationRegister.IDLE))
                previewInfo.setPreview(AnimationRegister.IDLE);
            return;
        }
        if (configuredTarget != installed) {
            var animations = java.util.Objects.requireNonNull(installed.playerResources()).animations();
            previewAnimations.configure(installed.info().getSettings().previewAnimation().orElse(""),
                animations.containsKey(AnimationRegister.HOVER),
                animations.containsKey(AnimationRegister.HOVER_FADEOUT), () -> {
                    var fadeout = animations.get(AnimationRegister.HOVER_FADEOUT);
                    return fadeout == null ? 0 : fadeout.animationLength * 50;
                }, animations.containsKey(AnimationRegister.FOCUS));
            configuredTarget = installed;
        }
        previewAnimations.apply(previewInfo, input.hovered(), input.focused(), input.now());
    }

    boolean displays(PageImages.Image slot) {
        return !closed() && (active || images.isPreview(slot));
    }

    boolean isPreview(PageImages.Image slot) {
        return images.isPreview(slot);
    }

    boolean usesIndependentPreview() {
        return !closed && images.usesIndependentPreview();
    }

    void forgetPreview() {
        images.forgetPreview();
    }

    void previewPolicy(boolean eager, @Nullable PageImages images) {
        if (!closed)
            this.images.advancePolicy(eager, images);
    }

    java.util.List<PageImages.Image> images() {
        return images.preparations();
    }

    void captureInput(float partialTick, boolean hovered, boolean focused, long now, boolean disableRotation) {
        frameInput =
            GuiFrameInput.capture(entity.getEntity(), partialTick, disableRotation, true, hovered, focused, now);
        prepared = null;
    }

    GuiFrameInput frameInput() {
        return frameInput;
    }

    GeoRenderData prepared() {
        return prepared;
    }

    void prepared(GeoRenderData data) {
        prepared = data;
    }

    CustomGuiPlayerEntity entity() {
        return entity;
    }

    EntityModelDemand scope() {
        return active ? scope : null;
    }

    boolean closed() {
        return closed || page.isClosed();
    }

    @Override
    public void setInteractive(boolean interactive) {
        if (!closed())
            entity.setSoundInteraction(interactive);
    }

    @Override
    public void activate(ModelResourceDemand.Mode mode) {
        if (closed() || deactivationPending)
            return;
        entity.setResourceDemandMode(mode);
        if (!active) {
            images.displayModel(true);
            entity.updateModelAndTexture(target.modelId(), target.texture());
            scope = entity.demandScope();
            scope.useFrameInstallation();
            page.entity(scope);
            active = true;
        }
    }

    @Override
    public void deactivate() {
        if (page.isClosed()) {
            close();
            return;
        }
        if (closed || !active)
            return;
        active = false;
        deactivationPending = true;
        page.afterFrame(this::finishDeactivation);
    }

    private void finishDeactivation() {
        if (!deactivationPending)
            return;
        deactivationPending = false;
        scope = null;
        try {
            entity.revokeAssignment();
        } finally {
            images.displayModel(false);
            configuredTarget = null;
            previewAnimations.reset();
            prepared = null;
        }
    }

    @Override
    public void close() {
        if (closed)
            return;
        closed = true;
        page.afterFrame(this::finishClose);
    }

    private void finishClose() {
        Throwable failure = null;
        try {
            frame.unregister(this);
            page.removeCard(this);
        } catch (Throwable error) {
            failure = error;
        }
        try {
            images.close();
        } catch (Throwable error) {
            failure = com.elfmcys.ysm.client.gui.GuiFrameTasks.append(failure, error);
        }
        try {
            active = false;
            scope = null;
            configuredTarget = null;
            previewAnimations.reset();
            prepared = null;
            frameInput = null;
            deactivationPending = false;
            entity.retire();
        } catch (Throwable error) {
            failure = com.elfmcys.ysm.client.gui.GuiFrameTasks.append(failure, error);
        }
        throwFailure(failure);
    }

    private static void throwFailure(Throwable failure) {
        if (failure instanceof Error error)
            throw error;
        if (failure instanceof RuntimeException error)
            throw error;
    }
}
