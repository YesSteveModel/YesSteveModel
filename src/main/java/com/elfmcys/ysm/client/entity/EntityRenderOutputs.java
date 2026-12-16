package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.animation.AnimationParallelTicker;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.geckolib3.geo.GeoRenderData;
import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import com.elfmcys.ysm.geckolib3.geo.animated.GeoModelState;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Predicate;
import org.jetbrains.annotations.Nullable;

import static com.elfmcys.ysm.util.CleanupFailures.attemptCleanup;
import static com.elfmcys.ysm.util.CleanupFailures.throwCleanupFailure;

/**
 * Publishes complete poses and qualifies each pass for a synchronous draw. The player installation owns its pose slots.
 * This owner retains the other animation-only outputs until the final borrow returns.
 *
 * <p>
 * Seam: implements [frame publication and borrowing](docs/architecture/rendering/overview.md#帧状态发布与借用).
 */
public final class EntityRenderOutputs {
    private final AnimatableEntity<?> owner;
    private final Map<RenderContext, GeoRenderData> mutable = new HashMap<>();
    private @Nullable GeoRenderData main;
    private @Nullable GeoRenderData borrowed;
    private boolean reusable;

    EntityRenderOutputs(AnimatableEntity<?> owner) {
        this.owner = owner;
    }

    // A new pass can still read the last complete bone pivots until extraction starts.
    void invalidate() {
        reusable = false;
    }

    void clear() {
        invalidate();
        var previous = main;
        main = null;
        var failure = previous == null ? null : attemptCleanup(null, previous.modelState::close);
        for (var data : mutable.values())
            failure = attemptCleanup(failure, data.modelState::close);
        mutable.clear();
        throwCleanupFailure(failure);
    }

    /** Borrows the previous complete output during serialized animation evaluation. */
    public @Nullable GeoModelState previousModelState() {
        owner.lifecycle.assertStateAccess();
        var installed = owner.modelBinding.installed();
        if (installed == null)
            return null;
        var poses = installed.session().poses;
        var previous = poses == null ? main : poses.world.output;
        if (previous == null || previous.installation != installed.resourceHolder() || !previous.modelState.isValid()
            || previous.modelState.getModel() != installed.session().geoModel.getModel())
            return null;
        return previous.modelState;
    }

    private GeoRenderData slot(RenderContext context) {
        if (!context.immutable())
            return mutable.computeIfAbsent(context, ignored -> new GeoRenderData());
        if (main == null)
            main = new GeoRenderData();
        return main;
    }

    @Nullable
    GeoRenderData extract(EntityModelBinding.InstalledModel installed, AnimationEvent<?> event) {
        var context = event.getRenderContext();
        var data = slot(context);
        if (!context.immutable() || !reusable || !data.modelState.isValid()
            || data.modelState.getModel() != installed.session().geoModel.getModel() || !context.equals(data.ctx)
            || event.getRequestedPartialTick() != data.partialTicks) {
            invalidate();
            data.installation = null;
            try {
                if (!data.modelState.extract(installed.session().geoModel))
                    return null;
            } catch (RuntimeException failure) {
                throw new FailedExtract(installed.resourceHolder(), event, failure);
            }
            reusable = context.immutable();
        }
        owner.updateRenderData(event, data);
        data.owner = owner;
        data.installation = installed.resourceHolder();
        return data;
    }

    @Nullable
    GeoRenderData extractPlayer(EntityModelBinding.InstalledModel installed, AnimationEvent<?> event,
        PlayerPoses.Request request, PlayerPoses.Slot slot, RenderContext pass) {
        GeoRenderData data;
        try {
            data = slot.extract(request, installed.session().geoModel);
        } catch (RuntimeException failure) {
            throw new FailedExtract(installed.resourceHolder(), event, failure);
        }
        if (data == null)
            return null;
        owner.updateRenderData(event, data);
        data.owner = owner;
        data.installation = installed.resourceHolder();
        return slot.draw(pass);
    }

    boolean isBorrowed(GeoRenderData data) {
        return borrowed == data;
    }

    boolean canConsume(@Nullable GeoRenderData data, RenderContext context) {
        if (owner.lifecycle.hasTask() || data == null || data.owner != owner || !owner.canPrepare(context)
            || data.installation != owner.modelBinding.resourceHolder() || !context.equals(data.ctx)
            || borrowed != null && borrowed != data || !data.modelState.isValid())
            return false;
        var session = owner.modelBinding.session();
        if (data.modelState.getModel() != session.geoModel.getModel())
            return false;
        // A packet revokes future observations. An existing borrow follows the host's installation checks.
        if (borrowed != null || !(data instanceof PlayerPoses.Draw draw))
            return true;
        return !owner.lifecycle.isSealingUse() && draw.current(AnimationParallelTicker.worldFrame(),
            owner.entity.level().dimension().location(), owner.world.physicsEvent, PhysicsLodScheduler.epoch());
    }

    boolean consume(GeoRenderData data, Predicate<GeoRenderData> consumer) {
        if (!canConsume(data, data.ctx))
            return false;
        borrowed = data;
        try {
            return consumer.test(data);
        } finally {
            borrowed = null;
        }
    }

    static final class FailedExtract extends RuntimeException {
        final ResourceHolder installation;

        private FailedExtract(ResourceHolder installation, AnimationEvent<?> event, RuntimeException cause) {
            super("Output extraction failed: model=" + installation.model.modelHash() + " target="
                + installation.model.renderTargetId() + " context=" + event.getRenderContext() + " tick="
                + event.getEntityTickCount() + " time=" + event.renderTicks, cause);
            this.installation = installation;
        }
    }
}
