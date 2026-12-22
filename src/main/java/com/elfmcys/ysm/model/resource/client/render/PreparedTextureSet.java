package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.model.resource.client.ModelResourceFailureGate;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailures;
import com.elfmcys.ysm.client.texture.CustomPBRTextureSet;
import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.TextureTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.schema.file.PBRImageSources;
import com.elfmcys.ysm.natives.image.ImageSource;
import com.mojang.blaze3d.platform.NativeImage;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** One candidate's decoded model texture set before host publication. */
final class PreparedTextureSet implements BakedModelCache.TexturePixelsSupplier, AutoCloseable {
    private final PBRImageSources sources;
    private final ModelResourceFailureGate uvFailure;
    private final ModelResourceFailureGate normalFailure;
    private final ModelResourceFailureGate specularFailure;
    private final Decoder decoder;
    private final TraceContext trace;
    private final String resourcePrefix;
    private final int modelEdge;
    private NativeImage uv;
    private NativeImage normal;
    private NativeImage specular;
    private boolean transferred;

    PreparedTextureSet(PBRImageSources sources, String resourcePrefix, ModelResourceFailures failures, String modelPath,
        int modelEdge) {
        this(sources, resourcePrefix, failures, modelPath, modelEdge, PreparedTextureSet::decodeSource);
    }

    PreparedTextureSet(PBRImageSources sources, String resourcePrefix, ModelResourceFailures failures, String modelPath,
        int modelEdge, Decoder decoder) {
        this.modelEdge = modelEdge;
        this.sources = Objects.requireNonNull(sources, "sources");
        trace = ResourceTrace.current();
        // A rename changes the label, never the component failure key.
        this.resourcePrefix = modelPath + " / " + resourcePrefix;
        Objects.requireNonNull(failures, "failures");
        uvFailure = failures.texture(resourcePrefix + "uv");
        normalFailure = failures.texture(resourcePrefix + "normal");
        specularFailure = failures.texture(resourcePrefix + "specular");
        this.decoder = Objects.requireNonNull(decoder, "decoder");
    }

    @Override
    public NativeImage get() throws IOException {
        requireOwned();
        if (uv == null) {
            uv = decode(sources.uv(), uvFailure, "uv");
        }
        return uv;
    }

    void prepare(BooleanSupplier cancelled) throws IOException {
        requireActive(cancelled);
        get();
        requireActive(cancelled);
        if (sources.normal() != null) {
            normal = decode(sources.normal(), normalFailure, "normal");
            requireActive(cancelled);
        }
        if (sources.specular() != null) {
            specular = decode(sources.specular(), specularFailure, "specular");
            requireActive(cancelled);
        }
    }

    String baseIdentity() {
        return resourcePrefix + "uv";
    }

    CustomPBRTextureSet transfer() {
        requireOwned();
        if (uv == null || (sources.normal() != null && normal == null)
            || (sources.specular() != null && specular == null)) {
            throw new IllegalStateException("Model texture set is not completely prepared");
        }
        var result = new CustomPBRTextureSet(sources, uv, normal, specular, uvFailure, normalFailure, specularFailure,
            trace, resourcePrefix, modelEdge);
        uv = null;
        normal = null;
        specular = null;
        transferred = true;
        return result;
    }

    private NativeImage decode(ImageSource source, ModelResourceFailureGate failureGate, String component)
        throws IOException {
        var previous = failureGate.failure().orElse(null);
        if (previous != null) {
            throw AssetLoadException.content("Model texture component previously failed: " + component, previous);
        }
        try {
            var decoded = decoder.decode(source);
            if (trace.enabled(TraceCategory.RESOURCE))
                TextureTrace.COLD_DECODE.report(trace, resourcePrefix + component);
            return decoded;
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (IOException | RuntimeException error) {
            failureGate.fail(error);
            throw AssetLoadException.content("Failed to decode texture " + component, error);
        } catch (Error error) {
            TextureTrace.decodeFailed(trace, resourcePrefix + component, error);
            throw error;
        }
    }

    private static NativeImage decodeSource(ImageSource source) throws IOException {
        try (var image = source.open()) {
            return image.decode();
        }
    }

    private void requireOwned() {
        if (transferred) {
            throw new IllegalStateException("Prepared model texture set was already transferred");
        }
    }

    private static void requireActive(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean()) {
            throw new CancellationException("Model texture preparation was cancelled");
        }
    }

    @Override
    public void close() {
        close(uv, "uv");
        close(normal, "normal");
        close(specular, "specular");
        uv = null;
        normal = null;
        specular = null;
    }

    private void close(NativeImage image, String component) {
        if (image != null) {
            image.close();
            if (trace.enabled(TraceCategory.RESOURCE))
                TextureTrace.IMAGE_FREED.report(trace, resourcePrefix + component);
        }
    }

    @FunctionalInterface
    interface Decoder {
        NativeImage decode(ImageSource source) throws IOException;
    }
}
