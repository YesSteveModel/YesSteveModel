package com.elfmcys.ysm.client.gui;

import com.elfmcys.ysm.client.event.RegisterEntityRenderersEvent;
import com.elfmcys.ysm.client.animation.AnimationRegister;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.util.RenderUtil;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.TextureUtil;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexSorting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.GameRenderer;
import org.apache.commons.lang3.mutable.MutableBoolean;
import org.joml.Matrix4f;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;

import java.util.function.Function;

/** Draws one already-published player target into a private host framebuffer. */
public final class PreviewRenderHost {
    public static final int WIDTH = 156;
    public static final int HEIGHT = 270;
    private static final float GUI_SCALE = 3.0F;
    private static final int CARD_SCALE = 2;

    private PreviewRenderHost() {}

    public static NativeImage render(ResourceRequest request, ResourceLease lease) {
        RenderSystem.assertOnRenderThread();
        var acquired = lease.poll();
        if (!(acquired instanceof AcquireResult.Ready ready)) {
            throw new IllegalArgumentException("Preview rendering requires a ready target");
        }
        var target = ready.target();
        if (target.playerResources() == null) {
            throw new IllegalArgumentException("Preview rendering requires a player target");
        }

        var entity = new CustomGuiPlayerEntity();
        try {
            entity.installPreviewResource(request, new BorrowedTargetLease(request, target));
            entity.getPreviewInfo().setPreview(AnimationRegister.IDLE);
            entity.getPreviewInfo().setHover(AnimationRegister.EMPTY);
            entity.getPreviewInfo().setFocus(AnimationRegister.EMPTY);
            return capture(WIDTH, HEIGHT, GUI_SCALE, 0, targetBuffer -> {
                RenderUtil.renderModelInGui(WIDTH / GUI_SCALE / 2.0F, HEIGHT / GUI_SCALE / 2.0F + 20.0F, 30.0F,
                    Minecraft.getInstance().getFrameTime(), entity, RegisterEntityRenderersEvent.getPlayerRenderer(),
                    true);
                return readPixels(targetBuffer);
            });
        } finally {
            entity.retire();
        }
    }

    static @Nullable Image renderTextureCard(CustomGuiPlayerEntity entity, int width, int height, int background) {
        return capture(width * CARD_SCALE, height * CARD_SCALE, CARD_SCALE, background, target -> {
            var drawn = new MutableBoolean();
            // Preserve the legacy margin below the entity origin.
            RenderUtil.renderModelInGuiForCapture(width / 2.0F, height - 7.0F, 35.0F, entity,
                RegisterEntityRenderersEvent.getPlayerRenderer(), drawn::setTrue);
            return drawn.isTrue() ? copyColor(target) : null;
        });
    }

    private static <T extends AutoCloseable> T capture(int width, int height, float scale, int background,
        Function<TextureTarget, T> draw) {
        RenderSystem.assertOnRenderThread();
        int previousDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int previousRead = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
        var viewport = new int[4];
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        var scissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST) ? new int[4] : null;
        if (scissor != null)
            GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, scissor);
        var previousProjection = new Matrix4f(RenderSystem.getProjectionMatrix());
        VertexSorting previousSorting = RenderSystem.getVertexSorting();
        var modelView = RenderSystem.getModelViewStack();
        TextureTarget offscreen = null;
        T result = null;
        Throwable failure = null;
        modelView.pushPose();
        try {
            // A screen's clip rectangle belongs to its own framebuffer coordinates.
            if (scissor != null)
                RenderSystem.disableScissor();
            modelView.setIdentity();
            // GUI model transforms assume a camera at Z=-2000 within the 1000..3000 depth range.
            modelView.translate(0.0D, 0.0D, -2_000.0D);
            RenderSystem.applyModelViewMatrix();
            RenderSystem.setProjectionMatrix(
                new Matrix4f().setOrtho(0.0F, width / scale, height / scale, 0.0F, 1_000.0F, 3_000.0F),
                VertexSorting.ORTHOGRAPHIC_Z);

            offscreen = new TextureTarget(width, height, true, Minecraft.ON_OSX);
            offscreen.setClearColor((background >> 16 & 0xff) / 255.0F, (background >> 8 & 0xff) / 255.0F,
                (background & 0xff) / 255.0F, (background >>> 24) / 255.0F);
            offscreen.clear(Minecraft.ON_OSX);
            offscreen.bindWrite(true);
            result = draw.apply(offscreen);
        } catch (RuntimeException | Error error) {
            failure = error;
        } finally {
            if (offscreen != null) {
                try {
                    offscreen.destroyBuffers();
                } catch (RuntimeException | Error error) {
                    failure = GuiFrameTasks.append(failure, error);
                }
            }
            try {
                GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, previousDraw);
                GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, previousRead);
                RenderSystem.viewport(viewport[0], viewport[1], viewport[2], viewport[3]);
                if (scissor != null)
                    RenderSystem.enableScissor(scissor[0], scissor[1], scissor[2], scissor[3]);
                else
                    RenderSystem.disableScissor();
            } catch (RuntimeException | Error error) {
                failure = GuiFrameTasks.append(failure, error);
            }
            try {
                RenderSystem.setProjectionMatrix(previousProjection, previousSorting);
            } catch (RuntimeException | Error error) {
                failure = GuiFrameTasks.append(failure, error);
            }
            try {
                modelView.popPose();
                RenderSystem.applyModelViewMatrix();
            } catch (RuntimeException | Error error) {
                failure = GuiFrameTasks.append(failure, error);
            }
            if (failure != null && result != null) {
                try {
                    result.close();
                } catch (Exception | Error error) {
                    failure = GuiFrameTasks.append(failure, error);
                }
            }
        }
        if (failure instanceof Error error)
            throw error;
        if (failure != null)
            throw (RuntimeException)failure;
        return result;
    }

    private static NativeImage readPixels(TextureTarget target) {
        var pixels = new NativeImage(WIDTH, HEIGHT, false);
        try {
            RenderSystem.bindTexture(target.getColorTextureId());
            // Vanilla screenshot readback discards alpha, including the transparent clear color.
            pixels.downloadTexture(0, false);
            pixels.flipY();
            return pixels;
        } catch (RuntimeException | Error failure) {
            pixels.close();
            throw failure;
        }
    }

    private static Image copyColor(TextureTarget target) {
        int texture = TextureUtil.generateTextureId();
        try {
            TextureUtil.prepareImage(texture, 0, target.width, target.height);
            RenderSystem.bindTexture(texture);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            // Keep only the color on the GPU, so the card can outlive the capture framebuffer.
            target.bindWrite(false);
            GL11.glCopyTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, 0, 0, target.width, target.height);
            return new Image(texture);
        } catch (RuntimeException | Error failure) {
            TextureUtil.releaseTextureId(texture);
            throw failure;
        }
    }

    public static final class Image implements AutoCloseable {
        private int texture;

        private Image(int texture) {
            this.texture = texture;
        }

        public void draw(GuiGraphics graphics, int x, int y, int width, int height) {
            if (texture == 0)
                return;
            graphics.flush();
            RenderSystem.setShader(GameRenderer::getPositionTexShader);
            RenderSystem.setShaderTexture(0, texture);
            var pose = graphics.pose().last().pose();
            var vertices = Tesselator.getInstance().getBuilder();
            vertices.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_TEX);
            // Offscreen color has its origin at the bottom left.
            vertices.vertex(pose, x, y, 0).uv(0, 1).endVertex();
            vertices.vertex(pose, x, y + height, 0).uv(0, 0).endVertex();
            vertices.vertex(pose, x + width, y + height, 0).uv(1, 0).endVertex();
            vertices.vertex(pose, x + width, y, 0).uv(1, 1).endVertex();
            BufferUploader.drawWithShader(vertices.end());
        }

        @Override
        public void close() {
            int image = texture;
            texture = 0;
            if (image != 0)
                TextureUtil.releaseTextureId(image);
        }
    }

    private record BorrowedTargetLease(ResourceRequest request, ModelRenderTarget target) implements ResourceLease {
        @Override
        public ModelResourcePurpose purpose() {
            return request.purpose();
        }

        @Override
        public AcquireResult poll() {
            return new AcquireResult.Ready(target);
        }

        @Override
        public boolean isCurrent(ResourceRequest candidate) {
            return request.equals(candidate);
        }

        @Override
        public void cancelPending() {}

        @Override
        public void close() {}
    }
}
