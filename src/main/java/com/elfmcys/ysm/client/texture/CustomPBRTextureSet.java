package com.elfmcys.ysm.client.texture;

import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TextureTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.format.schema.file.PBRImageSources;
import com.elfmcys.ysm.info.type.PBRTextureType;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailureGate;
import com.elfmcys.ysm.natives.image.ImageSource;
import com.elfmcys.ysm.util.ResourceDiagnostics;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.platform.TextureUtil;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.server.packs.resources.ResourceManager;
import org.jetbrains.annotations.Nullable;

/** Target-bound texture objects whose loads complete synchronously on the render owner. */
public final class CustomPBRTextureSet extends ResourceTexture implements PBRTextureSet {
    private final ImageSource source;
    private final ModelResourceFailureGate failureGate;
    private final TextureIO textureIO;
    private final @Nullable ComponentTexture normal;
    private final @Nullable ComponentTexture specular;
    private final Map<PBRTextureType, AbstractTexture> pbrTextures;
    private NativeImage prepared;
    private boolean failedLoad;

    public CustomPBRTextureSet(PBRImageSources sources, NativeImage uv, @Nullable NativeImage normal,
        @Nullable NativeImage specular, ModelResourceFailureGate uvFailure, ModelResourceFailureGate normalFailure,
        ModelResourceFailureGate specularFailure) {
        this(sources, uv, normal, specular, uvFailure, normalFailure, specularFailure, TextureIO.PRODUCTION);
    }

    public CustomPBRTextureSet(PBRImageSources sources, NativeImage uv, @Nullable NativeImage normal,
        @Nullable NativeImage specular, ModelResourceFailureGate uvFailure, ModelResourceFailureGate normalFailure,
        ModelResourceFailureGate specularFailure, TraceContext trace, String resourcePrefix) {
        this(sources, uv, normal, specular, uvFailure, normalFailure, specularFailure, TextureIO.PRODUCTION, trace,
            resourcePrefix);
    }

    CustomPBRTextureSet(PBRImageSources sources, NativeImage uv, @Nullable NativeImage normal,
        @Nullable NativeImage specular, ModelResourceFailureGate uvFailure, ModelResourceFailureGate normalFailure,
        ModelResourceFailureGate specularFailure, TextureIO textureIO) {
        this(sources, uv, normal, specular, uvFailure, normalFailure, specularFailure, textureIO,
            ResourceTrace.current(), "model-texture/");
    }

    private CustomPBRTextureSet(PBRImageSources sources, NativeImage uv, @Nullable NativeImage normal,
        @Nullable NativeImage specular, ModelResourceFailureGate uvFailure, ModelResourceFailureGate normalFailure,
        ModelResourceFailureGate specularFailure, TextureIO textureIO, TraceContext trace, String resourcePrefix) {
        super(trace, resourcePrefix + "uv");
        Objects.requireNonNull(sources, "sources");
        source = sources.uv();
        prepared = Objects.requireNonNull(uv, "uv");
        failureGate = Objects.requireNonNull(uvFailure, "uvFailure");
        this.textureIO = Objects.requireNonNull(textureIO, "textureIO");
        this.normal = sources.normal() == null ? null
            : new ComponentTexture(sources.normal(), Objects.requireNonNull(normal, "normal"),
                Objects.requireNonNull(normalFailure, "normalFailure"), textureIO, trace, resourcePrefix + "normal");
        this.specular = sources.specular() == null ? null
            : new ComponentTexture(sources.specular(), Objects.requireNonNull(specular, "specular"),
                Objects.requireNonNull(specularFailure, "specularFailure"), textureIO, trace,
                resourcePrefix + "specular");
        var textures = new EnumMap<PBRTextureType, AbstractTexture>(PBRTextureType.class);
        if (this.normal != null) {
            textures.put(PBRTextureType.NORMAL, this.normal);
        }
        if (this.specular != null) {
            textures.put(PBRTextureType.SPECULAR, this.specular);
        }
        pbrTextures = Collections.unmodifiableMap(textures);
    }

    @Override
    public void load(ResourceManager resourceManager) throws IOException {
        var pixels = prepared;
        prepared = null;
        try {
            load(source, pixels, failureGate, this, textureIO);
        } catch (IOException failure) {
            failedLoad = true;
            if (pixels == null)
                throw failure;
            // TextureManager would otherwise install its shared missing texture under this candidate's name.
            throw new UncheckedIOException(failure);
        } catch (RuntimeException | Error failure) {
            failedLoad = true;
            throw failure;
        }
    }

    public void loadPbr(ResourceManager resourceManager) throws IOException {
        try {
            if (normal != null) {
                normal.load(resourceManager);
            }
            if (specular != null) {
                specular.load(resourceManager);
            }
        } catch (IOException | RuntimeException | Error failure) {
            failedLoad = true;
            throw failure;
        }
    }

    public boolean failedLoad() {
        return failedLoad;
    }

    public @Nullable AbstractTexture getNormal() {
        return normal;
    }

    public @Nullable AbstractTexture getSpecular() {
        return specular;
    }

    @Override
    public Map<PBRTextureType, ? extends AbstractTexture> getPBRTextures() {
        return pbrTextures;
    }

    /** Releases objects that have not crossed a validated host ownership boundary. */
    public void closeUnregistered() {
        closeUnregistered(List.of());
    }

    public void closeUnregistered(Collection<? extends AbstractTexture> hostOwned) {
        Throwable failure = null;
        for (var texture : new AbstractTexture[] {normal, specular, this}) {
            if (texture == null || hostOwned.contains(texture))
                continue;
            try {
                texture.close();
            } catch (RuntimeException | Error next) {
                failure = appendFailure(failure, next);
            }
            try {
                texture.releaseId();
            } catch (RuntimeException | Error next) {
                failure = appendFailure(failure, next);
            }
        }
        if (failure instanceof RuntimeException error)
            throw error;
        if (failure instanceof Error error)
            throw error;
    }

    private static Throwable appendFailure(Throwable failure, Throwable next) {
        if (failure == null)
            return next;
        if (failure != next)
            failure.addSuppressed(next);
        return failure;
    }

    @Override
    public void close() {
        prepared = close(prepared, textureIO, this);
        super.close();
    }

    private static void load(ImageSource source, NativeImage prepared, ModelResourceFailureGate failureGate,
        ResourceTexture texture, TextureIO textureIO) throws IOException {
        var previous = failureGate.failure().orElse(null);
        if (previous != null) {
            var failure = new IOException("Model texture component previously failed", previous);
            try {
                close(prepared, textureIO, texture);
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
        NativeImage pixels = prepared;
        boolean uploading = prepared != null;
        try (var ignored = StorageTrace.use(texture.trace)) {
            if (pixels == null) {
                try (var image = source.open()) {
                    pixels = image.decode();
                }
                texture.report(TextureTrace.RELOAD_DECODE);
            }
            uploading = true;
            textureIO.upload(texture, pixels);
            texture.report(TextureTrace.UPLOADED);
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (IOException | RuntimeException | Error error) {
            if (!(error instanceof Error)) {
                failureGate.fail(error);
            }
            if (uploading)
                TextureTrace.Failure.UPLOAD.report(texture.trace, texture.identity, error);
            else
                TextureTrace.decodeFailed(texture.trace, texture.identity, error);
            throw error;
        } finally {
            close(pixels, textureIO, texture);
        }
    }

    private static NativeImage close(NativeImage image, TextureIO textureIO, ResourceTexture texture) {
        if (image != null) {
            textureIO.close(image);
            texture.report(TextureTrace.IMAGE_FREED);
        }
        return null;
    }

    @FunctionalInterface
    interface TextureIO {
        TextureIO PRODUCTION = (texture, pixels) -> {
            TextureUtil.prepareImage(texture.getId(), 0, pixels.getWidth(), pixels.getHeight());
            pixels.upload(0, 0, 0, 0, 0, pixels.getWidth(), pixels.getHeight(), false, false, false, false);
        };

        void upload(AbstractTexture texture, NativeImage pixels);

        default void close(NativeImage pixels) {
            pixels.close();
        }
    }

    private static final class ComponentTexture extends ResourceTexture {
        private final ImageSource source;
        private final ModelResourceFailureGate failureGate;
        private final TextureIO textureIO;
        private NativeImage prepared;

        private ComponentTexture(ImageSource source, NativeImage prepared, ModelResourceFailureGate failureGate,
            TextureIO textureIO, TraceContext trace, String identity) {
            super(trace, identity);
            this.source = source;
            this.prepared = prepared;
            this.failureGate = failureGate;
            this.textureIO = textureIO;
        }

        @Override
        public void load(ResourceManager resourceManager) throws IOException {
            var pixels = prepared;
            prepared = null;
            CustomPBRTextureSet.load(source, pixels, failureGate, this, textureIO);
        }

        @Override
        public void close() {
            prepared = CustomPBRTextureSet.close(prepared, textureIO, this);
            super.close();
            if (ResourceDiagnostics.untrack(ResourceDiagnostics.Kind.TEXTURE, this) != null) {
                report(TextureTrace.HOST_CLOSED);
            }
        }
    }
}
