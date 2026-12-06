package com.elfmcys.ysm.client.texture;

import com.elfmcys.ysm.format.schema.file.PBRImageSources;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailureGate;
import com.elfmcys.ysm.natives.image.ImageSource;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.ReportedException;
import net.minecraft.SharedConstants;
import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CustomPBRTextureSetTest {
    private static final ImageSource UNUSED_SOURCE = () -> {
        throw new IOException("unused");
    };

    @BeforeAll
    static void establishRenderOwner() {
        SharedConstants.tryDetectVersion();
        if (!RenderSystem.isOnRenderThread()) {
            RenderSystem.initRenderThread();
        }
    }

    @Test
    void uploadFailureDetachesAndClosesPreparedImageExactlyOnce() {
        var image = new NativeImage(1, 1, false);
        var closeCalls = new AtomicInteger();
        var failure = new IllegalStateException("upload failed");
        var failureGate = new RecordingFailureGate();
        var textureIO = new CustomPBRTextureSet.TextureIO() {
            @Override
            public void upload(AbstractTexture texture, NativeImage pixels) {
                assertSame(image, pixels);
                throw failure;
            }

            @Override
            public void close(NativeImage pixels) {
                closeCalls.incrementAndGet();
                pixels.close();
            }
        };
        var texture = new CustomPBRTextureSet(new PBRImageSources(UNUSED_SOURCE, null, null), image, null, null,
            failureGate, ModelResourceFailureGate.none(), ModelResourceFailureGate.none(), textureIO);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> texture.load(null)));
        texture.closeUnregistered();

        assertSame(failure, failureGate.failure().orElseThrow());
        assertEquals(1, closeCalls.get());
    }

    @Test
    void rejectedPreparedBaseDoesNotInstallMinecraftsSharedMissingTexture() {
        var cause = new IOException("candidate failed after preparation");
        var gate = new RecordingFailureGate();
        var image = new NativeImage(1, 1, false);
        var texture = new CustomPBRTextureSet(new PBRImageSources(UNUSED_SOURCE, null, null), image, null, null, gate,
            ModelResourceFailureGate.none(), ModelResourceFailureGate.none(), (target, pixels) -> {
                throw new AssertionError("The failed candidate must not upload");
            });
        gate.fail(cause);
        var manager = new TextureManager(null);
        @SuppressWarnings("removal")
        var id = new ResourceLocation("ysm", "test/prepared-base");
        try {
            var failure = assertThrows(ReportedException.class, () -> manager.register(id, texture));
            var uploadFailure = assertInstanceOf(UncheckedIOException.class, failure.getCause());
            assertSame(cause, uploadFailure.getCause().getCause());
            assertNull(manager.getTexture(id, null));
        } finally {
            texture.closeUnregistered();
        }
    }

    private static final class RecordingFailureGate implements ModelResourceFailureGate {
        private Throwable failure;

        @Override
        public Optional<Throwable> failure() {
            return Optional.ofNullable(failure);
        }

        @Override
        public void fail(Throwable cause) {
            failure = cause;
        }
    }
}
