package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.animation.AnimationParallelTicker;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrame;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameCoordinator;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.geckolib3.geo.GeoRenderData;
import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import com.elfmcys.ysm.geckolib3.geo.animated.GeoModelState;
import com.mojang.blaze3d.vertex.PoseStack;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.resources.ResourceLocation;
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
    private @Nullable EffectsFrame.Candidate submitted;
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
                var bones = context.isWorldBody() ? starBones(installed) : null;
                if (!data.modelState.extract(installed.session().geoModel, null, bones))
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
            // A shadow pass may produce the world slot before the body uses it.
            data = slot.extract(request, installed.session().geoModel,
                slot == installed.session().poses.world ? starBones(installed) : null);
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

    private static @Nullable short[] starBones(EntityModelBinding.InstalledModel installed) {
        return installed.session().effects == null ? null : installed.resourceHolder().model.effects().starBones();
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

    /** Only a successful native body handoff may call this, before the renderer unwinds its root transform. */
    public void submittedBody(GeoRenderData data, PoseStack.Pose pose, ResourceLocation texture, boolean visible,
        int argb) {
        if (borrowed != data || owner.world == null || !data.ctx.isWorldBody())
            return;
        var frame = EffectsFrameCoordinator.current();
        if (frame == null)
            return;
        var observation = owner.world.observedEffects();
        boolean local = owner.world.effectSubject() == EffectSettings.SELF;
        if (observation == null && !local || !canConsume(data, data.ctx))
            return;
        if (observation != null) {
            var holder = owner.modelBinding.resourceHolder();
            submitted = frame.body(owner, observation, holder.model, holder.lease(), data.modelState, pose, texture,
                visible, argb);
        }
        if (submitted == null && local)
            submitted = frame.localBody(owner.world, data.installation);
    }

    boolean consume(GeoRenderData data, Predicate<GeoRenderData> consumer) {
        if (!canConsume(data, data.ctx))
            return false;
        borrowed = data;
        try {
            boolean accepted = consumer.test(data);
            if (accepted && submitted != null && canConsume(data, data.ctx))
                submitted.confirm();
            return accepted;
        } finally {
            submitted = null;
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
