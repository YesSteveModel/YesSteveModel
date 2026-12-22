package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.compat.IrisCompat;
import com.elfmcys.ysm.client.texture.CustomPBRTextureSet;
import org.jetbrains.annotations.Nullable;
import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.TextureTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

@FunctionalInterface
interface HostTexturePublisher {
    PublishedTextureBinding publish(PreparedTextureSet prepared) throws Exception;

    static HostTexturePublisher production() {
        return MinecraftHostTexturePublisher.INSTANCE;
    }

    final class PublishedTextureBinding implements AutoCloseable {
        private final ResourceLocation base;
        private final TextureManager textureManager;
        private final Object identity;
        private final CustomPBRTextureSet texture;
        private final TraceContext trace = ResourceTrace.current();
        private final AtomicBoolean released = new AtomicBoolean();

        PublishedTextureBinding(ResourceLocation base, TextureManager textureManager) {
            this(base, textureManager, base, null);
        }

        PublishedTextureBinding(ResourceLocation base, TextureManager textureManager, Object identity,
            @Nullable CustomPBRTextureSet texture) {
            this.base = Objects.requireNonNull(base, "base");
            this.textureManager = Objects.requireNonNull(textureManager, "textureManager");
            this.identity = identity;
            this.texture = texture;
        }

        @Nullable
        BaseTexture capture() {
            if (texture == null || textureManager.getTexture(base, null) != texture)
                return null;
            long revision = texture.revision();
            return () -> !released.get() && textureManager.getTexture(base, null) == texture
                ? texture.publishedId(revision) : 0;
        }

        ResourceLocation base() {
            return base;
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                TextureTrace.RETIRED.report(trace, identity);
                textureManager.release(base);
            }
        }
    }
}

final class MinecraftHostTexturePublisher implements HostTexturePublisher {
    static final MinecraftHostTexturePublisher INSTANCE = new MinecraftHostTexturePublisher();
    private long nextId;

    private MinecraftHostTexturePublisher() {}

    @Override
    public PublishedTextureBinding publish(PreparedTextureSet prepared) {
        RenderSystem.assertOnRenderThread();
        var manager = Minecraft.getInstance().getTextureManager();
        var base = nextId();
        var hostOwned = new ArrayList<AbstractTexture>(3);
        var texture = prepared.transfer();
        try {
            manager.register(base, texture);
            if (manager.getTexture(base, null) != texture) {
                throw new IllegalStateException("Host substituted model texture mapping: " + base);
            }
            hostOwned.add(texture);
            if (IrisCompat.isInstalled()) {
                IrisCompat.requirePbrTextures(texture, hostOwned::add);
            }
            texture.report(TextureTrace.PUBLISHED);
            return new PublishedTextureBinding(base, manager, prepared.baseIdentity(), texture);
        } catch (RuntimeException | Error failure) {
            if (!(failure instanceof CancellationException) && !texture.failedLoad())
                TextureTrace.Failure.REGISTER.report(ResourceTrace.current(), prepared.baseIdentity(), failure);
            try {
                var registered = manager.getTexture(base, null);
                if (registered == texture && !hostOwned.contains(texture)) {
                    hostOwned.add(texture);
                }
                if (registered != null) {
                    manager.release(base);
                }
            } catch (RuntimeException | Error cleanupFailure) {
                if (cleanupFailure != failure)
                    failure.addSuppressed(cleanupFailure);
            }
            try {
                texture.closeUnregistered(hostOwned);
            } catch (RuntimeException | Error cleanupFailure) {
                if (cleanupFailure != failure)
                    failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    @SuppressWarnings("removal")
    private ResourceLocation nextId() {
        return new ResourceLocation(YesSteveModel.MOD_ID, "model-textures/" + ++nextId + "/base");
    }
}
