package com.elfmcys.ysm.geckolib3.geo;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.accessor.ILivingRenderer;
import com.elfmcys.ysm.api.rendering.event.RenderLayerEvent;
import com.elfmcys.ysm.api.rendering.event.RenderModelEvent;
import com.elfmcys.ysm.capability.VehicleAnimatableCapabilityProvider;
import com.elfmcys.ysm.client.animation.AnimationParallelTicker;
import com.elfmcys.ysm.client.animation.AnimationParallelTicker.RiderPose;
import com.elfmcys.ysm.client.entity.CustomHumanoidEntity;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugWireframe;
import com.elfmcys.ysm.geckolib3.geo.animated.GeoModelState;
import com.elfmcys.ysm.geckolib3.core.util.Color;
import com.elfmcys.ysm.mixin.client.LivingEntityAccessor;
import com.mojang.blaze3d.vertex.PoseStack;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.List;
import java.util.Optional;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.PlayerModel;
import net.minecraft.client.model.geom.ModelLayers;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.client.event.RenderLivingEvent;
import net.minecraftforge.common.MinecraftForge;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Quaternionf;

public abstract class GeoReplacedEntityRenderer<TEntity extends LivingEntity, T extends CustomHumanoidEntity<TEntity>>
    extends LivingEntityRenderer<TEntity, PlayerModel<TEntity>> implements IGeoRenderer<T> {
    protected final List<GeoLayerRenderer<T>> layerRenderers = new ObjectArrayList<>();

    public GeoReplacedEntityRenderer(EntityRendererProvider.Context context) {
        super(context, new PlayerModel<>(context.bakeLayer(ModelLayers.PLAYER_SLIM), true), 0.5F);
    }

    public static int getPackedOverlay(LivingEntity entity, float u) {
        return OverlayTexture.pack(OverlayTexture.u(u), OverlayTexture.v(entity.hurtTime > 0 || entity.deathTime > 0));
    }

    public void renderAnimatableEntity(T animatableEntity, float entityYaw, float partialTick, PoseStack poseStack,
        MultiBufferSource bufferSource, int packedLight) {
        renderAnimatableEntity(animatableEntity, null, entityYaw, partialTick, poseStack, bufferSource, packedLight);
    }

    public void renderAnimatableEntity(T animatableEntity, @Nullable ResourceLocation textureOverride, float entityYaw,
        float partialTick, PoseStack poseStack, MultiBufferSource bufferSource, int packedLight) {
        renderReplacement(animatableEntity, textureOverride, entityYaw, partialTick, poseStack, bufferSource,
            packedLight, () -> {
            });
    }

    public boolean renderReplacement(T animatableEntity, @Nullable ResourceLocation textureOverride, float entityYaw,
        float partialTick, PoseStack poseStack, MultiBufferSource bufferSource, int packedLight, Runnable handoff) {
        if (!animatableEntity.isPresentationAllowed())
            return false;
        var data = animatableEntity.update(partialTick);
        return renderPreparedReplacement(animatableEntity, data, textureOverride, entityYaw, partialTick, poseStack,
            bufferSource, packedLight, handoff);
    }

    public boolean renderPreparedReplacement(T animatableEntity, GeoRenderData data,
        @Nullable ResourceLocation textureOverride, float entityYaw, float partialTick, PoseStack poseStack,
        MultiBufferSource bufferSource, int packedLight, Runnable handoff) {
        return renderPreparedReplacement(animatableEntity, data, textureOverride, entityYaw, partialTick, poseStack,
            bufferSource, packedLight, handoff, null);
    }

    /** Capture publishes only after the model draw has output or a model hook has taken over its output. */
    public void renderAnimatableEntityForCapture(T animatableEntity, float partialTick, PoseStack poseStack,
        MultiBufferSource bufferSource, int packedLight, Runnable onModelOutput) {
        if (animatableEntity.isPresentationAllowed()) {
            var data = animatableEntity.updateForCapture(partialTick);
            renderPreparedReplacement(animatableEntity, data, null, 0, partialTick, poseStack, bufferSource,
                packedLight, () -> {
                }, onModelOutput);
        }
    }

    private boolean renderPreparedReplacement(T animatableEntity, GeoRenderData data,
        @Nullable ResourceLocation textureOverride, float entityYaw, float partialTick, PoseStack poseStack,
        MultiBufferSource bufferSource, int packedLight, Runnable handoff, @Nullable Runnable onModelOutput) {
        if (!animatableEntity.isPresentationAllowed())
            return false;
        return animatableEntity.consumePrepared(data, borrowed -> {
            if (MinecraftForge.EVENT_BUS.post(new RenderLivingEvent.Pre<>(animatableEntity.getEntity(), this,
                partialTick, poseStack, bufferSource, packedLight))) {
                if (!animatableEntity.canConsume(borrowed, borrowed.ctx))
                    return false;
                handoff.run();
                return true;
            }
            if (!animatableEntity.canConsume(borrowed, borrowed.ctx))
                return false;
            handoff.run();
            if (onModelOutput == null) {
                renderPrepared(animatableEntity, borrowed, textureOverride, entityYaw, partialTick, poseStack,
                    bufferSource, packedLight);
            } else {
                renderPrepared(animatableEntity, borrowed, textureOverride, entityYaw, partialTick, poseStack,
                    bufferSource, packedLight, onModelOutput);
            }
            return true;
        });
    }

    protected void renderPrepared(T animatableEntity, GeoRenderData data, @Nullable ResourceLocation textureOverride,
        float entityYaw, float partialTick, PoseStack poseStack, MultiBufferSource bufferSource, int packedLight) {
        renderPrepared(animatableEntity, data, textureOverride, entityYaw, partialTick, poseStack, bufferSource,
            packedLight, null);
    }

    private void renderPrepared(T animatableEntity, GeoRenderData data, @Nullable ResourceLocation textureOverride,
        float entityYaw, float partialTick, PoseStack poseStack, MultiBufferSource bufferSource, int packedLight,
        @Nullable Runnable onModelOutput) {
        final TEntity entity = animatableEntity.getEntity();
        var mc = Minecraft.getInstance();
        if (data != null && mc.player != null) {
            poseStack.pushPose();
            try {

                applyReplacementRoot(entity, data, partialTick, poseStack);

                var texture = textureOverride == null ? data.texture : textureOverride;
                var bodyVisible = this.isBodyVisible(entity) && !entity.isInvisibleTo(mc.player);
                var glowing = mc.shouldEntityAppearGlowing(entity);
                var renderType = getRenderType(texture, bodyVisible, glowing, data.modelState.hasTranslucentVertices());

                var renderLayersFirst = data.renderLayersFirst;
                var packedOverlay = getPackedOverlay(entity, getOverlayProgress(entity, partialTick));

                if (renderType != null) {
                    preRender(data, animatableEntity, poseStack, bufferSource, packedLight, packedOverlay, Color.WHITE);
                    if (!animatableEntity.canConsume(data, data.ctx))
                        return;
                    if (onModelOutput != null && !canCaptureModel(data.modelState, poseStack))
                        return;
                    if (renderLayersFirst && !entity.isSpectator() && animatableEntity.canConsume(data, data.ctx)) {
                        renderLayer(poseStack, bufferSource, animatableEntity, data, packedLight, packedOverlay);
                    }

                    if (animatableEntity.canConsume(data, data.ctx)) {
                        var event = new RenderModelEvent(animatableEntity.getEntity(), data, bufferSource, renderType,
                            poseStack, packedLight, packedOverlay, Color.WHITE.getColor());
                        // A listener that cancels the default draw owns the model output.
                        var drawn = YesSteveModel.postEvent(event)
                            || animatableEntity.canConsume(data, data.ctx) && render(data, animatableEntity, renderType,
                                poseStack, bufferSource, packedLight, packedOverlay, Color.WHITE);
                        if (drawn && onModelOutput != null)
                            onModelOutput.run();
                    }

                    if (!renderLayersFirst && !entity.isSpectator() && animatableEntity.canConsume(data, data.ctx)) {
                        renderLayer(poseStack, bufferSource, animatableEntity, data, packedLight, packedOverlay);
                    }
                    if (animatableEntity.canConsume(data, data.ctx))
                        postRender(data, animatableEntity, poseStack, bufferSource, packedLight, packedOverlay,
                            Color.WHITE);
                    if (PhysicsDebugController.worldView(animatableEntity, data) != null) {
                        var lines = bufferSource.getBuffer(RenderType.lines());
                        var view = PhysicsDebugController.worldView(animatableEntity, data);
                        if (view != null)
                            PhysicsDebugWireframe.render(poseStack, lines, view);
                    }
                }
            } finally {
                poseStack.popPose();
            }
        }

        if (animatableEntity.canConsume(data, data.ctx)) {
            ((ILivingRenderer)this).ysm$renderNameTag(entity, entityYaw, partialTick, poseStack, bufferSource,
                packedLight);
            if (animatableEntity.canConsume(data, data.ctx))
                MinecraftForge.EVENT_BUS.post(
                    new RenderLivingEvent.Post<>(entity, this, partialTick, poseStack, bufferSource, packedLight));
        }
    }

    private void applyReplacementRoot(TEntity entity, GeoRenderData data, float partialTick, PoseStack poseStack) {
        var rider = entity instanceof Player && data.ctx.observesWorldPhysics()
            ? AnimationParallelTicker.captureRiderPose(entity) : null;
        if (data.physicsRoot != null && data.physicsRoot.riderPose() == rider) {
            data.physicsRoot.apply(poseStack);
            return;
        }
        applyBodyRoot(entity, poseStack, data.animationData.lerpedAge, data.animationData.lerpBodyRot, partialTick);
        if (rider != null) {
            if (rider != RiderPose.NONE)
                applyRiderRotation(poseStack, rider.pitch(), rider.roll());
        } else if (entity.getVehicle() != null) {
            entity.getVehicle().getCapability(VehicleAnimatableCapabilityProvider.CAP).ifPresent(cap -> {
                cap.waitForRenderUpdate();
                var rotation = cap.getRotation();
                if (rotation != null)
                    applyRiderRotation(poseStack, rotation.x, rotation.z);
            });
        }
        poseStack.translate(0, 0.01f, 0);
    }

    /** Samples the same rigid transform the ordinary draw uses, before any worker borrows the host frame. */
    public final PhysicsRenderRoot capturePhysicsRoot(TEntity player, Vec3 position, float bodyYaw, float partialTick,
        RiderPose rider) {
        var pose = new PoseStack();
        applyBodyRoot(player, pose, player.tickCount + partialTick, bodyYaw, partialTick);
        if (rider != RiderPose.NONE)
            applyRiderRotation(pose, rider.pitch(), rider.roll());
        pose.translate(0, 0.01f, 0);
        var matrix = pose.last().pose();
        var rotation = matrix.getNormalizedRotation(new Quaternionf()).normalize();
        // The dispatcher owns the renderer offset and the frozen passenger adjustment.
        var hostOffset = entityRenderDispatcher.getRenderer(player).getRenderOffset(player, partialTick);
        return new PhysicsRenderRoot(position.x + hostOffset.x + matrix.m30(),
            position.y + hostOffset.y + rider.offsetY() + matrix.m31(), position.z + hostOffset.z + matrix.m32(),
            matrix.m30(), matrix.m31(), matrix.m32(), rotation.x, rotation.y, rotation.z, rotation.w, rider);
    }

    private void applyBodyRoot(TEntity entity, PoseStack pose, float age, float yaw, float partialTick) {
        if (entity.getPose() == Pose.SLEEPING) {
            var direction = entity.getBedOrientation();
            if (direction != null) {
                float eyeOffset = entity.getEyeHeight(Pose.STANDING) - 0.1f;
                pose.translate(-direction.getStepX() * eyeOffset, 0, -direction.getStepZ() * eyeOffset);
            }
        }
        setupRotations(entity, pose, age, yaw, partialTick);
    }

    private static void applyRiderRotation(PoseStack pose, float pitch, float roll) {
        pose.mulPose(new Quaternionf().rotateZYX(roll, 0, pitch).invert());
    }

    private static boolean canCaptureModel(GeoModelState state, PoseStack poseStack) {
        if (state.getVertexCount() == 0 || !poseStack.last().pose().isFinite())
            return false;
        var nativeState = state.getNativeState();
        var bones = nativeState.getRenderBoneIndices();
        var poses = nativeState.getBonePoses();
        var pose = new Matrix4f();
        for (int index = 0; index < bones.capacity(); index++) {
            if (!poses.getPose(Short.toUnsignedInt(bones.get(index)), pose).isFinite())
                return false;
        }
        return true;
    }

    protected void renderLayer(PoseStack poseStack, MultiBufferSource buffer, T animatable, GeoRenderData renderData,
        int packedLight, int overlay) {
        var event = new RenderLayerEvent(animatable.getEntity(), renderData, poseStack, buffer, packedLight, overlay);
        if (!YesSteveModel.postEvent(event)) {
            for (GeoLayerRenderer<T> layerRenderer : this.layerRenderers) {
                if (!animatable.canConsume(renderData, renderData.ctx))
                    break;
                layerRenderer.render(poseStack, buffer, animatable, renderData, packedLight, overlay);
            }
        }
    }

    protected float getOverlayProgress(TEntity entity, float partialTicks) {
        return 0.0F;
    }

    @Override
    protected void setupRotations(TEntity pEntityLiving, @NotNull PoseStack poseStack, float pAgeInTicks,
        float pRotationYaw, float pPartialTicks) {
        int deathTime = pEntityLiving.deathTime;
        boolean autoSpineAttach = pEntityLiving.isAutoSpinAttack();
        if (deathTime > 0) {
            pEntityLiving.deathTime = 0;
        }
        if (autoSpineAttach) {
            ((LivingEntityAccessor)pEntityLiving).setFlag(4, false);
        }

        // 爬梯时，禁止旋转
        if (pEntityLiving.onClimbable()) {
            Optional<BlockPos> climbablePos = pEntityLiving.getLastClimbablePos();
            if (climbablePos.isPresent()) {
                BlockState blockState = pEntityLiving.level().getBlockState(climbablePos.get());
                Optional<Direction> optionalValue = blockState.getOptionalValue(HorizontalDirectionalBlock.FACING);
                if (optionalValue.isPresent()) {
                    pRotationYaw = optionalValue.get().getOpposite().get2DDataValue() * 90;
                }
            }
        }

        super.setupRotations(pEntityLiving, poseStack, pAgeInTicks, pRotationYaw, pPartialTicks);

        if (deathTime > 0) {
            pEntityLiving.deathTime = deathTime;
        }
        if (autoSpineAttach) {
            ((LivingEntityAccessor)pEntityLiving).setFlag(4, true);
        }
    }

    @Override
    public boolean shouldShowName(TEntity entity) {
        double nameRenderDistance = entity.isDiscrete() ? 32d : 64d;
        if (this.entityRenderDispatcher.distanceToSqr(entity) >= nameRenderDistance * nameRenderDistance) {
            return false;
        }
        return entity == this.entityRenderDispatcher.crosshairPickEntity && entity.hasCustomName()
            && Minecraft.renderNames();
    }

    public final boolean addLayer(GeoLayerRenderer<T> layer) {
        return this.layerRenderers.add(layer);
    }
}
