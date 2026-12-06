package com.elfmcys.ysm.model.resource.client.asset;

import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.resource.client.asset.PreviewModelFixture.Sample;
import com.elfmcys.ysm.model.resource.client.preview.ClientPreviewGenerator;
import com.elfmcys.ysm.model.resource.client.preview.PreviewGenerationProbe;
import com.elfmcys.ysm.model.resource.client.remote.RemotePresentationFetcher;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import com.elfmcys.ysm.model.session.client.ClientCatalogProjection;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.storage.PreviewStorage;
import com.elfmcys.ysm.model.storage.PreviewPixels;
import com.elfmcys.ysm.natives.image.ImageInput;
import com.elfmcys.ysm.network.forge.ClientPresentationTransportFixture;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

final class PreviewPageFixture implements AutoCloseable {
    final ClientPresentationTransportFixture transport;
    final ResidentImagesTest.Fixture residents = new ResidentImagesTest.Fixture();
    private final List<Upload> uploads = new ArrayList<>();
    private final ClientResourceScheduler scheduler = new ClientResourceScheduler(2);
    private final ClientPreviewGenerator previews;
    final PageImages page;
    final PageImages.Image image;
    volatile boolean remoteProbeFinished;
    private DeferredReply deferredReply;

    PreviewPageFixture(ClientCatalogProjection catalogs, ClientModelSession session, ModelId model,
        PreviewGenerationProbe generation) {
        this(catalogs, () -> session, model, generation, null);
    }

    PreviewPageFixture(ClientCatalogProjection catalogs, Supplier<ClientModelSession> sessions, ModelId model,
        RemotePresentationFetcher remote) {
        this(catalogs, sessions, model, null, remote);
    }

    private PreviewPageFixture(ClientCatalogProjection catalogs, Supplier<ClientModelSession> sessions, ModelId model,
        PreviewGenerationProbe generation, RemotePresentationFetcher remote) {
        transport = remote == null ? new ClientPresentationTransportFixture() : null;
        Supplier<RemotePresentationFetcher> presentations = remote == null ? transport::fetcher : () -> remote;
        residents.host.onUpload = pixels -> pixels.borrow(bytes -> {
            var rgba = new byte[bytes.remaining()];
            bytes.get(rgba);
            uploads.add(new Upload(pixels.width(), pixels.height(), rgba));
        });
        var storage = PreviewStorage.routed();
        previews = generation == null ? new ClientPreviewGenerator(null, storage, (ignored, lease) -> {
            throw new AssertionError("The preview should display or fail without rendering");
        }, Runnable::run, scheduler) : generation.generator(storage, scheduler.backgroundExecutor());
        var repository = new ClientAssetRepository(catalogs, presentations, Function.identity(), storage,
            scheduler.backgroundExecutor(), previews::resolveLocal, content -> {
                var probe = previews.probeRemote(content);
                probe.whenComplete((source, failure) -> remoteProbeFinished = true);
                return probe;
            }, sessions, (content, bytes) -> {
                var decoded = previews.resolveRemoteReply(content, bytes);
                return deferredReply == null ? decoded : deferredReply.hold(decoded);
            });
        page = new PageImages(new ClientAssetBatch(repository.openBatch()), residents.owner);
        image = page.preview(model);
    }

    boolean resolved() {
        return image.ready() || image.absent() || image.failure() != null;
    }

    void advanceUntil(boolean allowNetwork, BooleanSupplier complete) {
        advanceUntil(allowNetwork, true, complete);
    }

    void advanceUntil(boolean allowNetwork, boolean publish, BooleanSupplier complete) {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        do {
            advanceOnce(allowNetwork, publish);
            if (complete.getAsBoolean())
                return;
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        } while (System.nanoTime() < deadline);
        fail("Timed out waiting for the preview page, failure: " + image.failure());
    }

    void advanceOnce(boolean allowNetwork, boolean publish) {
        previews.tick();
        if (publish)
            page.advance(true, allowNetwork);
        else
            page.advanceAcquisition(true, allowNetwork);
    }

    DeferredReply deferReply() {
        assertNull(deferredReply);
        deferredReply = new DeferredReply();
        return deferredReply;
    }

    void assertNamedResult(Sample sample) {
        assertEquals(0, transport.requests());
        if (sample.hasPixels()) {
            assertDisplayed(sample);
        } else {
            assertContentFailure();
        }
    }

    void awaitWithoutTransport() {
        advanceUntil(true, () -> transport.requests() != 0 || resolved());
        assertEquals(0, transport.requests());
    }

    void assertDisplayed(Sample sample) {
        assertDisplayed(sample.width(), sample.height(), sample.pixels());
    }

    void assertDisplayed(int width, int height, byte[] rgba) {
        assertTrue(image.ready());
        assertNull(image.failure());
        assertFalse(image.absent());
        assertEquals(1, residents.host.uploads);
        assertEquals(1, uploads.size());
        assertUpload(width, height, rgba, uploads.get(0));
    }

    void assertReloads(Sample sample) {
        var original = uploads.get(0);
        var expected = sample.pixels();
        for (int attempt = 1; attempt <= 2; attempt++) {
            residents.host.reload();
            assertEquals(1, residents.host.registrations);
            assertEquals(attempt + 1, residents.host.uploads);
            assertEquals(attempt + 1, uploads.size());
            var reloaded = uploads.get(attempt);
            assertUpload(sample.width(), sample.height(), expected, reloaded);
            assertArrayEquals(original.rgba(), reloaded.rgba());
        }
    }

    private static void assertUpload(int width, int height, byte[] expected, Upload upload) {
        assertEquals(width, upload.width());
        assertEquals(height, upload.height());
        assertArrayEquals(expected, upload.rgba());
    }

    void assertContentFailure() {
        assertFailure(AssetLoadException.Reason.CONTENT);
    }

    void assertFailure(AssetLoadException.Reason reason) {
        assertEquals(reason, assertInstanceOf(AssetLoadException.class, image.failure()).reason());
        assertUndelivered();
    }

    void assertUndelivered() {
        assertFalse(image.ready());
        assertNull(image.texture());
        assertEquals(0, residents.host.uploads);
        assertTrue(uploads.isEmpty());
        if (image.failure() != null) {
            assertFalse(image.absent());
            assertFalse(image.loading());
        }
    }

    void assertReleased() {
        assertNull(image.texture());
        assertEquals(residents.host.registrations, residents.host.releases);
        for (PreviewPixels pixels : residents.host.pixels)
            assertThrows(IllegalStateException.class, () -> pixels.borrow(ignored -> fail("Texture retained pixels")));
    }

    @Override
    public void close() throws InterruptedException {
        try (previews; page) {
            // Withdraw the page before stopping its worker owner.
        } finally {
            residents.host.tick();
            residents.host.tick();
            scheduler.shutdown();
            scheduler.awaitTermination();
            if (deferredReply != null)
                deferredReply.close();
        }
    }

    /** Holds a real decoder result at the worker handoff where a started operation can finish after cancellation. */
    static final class DeferredReply implements AutoCloseable {
        private CompletableFuture<? extends ImageInput> decoded;
        private final CompletableFuture<ImageInput> handoff = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return false;
            }
        };

        private CompletableFuture<ImageInput> hold(CompletableFuture<? extends ImageInput> operation) {
            assertNull(decoded);
            decoded = operation;
            return handoff;
        }

        boolean ready() {
            return decoded != null && decoded.isDone();
        }

        PreviewPixels pixels() {
            assertTrue(ready());
            return assertInstanceOf(PreviewPixels.class, decoded.join());
        }

        void deliver() {
            assertTrue(handoff.complete(pixels()));
        }

        @Override
        public void close() {
            if (ready() && !decoded.isCompletedExceptionally() && !handoff.isDone())
                decoded.join().close();
        }
    }

    private record Upload(int width, int height, byte[] rgba) {
    }
}
