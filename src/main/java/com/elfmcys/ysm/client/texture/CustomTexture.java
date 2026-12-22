package com.elfmcys.ysm.client.texture;

import com.elfmcys.ysm.client.ClientTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TextureTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.natives.image.ImageSource;
import com.elfmcys.ysm.model.storage.PreviewPixels;
import com.mojang.blaze3d.platform.GlStateManager;
import org.lwjgl.opengl.GL11;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.TextureUtil;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.server.packs.resources.ResourceManager;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.Optional;

public class CustomTexture extends ResourceTexture {
    private final ImageSource source;
    private final Decoder decoder;
    private final Uploader uploader;
    private @Nullable Throwable failure;
    private PreviewPixels prepared;
    private final java.util.function.BiConsumer<CustomTexture, PreviewPixels> preparedUploader;
    private boolean closed;
    private Runnable invalidated = () -> {
    };
    private boolean loaded;

    public CustomTexture(ImageSource source) {
        this(source, CustomTexture::decode, CustomTexture::upload);
    }

    CustomTexture(ImageSource source, Decoder decoder, Uploader uploader) {
        super(ClientTrace.context(), source);
        this.source = Objects.requireNonNull(source, "source");
        this.decoder = Objects.requireNonNull(decoder, "decoder");
        this.uploader = Objects.requireNonNull(uploader, "uploader");
        this.preparedUploader = null;
    }

    public CustomTexture(PreviewPixels pixels) {
        this(pixels, CustomTexture::uploadPrepared, ClientTrace.context(), pixels);
    }

    public CustomTexture(PreviewPixels pixels, TraceContext trace, Object identity) {
        this(pixels, CustomTexture::uploadPrepared, trace, identity);
    }

    CustomTexture(PreviewPixels pixels, java.util.function.BiConsumer<CustomTexture, PreviewPixels> uploader) {
        this(pixels, uploader, ClientTrace.context(), pixels);
    }

    private CustomTexture(PreviewPixels pixels, java.util.function.BiConsumer<CustomTexture, PreviewPixels> uploader,
        TraceContext trace, Object identity) {
        super(trace, identity);
        this.source = null;
        this.decoder = null;
        this.uploader = null;
        this.preparedUploader = Objects.requireNonNull(uploader, "uploader");
        this.prepared = pixels.acquire();
    }

    @Override
    public void load(ResourceManager resourceManager) {
        loadPixels();
    }

    @Override
    void loadPixels() {
        RenderSystem.assertOnRenderThreadOrInit();
        if (closed || failure != null) {
            return;
        }
        beginUpload();
        if (loaded && prepared == null)
            invalidated.run();
        loaded = true;
        boolean uploading = prepared != null;
        try (var ignored = StorageTrace.use(trace)) {
            if (prepared != null) {
                preparedUploader.accept(this, prepared);
            } else {
                try (var pixels = decoder.decode(source)) {
                    report(TextureTrace.COLD_DECODE);
                    uploading = true;
                    uploader.upload(this, pixels);
                }
                report(TextureTrace.IMAGE_FREED);
            }
            report(TextureTrace.UPLOADED);
        } catch (Exception | Error error) {
            failure = error;
            if (uploading)
                TextureTrace.Failure.UPLOAD.report(trace, identity, error);
            else
                TextureTrace.decodeFailed(trace, identity, error);
            try {
                invalidated.run();
            } finally {
                releasePrepared();
            }
            if (error instanceof Error fatal)
                throw fatal;
        }
    }

    private static NativeImage decode(ImageSource source) throws Exception {
        try (var image = source.open()) {
            return image.decode();
        }
    }

    private static void upload(CustomTexture texture, NativeImage img) {
        TextureUtil.prepareImage(texture.getId(), 0, img.getWidth(), img.getHeight());
        img.upload(0, 0, 0, 0, 0, img.getWidth(), img.getHeight(), false, false, false, false);
    }

    private static void uploadPrepared(CustomTexture texture, PreviewPixels pixels) {
        texture.setFilter(false, false);
        TextureUtil.prepareImage(texture.getId(), 0, pixels.width(), pixels.height());
        GlStateManager._pixelStore(GL11.GL_UNPACK_ROW_LENGTH, 0);
        GlStateManager._pixelStore(GL11.GL_UNPACK_SKIP_PIXELS, 0);
        GlStateManager._pixelStore(GL11.GL_UNPACK_SKIP_ROWS, 0);
        GlStateManager._pixelStore(GL11.GL_UNPACK_ALIGNMENT, 4);
        pixels.borrow(data -> GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, pixels.width(), pixels.height(),
            GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, data));
    }

    @Override
    public void close() {
        if (closed)
            return;
        closed = true;
        try {
            invalidated.run();
        } finally {
            try {
                releasePrepared();
            } finally {
                super.close();
            }
        }
    }

    private void releasePrepared() {
        var closing = prepared;
        prepared = null;
        if (closing != null)
            closing.close();
    }

    void onInvalidated(Runnable listener) {
        invalidated = Objects.requireNonNull(listener);
    }

    public Optional<Throwable> failure() {
        return Optional.ofNullable(failure);
    }

    @FunctionalInterface
    interface Decoder {
        NativeImage decode(ImageSource source) throws Exception;
    }

    @FunctionalInterface
    interface Uploader {
        void upload(CustomTexture texture, NativeImage image);
    }
}
