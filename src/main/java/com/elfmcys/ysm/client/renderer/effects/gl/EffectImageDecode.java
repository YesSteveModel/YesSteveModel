package com.elfmcys.ysm.client.renderer.effects.gl;

import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.natives.image.ImageSource;
import java.io.IOException;
import java.util.concurrent.CancellationException;

/** Encoded bytes outlive the target. A cancelled decoder still owns its reservation until it stops writing. */
final class EffectImageDecode extends EffectPreparation.Job {
    private final ImageSource source;
    NativeStorage pixels;
    boolean failed;

    EffectImageDecode(ImageSource source) {
        this.source = source;
    }

    @Override
    void prepare() {
        try (var encoded = source.open()) {
            pixels = encoded.decodeToBuffer();
        } catch (CancellationException ignored) {
            // A later request can still succeed.
        } catch (IOException | RuntimeException invalid) {
            failed = true;
        }
    }

    @Override
    void dispose() {
        if (pixels != null) {
            pixels.close();
            pixels = null;
        }
    }
}
