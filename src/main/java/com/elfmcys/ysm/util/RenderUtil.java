package com.elfmcys.ysm.util;

import com.elfmcys.ysm.capability.PlayerAnimatableCapabilityProvider;
import com.elfmcys.ysm.capability.VehicleAnimatableCapabilityProvider;
import com.elfmcys.ysm.client.compat.FirstPersonCompat;
import com.elfmcys.ysm.client.compat.IrisCompat;
import com.elfmcys.ysm.client.entity.CustomHumanoidEntity;
import com.elfmcys.ysm.client.entity.IPreviewEntity;
import com.elfmcys.ysm.client.gui.GuiFrameInput;
import com.elfmcys.ysm.client.renderer.replace.EntityRendererReplace;
import com.elfmcys.ysm.geckolib3.geo.GeoRenderData;
import com.elfmcys.ysm.geckolib3.geo.GeoReplacedEntityRenderer;
import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.*;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.Blocks;
import org.joml.Quaternionf;

import java.util.concurrent.ExecutionException;
import java.util.function.BiConsumer;

@SuppressWarnings("all")
public final class RenderUtil {
    private static boolean renderingInInventory = false;
    private static boolean renderingInPaperDoll = false;
    private static boolean renderingLevel = false;

    public static void setRenderingInInventory(boolean value) {
        renderingInInventory = value;
    }

    public static void setRenderingInPaperDoll(boolean renderingEntitiesInPaperDoll) {
        RenderUtil.renderingInPaperDoll = renderingEntitiesInPaperDoll;
    }

    public static void setRenderingLevel(boolean renderingLevel) {
        RenderUtil.renderingLevel = renderingLevel;
    }

    public static RenderContext extractRenderContext() {
        RenderSystem.assertOnRenderThread();
        var firstPersonMod = FirstPersonCompat.isRenderingPlayer();
        return new RenderContext(renderingLevel && !firstPersonMod, IrisCompat.isRenderingShadow(), firstPersonMod,
            renderingInInventory, renderingInPaperDoll, false, false);
    }

    public static void adjustPassengerPosition(Entity entity, PoseStack poseStack, float partialTicks) {
        Entity vehicle = entity.getVehicle();
        if (vehicle != null) {
            vehicle.getCapability(VehicleAnimatableCapabilityProvider.CAP).ifPresent(vehicleCap -> {
                if (!vehicleCap.isAssigned()) {
                    return;
                }
                vehicleCap.waitForRenderUpdate();
                if (!vehicleCap.hasMatchingInstallation()) {
                    return;
                }
                int index = vehicle.getPassengers().indexOf(entity);
                if (index < 0) {
                    return;
                }
                // TODO
                // if (loadedGeoModel == null || loadedGeoModel.passengerBones().isEmpty() || index >=
                // loadedGeoModel.passengerBones().size()) {
                // return;
                // }
                // var bone = loadedGeoModel.passengerBones().get(index);
                // if (bone == null) {
                // return;
                // }
                float rawVehicleYaw = Mth.lerp(partialTicks, vehicle.yRotO, vehicle.getYRot());
                float vehicleYaw = EntityRendererReplace.getYaw(vehicle, rawVehicleYaw, partialTicks);
                poseStack.mulPose(Axis.YP.rotationDegrees(180 - vehicleYaw));
                // TODO
                // RenderUtils.prepMatrixForLocator(poseStack, bone);
                poseStack.mulPose(Axis.YN.rotationDegrees(180 - vehicleYaw));

                double yOffset = -vehicle.getPassengersRidingOffset() - entity.getMyRidingOffset();
                boolean playerHasCap = entity instanceof Player player
                    && player.getCapability(PlayerAnimatableCapabilityProvider.CAP).isPresent();
                if (playerHasCap) {
                    yOffset = yOffset - 0.5;
                }
                poseStack.translate(0, yOffset, 0);
            });
        }
    }

    public static <T extends LivingEntity, TAnimatable extends AnimatableEntity<T> & IPreviewEntity> void
        renderTextureScreenEntity(float pPosX, float pPosY, float pScale, float pitch, float yaw, float partialTicks,
            TAnimatable entity, GeoReplacedEntityRenderer<T, ? super TAnimatable> renderer, boolean showGround) {
        setRenderingInInventory(true);
        var living = entity.getEntity();

        PoseStack viewStack = RenderSystem.getModelViewStack();
        viewStack.pushPose();
        viewStack.translate(pPosX, pPosY, 1250.0D);
        viewStack.scale(1.0F, 1.0F, -1.0F);
        RenderSystem.applyModelViewMatrix();

        PoseStack poseStack = new PoseStack();
        poseStack.translate(0.0D, 0.0D, 1000.0D);
        poseStack.scale(pScale, pScale, pScale);
        poseStack.translate(0, 0.8, 0);
        Quaternionf zp = Axis.ZP.rotationDegrees(180.0F);
        Quaternionf xp = Axis.XP.rotationDegrees(-10 + pitch);
        zp.mul(xp);
        poseStack.mulPose(zp);

        float yBodyRot = living.yBodyRot;
        float yBodyRotO = living.yBodyRotO;
        float yRot = living.getYRot();
        float yRotO = living.yRotO;
        float xRot = living.getXRot();
        float xRotO = living.xRotO;
        float yHeadRotO = living.yHeadRotO;
        float yHeadRot = living.yHeadRot;
        Pose pose = living.getPose();

        living.yBodyRot = -yaw;
        living.yBodyRotO = -yaw;
        living.setYRot(180);
        living.yRotO = 180;
        living.setXRot(0);
        living.xRotO = 0;
        living.yHeadRot = -yaw;
        living.yHeadRotO = -yaw;

        Lighting.setupForEntityInInventory();
        EntityRenderDispatcher dispatcher = Minecraft.getInstance().getEntityRenderDispatcher();
        xp.conjugate();
        dispatcher.overrideCameraOrientation(xp);
        dispatcher.setRenderShadow(false);
        MultiBufferSource.BufferSource bufferSource = Minecraft.getInstance().renderBuffers().bufferSource();
        RenderSystem.runAsFancy(() -> {
            var guiAnim = entity.getPreviewInfo();
            if (guiAnim.hasPreview("sleep")) {
                poseStack.mulPose(Axis.YP.rotationDegrees(yaw - 90));
                poseStack.translate(0.5, 0.5625, 0);
                living.setPose(Pose.SLEEPING);
            }
            if (guiAnim.hasPreview("swim") || guiAnim.hasPreview("swim_stand")) {
                living.setPose(Pose.SWIMMING);
            }
            if (guiAnim.hasPreview("sneak") || guiAnim.hasPreview("sneaking")) {
                living.setPose(Pose.CROUCHING);
            }
            if (guiAnim.hasPreview("sit")) {
                poseStack.translate(0, -0.5, 0);
            }
            if (guiAnim.hasPreview("ride")) {
                poseStack.translate(0, 0.85, 0);
            }
            if (guiAnim.hasPreview("ride_pig")) {
                poseStack.translate(0, 0.3125, 0);
            }
            if (guiAnim.hasPreview("boat")) {
                poseStack.translate(0, -0.45, 0);
            }
            try {
                renderExtraEntity(yaw, entity, partialTicks, poseStack, dispatcher, bufferSource);
            } catch (ExecutionException e) {
                throw new RuntimeException(e);
            }
            if (guiAnim.hasPreview("sleep")) {
                renderBed(pScale, pitch, yaw, bufferSource);
            }
            if (showGround) {
                renderGround(pScale, pitch, yaw, bufferSource);
            }
            bufferSource.endBatch();
            renderer.renderAnimatableEntity(entity, 0, partialTicks, poseStack, bufferSource, 0xf000f0);
        });
        bufferSource.endBatch();
        dispatcher.setRenderShadow(true);

        living.yBodyRot = yBodyRot;
        living.yBodyRotO = yBodyRotO;
        living.setYRot(yRot);
        living.yRotO = yRotO;
        living.setXRot(xRot);
        living.xRotO = xRotO;
        living.yHeadRotO = yHeadRotO;
        living.yHeadRot = yHeadRot;
        living.setPose(pose);

        viewStack.popPose();
        RenderSystem.applyModelViewMatrix();
        Lighting.setupFor3DItems();
        setRenderingInInventory(false);
    }

    private static void renderBed(float scale, float pitch, float yaw, MultiBufferSource.BufferSource bufferSource) {
        PoseStack poseStack = new PoseStack();
        poseStack.translate(0.0D, 0.0D, 1000.0D);
        poseStack.scale(scale, scale, scale);
        poseStack.translate(0, 0.8, 0);
        Quaternionf zp = Axis.ZP.rotationDegrees(180.0F);
        Quaternionf xp = Axis.XP.rotationDegrees(-10 + pitch);
        zp.mul(xp);
        poseStack.mulPose(zp);

        poseStack.mulPose(Axis.YP.rotationDegrees(yaw + 180));
        poseStack.translate(-0.5, 0, 0.5);
        Minecraft.getInstance().getBlockRenderer().renderSingleBlock(Blocks.RED_BED.defaultBlockState(), poseStack,
            bufferSource, 0xf000f0, OverlayTexture.NO_OVERLAY);
    }

    private static void renderGround(float scale, float pitch, float yaw, MultiBufferSource.BufferSource bufferSource) {
        PoseStack poseStack = new PoseStack();
        poseStack.translate(0.0D, 0.0D, 1000.0D);
        poseStack.scale(scale, scale, scale);
        poseStack.translate(0, 0.8, 0);
        Quaternionf zp = Axis.ZP.rotationDegrees(180.0F);
        Quaternionf xp = Axis.XP.rotationDegrees(-10 + pitch);
        zp.mul(xp);
        poseStack.mulPose(zp);

        poseStack.mulPose(Axis.YP.rotationDegrees(yaw));
        poseStack.translate(-1.5, -1, -2.5);
        for (int i = 0; i < 3; i++) {
            for (int j = 0; j < 3; j++) {
                poseStack.translate(0, 0, 1);
                Minecraft.getInstance().getBlockRenderer().renderSingleBlock(Blocks.GRASS_BLOCK.defaultBlockState(),
                    poseStack, bufferSource, 0xf000f0, OverlayTexture.NO_OVERLAY);
            }
            poseStack.translate(1, 0, -3);
        }
        poseStack.translate(-1, 1, 1);
        Minecraft.getInstance().getBlockRenderer().renderSingleBlock(Blocks.GRASS.defaultBlockState(), poseStack,
            bufferSource, 0xf000f0, OverlayTexture.NO_OVERLAY);
        poseStack.translate(0, 0, 1);
        Minecraft.getInstance().getBlockRenderer().renderSingleBlock(Blocks.RED_TULIP.defaultBlockState(), poseStack,
            bufferSource, 0xf000f0, OverlayTexture.NO_OVERLAY);
    }

    private static <TAnimatable extends AnimatableEntity<?> & IPreviewEntity> void renderExtraEntity(float yaw,
        TAnimatable animatableEntity, float partialTicks, PoseStack poseStack, EntityRenderDispatcher dispatcher,
        MultiBufferSource.BufferSource bufferSource) throws ExecutionException {
        if (Minecraft.getInstance().level == null) {
            return;
        }

        var player = animatableEntity.getEntity();
        var guiAnim = animatableEntity.getPreviewInfo();

        if (guiAnim.hasPreview("ride")) {
            Entity entity = AnimatableCacheUtil.ENTITIES_CACHE.get(EntityType.getKey(EntityType.HORSE),
                () -> EntityType.HORSE.create(player.level()));
            renderExtraEntity(yaw, player, poseStack, dispatcher, bufferSource, entity, partialTicks);
            return;
        }
        if (guiAnim.hasPreview("ride_pig")) {
            Entity entity = AnimatableCacheUtil.ENTITIES_CACHE.get(EntityType.getKey(EntityType.PIG),
                () -> EntityType.PIG.create(player.level()));
            renderExtraEntity(yaw, player, poseStack, dispatcher, bufferSource, entity, partialTicks);
            return;
        }
        if (guiAnim.hasPreview("boat")) {
            Entity entity = AnimatableCacheUtil.ENTITIES_CACHE.get(EntityType.getKey(EntityType.BOAT),
                () -> EntityType.BOAT.create(player.level()));
            renderExtraEntity(yaw, player, poseStack, dispatcher, bufferSource, entity, partialTicks);
            return;
        }
    }

    private static void renderExtraEntity(float yaw, Entity player, PoseStack poseStack,
        EntityRenderDispatcher dispatcher, MultiBufferSource.BufferSource bufferSource, Entity entity,
        float partialTicks) {
        poseStack.pushPose();
        poseStack.mulPose(Axis.YP.rotationDegrees(yaw));
        dispatcher.render(entity, 0, -entity.getPassengersRidingOffset() - player.getMyRidingOffset(), 0, 0,
            partialTicks, poseStack, bufferSource, 0xf000f0);
        poseStack.popPose();
    }

    public static <T extends LivingEntity, TAnimatable extends CustomHumanoidEntity<T>> void renderModelInGui(
        float pPosX, float pPosY, float pScale, float partialTicks, TAnimatable animatableEntity,
        GeoReplacedEntityRenderer<T, TAnimatable> renderer, boolean disableEquipments) {
        var input = GuiFrameInput.capture(animatableEntity.getEntity(), partialTicks, false, disableEquipments, false,
            false, 0);
        renderWithGuiModelState(pPosX, pPosY, pScale, input, (pose, buffer) -> renderer
            .renderAnimatableEntity(animatableEntity, 0, input.partialTick(), pose, buffer, 0xf000f0));
    }

    public static <T extends LivingEntity, TAnimatable extends CustomHumanoidEntity<T>> void renderModelInGuiForCapture(
        float posX, float posY, float scale, TAnimatable entity, GeoReplacedEntityRenderer<T, TAnimatable> renderer,
        Runnable onModelOutput) {
        var input = GuiFrameInput.capture(entity.getEntity(), 0, false, true, false, false, 0);
        renderWithGuiModelState(posX, posY, scale, input, (pose, buffer) -> renderer
            .renderAnimatableEntityForCapture(entity, input.partialTick(), pose, buffer, 0xf000f0, onModelOutput));
    }

    public static <T extends LivingEntity, TAnimatable extends CustomHumanoidEntity<T>> void renderPreparedModelInGui(
        float posX, float posY, float scale, TAnimatable entity, GeoReplacedEntityRenderer<T, TAnimatable> renderer,
        GuiFrameInput input, GeoRenderData data) {
        renderWithGuiModelState(posX, posY, scale, input, (pose, buffer) -> renderer.renderPreparedReplacement(entity,
            data, null, 0, input.partialTick(), pose, buffer, 0xf000f0, () -> {
            }));
    }

    private static void renderWithGuiModelState(float posX, float posY, float scale, GuiFrameInput input,
        BiConsumer<PoseStack, MultiBufferSource> draw) {
        setRenderingInInventory(true);
        try {
            renderModelInGuiStateful(posX, posY, scale, input, draw);
        } finally {
            setRenderingInInventory(false);
        }
    }

    private static void renderModelInGuiStateful(float posX, float posY, float scale, GuiFrameInput input,
        BiConsumer<PoseStack, MultiBufferSource> draw) {
        var viewStack = RenderSystem.getModelViewStack();
        EntityRenderDispatcher dispatcher = null;
        MultiBufferSource.BufferSource bufferSource = null;
        boolean viewPushed = false;
        boolean shadowDisabled = false;
        var applied = input.apply();
        Throwable primary = null;
        try {
            viewStack.pushPose();
            viewPushed = true;
            viewStack.translate(posX, posY, 1050.0D);
            viewStack.scale(1.0F, 1.0F, -1.0F);
            RenderSystem.applyModelViewMatrix();

            var poseStack = new PoseStack();
            poseStack.translate(0.0D, input.disableRotation() ? 5.5 : 0, 1000.0D);
            poseStack.scale(scale, scale, scale);
            var zp = Axis.ZP.rotationDegrees(180.0F);
            var xp = Axis.XP.rotationDegrees(input.disableRotation() ? 0 : -10);
            zp.mul(xp);
            poseStack.mulPose(zp);
            poseStack.mulPose(Axis.YP.rotationDegrees(input.vehicleRotation()));

            Lighting.setupForEntityInInventory();
            dispatcher = Minecraft.getInstance().getEntityRenderDispatcher();
            xp.conjugate();
            dispatcher.overrideCameraOrientation(xp);
            dispatcher.setRenderShadow(false);
            shadowDisabled = true;
            bufferSource = Minecraft.getInstance().renderBuffers().bufferSource();
            var drawBuffer = bufferSource;
            RenderSystem.runAsFancy(() -> draw.accept(poseStack, drawBuffer));
        } catch (RuntimeException | Error failure) {
            primary = failure;
            throw failure;
        } finally {
            Throwable failure = primary;
            try {
                if (bufferSource != null)
                    bufferSource.endBatch();
            } catch (Throwable error) {
                failure = com.elfmcys.ysm.client.gui.GuiFrameTasks.append(failure, error);
            }
            try {
                if (shadowDisabled)
                    dispatcher.setRenderShadow(true);
            } catch (Throwable error) {
                failure = com.elfmcys.ysm.client.gui.GuiFrameTasks.append(failure, error);
            }
            try {
                applied.close();
            } catch (Throwable error) {
                failure = com.elfmcys.ysm.client.gui.GuiFrameTasks.append(failure, error);
            }
            try {
                if (viewPushed) {
                    viewStack.popPose();
                    RenderSystem.applyModelViewMatrix();
                }
            } catch (Throwable error) {
                failure = com.elfmcys.ysm.client.gui.GuiFrameTasks.append(failure, error);
            }
            try {
                Lighting.setupFor3DItems();
            } catch (Throwable error) {
                failure = com.elfmcys.ysm.client.gui.GuiFrameTasks.append(failure, error);
            }
            if (failure != primary) {
                if (failure instanceof Error error)
                    throw error;
                if (failure instanceof RuntimeException error)
                    throw error;
            }
        }
    }

    public static void renderExtraPlayerEntity(GuiGraphics pGuiGraphics, LocalPlayer player, double posX, double posY,
        float scale, float yawOffset, int z, float partialTicks) {
        RenderUtil.setRenderingInPaperDoll(true);
        PoseStack viewStack = RenderSystem.getModelViewStack();
        viewStack.pushPose();
        viewStack.translate(posX + scale * 0.5, posY + scale * 2, 0);
        viewStack.scale(1, 1, -1);
        RenderSystem.applyModelViewMatrix();
        pGuiGraphics.pose().pushPose();
        pGuiGraphics.pose().translate(0, 0, -z);
        pGuiGraphics.pose().scale(scale, scale, scale);
        Quaternionf zRot = Axis.ZP.rotationDegrees(180.1F);
        Quaternionf yRot =
            Axis.YP.rotationDegrees(Mth.lerp(partialTicks, player.yBodyRotO, player.yBodyRot) + yawOffset - 180);
        zRot.mul(yRot);
        pGuiGraphics.pose().mulPose(zRot);
        Lighting.setupForEntityInInventory();
        EntityRenderDispatcher renderDispatcher = Minecraft.getInstance().getEntityRenderDispatcher();
        yRot.conjugate();
        renderDispatcher.overrideCameraOrientation(yRot);
        renderDispatcher.setRenderShadow(false);
        RenderSystem.runAsFancy(() -> renderDispatcher.render(player, 0, 0, 0.0D, 0.0F, partialTicks,
            pGuiGraphics.pose(), pGuiGraphics.bufferSource(), 15728880));
        pGuiGraphics.flush();
        renderDispatcher.setRenderShadow(true);
        pGuiGraphics.pose().popPose();
        viewStack.popPose();
        RenderSystem.applyModelViewMatrix();
        Lighting.setupFor3DItems();
        RenderUtil.setRenderingInPaperDoll(false);
    }
}
