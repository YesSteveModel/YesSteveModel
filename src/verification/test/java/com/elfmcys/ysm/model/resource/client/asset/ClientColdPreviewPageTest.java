package com.elfmcys.ysm.model.resource.client.asset;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.resource.client.asset.PreviewModelFixture.Sample;
import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.storage.PreviewDecodeProbe;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.natives.image.ImageEncoder;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool;
import com.elfmcys.ysm.network.forge.ColdPreviewTransportFixture;
import com.elfmcys.ysm.proto.network.PresentationDelivery;
import com.elfmcys.ysm.proto.network.ResourceFailureReason;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ProtocolException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import static com.elfmcys.ysm.model.resource.client.asset.ColdPreviewPageFixture.FIRST_DISPLAY;
import static com.elfmcys.ysm.model.resource.client.asset.ColdPreviewPageFixture.PRIOR_USAGE;
import static org.junit.jupiter.api.Assertions.*;
import static com.elfmcys.ysm.model.resource.client.asset.PreviewModelFixture.previewChunk;

class ClientColdPreviewPageTest {
    @TempDir
    static Path fixtureRoot;
    private static Path intrinsic;
    private static Path alex;
    @TempDir
    Path temp;
    private ColdPreviewPageFixture pages;

    @BeforeAll
    static void prepareModels() throws Exception {
        intrinsic = PreviewModelFixture.parseDefault(fixtureRoot.resolve("default"));
        alex = PreviewModelFixture.parseAlex(fixtureRoot.resolve("alex"));
    }

    @BeforeEach
    void preparePageFixture() {
        pages = new ColdPreviewPageFixture(temp, intrinsic, alex);
    }

    @ParameterizedTest
    @EnumSource(value = Sample.class, names = {"STANDALONE", "WIDE_RGBA"}, mode = EnumSource.Mode.EXCLUDE)
    void namedSourceUsesTheExactServerBytesAndDeclaredMedia(Sample sample) throws Exception {
        boolean valid = switch (sample) {
            case WRONG_DIMENSIONS, WRONG_LENGTH, WRONG_FORMAT, ANIMATED_PNG -> false;
            default -> true;
        };
        pages.withColdPage(sample, valid ? FIRST_DISPLAY : PRIOR_USAGE, (scenario, page) -> {
            if (sample == Sample.ANIMATED_PNG) {
                // A decoder that silently flattens APNG can still return a correctly sized first frame.
                var firstFrame = ImageIO.read(new ByteArrayInputStream(sample.storedBytes()));
                assertEquals(1, firstFrame.getWidth());
                assertEquals(1, firstFrame.getHeight());
                assertEquals(0xffff0000, firstFrame.getRGB(0, 0));
            }
            var reply = scenario.transport().serve(scenario.source(), scenario.serverPreviews());
            scenario.transport().deliver(reply, PresentationDelivery.DATA, sample.storedBytes());
            page.advanceUntil(true, page::resolved);
            if (valid) {
                scenario.assertDisplay(page, sample);
                if (sample.isBoundary()) {
                    page.assertReloads(sample);
                    assertNotNull(page.image.texture());
                }
            } else {
                page.assertFailure(AssetLoadException.Reason.CONTENT);
            }
            scenario.assertObservation(false);
        });
    }

    @ParameterizedTest
    @CsvSource({"NAMED_RGBA, 4096, 1, true", "NAMED_RGBA, 4097, 1, false", "NAMED_RGBA, 1, 4097, false",
        "EQUIVALENT, 4096, 4096, true", "EQUIVALENT, 4097, 1, false", "EQUIVALENT, 4096, 4097, false",
        "INDEPENDENT, 4096, 4096, true", "INDEPENDENT, 1, 4097, false", "INDEPENDENT, 4096, 4097, false"})
    void networkGeometryBoundsApplyBeforeDecodeOrPublication(GeometryReply kind, int width, int height,
        boolean accepted) throws Exception {
        boolean raw = kind == GeometryReply.NAMED_RGBA;
        var expected = raw || accepted ? blackRgba(width, height) : null;
        var reply = raw ? expected : blackPng(width, height, BufferedImage.TYPE_BYTE_GRAY);
        assertTrue(reply.length > 0 && reply.length <= 16 * 1024 * 1024);
        if (!raw) {
            try (var image = Image.probeStatic(ArrayBuffer.borrow(reply).shareNative())) {
                assertEquals(width, image.width());
                assertEquals(height, image.height());
            }
        }
        var format = switch (kind) {
            case NAMED_RGBA -> Image.Format.RGBA;
            case EQUIVALENT -> Image.Format.PNG;
            case INDEPENDENT -> null;
        };
        var thumbnail = switch (kind) {
            case NAMED_RGBA -> reply;
            // Both PNG rasters contain opaque black, but their color types give the reply a different digest.
            case EQUIVALENT -> blackPng(width, height, BufferedImage.TYPE_BYTE_BINARY);
            case INDEPENDENT -> null;
        };
        if (kind == GeometryReply.EQUIVALENT)
            assertFalse(Arrays.equals(thumbnail, reply));
        var model = PreviewModelFixture.writeFrom(alex, temp.resolve("geometry.mxc"), format, width, height, thumbnail);
        pages.withColdPage(model, accepted ? FIRST_DISPLAY : PRIOR_USAGE, (scenario, page) -> {
            PreviewDecodeProbe.reset();
            if (raw) {
                var served = scenario.transport().serve(scenario.source(), scenario.serverPreviews());
                scenario.transport().deliver(served, PresentationDelivery.DATA, reply);
            } else {
                scenario.transport().deliverFramedData(reply);
            }
            page.advanceUntil(true, page::resolved);
            var instrumented = Boolean.getBoolean("ysm.previewDecodeProbe");
            int decodes = instrumented ? PreviewDecodeProbe.count() : -1;
            System.out.printf("PREVIEW_GEOMETRY %s %dx%d bytes=%d decodes=%d uploads=%d ready=%b absent=%b%n", kind,
                width, height, reply.length, decodes, page.residents.host.uploads, page.image.ready(),
                page.image.absent());
            if (accepted) {
                page.assertDisplayed(width, height, expected);
                scenario.assertFirstClaim(page);
            } else {
                var failure = assertInstanceOf(ProtocolException.class, page.image.failure());
                assertEquals("Network preview dimensions exceed their bound: " + width + "x" + height,
                    failure.getMessage());
                page.assertUndelivered();
            }
            scenario.assertObservation(false);
            var remote = scenario.remote();
            var stored = remote.storageBinding().previews().readEncoded(remote.representation().containerId());
            if (accepted && kind == GeometryReply.INDEPENDENT) {
                try (var encoding = stored.orElseThrow()) {
                    assertEquals(ByteBuffer.wrap(reply), encoding.nio());
                }
            } else {
                assertTrue(stored.isEmpty());
            }
            if (kind != GeometryReply.INDEPENDENT)
                assertTrue(remote.cachedImage(previewChunk(remote)).isEmpty());
            if (instrumented)
                assertEquals(accepted && !raw ? 1 : 0, decodes);
        });
    }

    private static byte[] blackRgba(int width, int height) {
        var result = new byte[width * height * 4];
        for (int alpha = 3; alpha < result.length; alpha += 4)
            result[alpha] = (byte)0xff;
        return result;
    }

    private static byte[] blackPng(int width, int height, int rasterType) throws IOException {
        var output = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(new BufferedImage(width, height, rasterType), "png", output));
        return output.toByteArray();
    }

    @Test
    void validLosslessWebpAboveTheWireLimitFailsBeforeMediaClassification() throws Exception {
        var sample = Sample.RANDOM_BOUNDARY_RGBA;
        pages.withColdPage(sample, PRIOR_USAGE, (scenario, page) -> {
            var expected = sample.pixels();
            assertEquals(PreviewModelFixture.BOUNDARY_BYTES, expected.length);
            try (var pixels = NativeBuffer.allocate(expected.length)) {
                pixels.nio().put(expected);
                try (var encoded = ImageEncoder.encodeLossless(pixels, sample.width(), sample.height());
                    var probed = Image.probeStatic(encoded.data()); var decoded = probed.decodeToBuffer()) {
                    assertEquals(Image.Format.WEBP, probed.format());
                    assertEquals(sample.width(), probed.width());
                    assertEquals(sample.height(), probed.height());
                    var roundTrip = new byte[decoded.size()];
                    decoded.nio().get(roundTrip);
                    assertArrayEquals(expected, roundTrip);
                    var bytes = new byte[encoded.data().size()];
                    encoded.data().nio().get(bytes);
                    assertTrue(bytes.length > PreviewModelFixture.BOUNDARY_BYTES);
                    System.out.printf("Lossless WebP exceeds the preview wire bound at %,d bytes%n", bytes.length);
                    scenario.transport().deliverFramedData(bytes);
                }
            }
            page.advanceUntil(true, page::resolved);
            page.assertContentFailure();
            assertTrue(page.image.failure().getMessage().contains("presentation data range"));
            scenario.transport().assertCancelled();
            scenario.assertObservation(false);
        });
    }

    @Test
    void sameLengthReplacementUsesItsOwnEncodingWhenTheDigestDiffers() throws Exception {
        pages.withColdPage(Sample.STATIC_PNG, FIRST_DISPLAY, (scenario, page) -> {
            // The alternate zlib header and its PNG chunk CRC preserve the two decoded pixels.
            var replacement = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAYAAAD0In+KAAAAEUlEQVR42mNQXxn6/zy7dycAEUkDzxXI0RsAAAAASUVORK5CYII=");
            var original = Sample.STATIC_PNG.storedBytes();
            assertEquals(original.length, replacement.length);
            assertFalse(Arrays.equals(original, replacement));
            var split = replacement.length / 2;
            scenario.transport().deliverFragment(0, false, PresentationDelivery.DATA,
                Arrays.copyOf(replacement, split));
            page.advanceOnce(true, true);
            assertTrue(page.image.loading());
            page.assertUndelivered();
            scenario.transport().deliverFragment(split, true, PresentationDelivery.DATA,
                Arrays.copyOfRange(replacement, split, replacement.length));
            page.advanceUntil(true, page::resolved);
            scenario.assertDisplay(page, Sample.STATIC_PNG);
            scenario.assertObservation(false);
        });
    }

    @ParameterizedTest
    @EnumSource(IndependentReply.class)
    void independentServerDataAndAbsentRespectTheOriginalObservation(IndependentReply kind) throws Exception {
        pages.withColdPage(Sample.STANDALONE, kind == IndependentReply.HEALTHY ? FIRST_DISPLAY : PRIOR_USAGE,
            (scenario, page) -> {
                byte[] bytes = switch (kind) {
                    case HEALTHY -> Sample.STANDALONE.storedBytes();
                    case CORRUPT -> Arrays.copyOf(Sample.STANDALONE.storedBytes(), 45);
                    case EMPTY, ABSENT -> new byte[0];
                };
                Path file = kind == IndependentReply.ABSENT ? null : scenario.installIndependent(bytes);
                var reply = scenario.transport().serve(scenario.source(), scenario.serverPreviews());
                scenario.transport().deliver(reply,
                    bytes.length == 0 ? PresentationDelivery.ABSENT : PresentationDelivery.DATA, bytes);
                page.advanceUntil(true, page::resolved);
                if (kind == IndependentReply.HEALTHY) {
                    scenario.assertDisplay(page, Sample.STANDALONE);
                } else {
                    assertTrue(page.image.absent());
                    assertNull(page.image.failure());
                    page.assertUndelivered();
                }
                if (file != null)
                    assertArrayEquals(bytes, Files.readAllBytes(file));
                scenario.assertObservation(kind != IndependentReply.HEALTHY);
            });
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void replacementEncodingMustHaveTheDeclaredDimensions(int width) throws Exception {
        pages.withColdPage(Sample.SMALL_RGBA, width == 2 ? FIRST_DISPLAY : PRIOR_USAGE, (scenario, page) -> {
            var equivalentPng = redPng(width);
            assertFalse(Arrays.equals(Sample.SMALL_RGBA.storedBytes(), equivalentPng));
            scenario.transport().deliverFragment(0, true, PresentationDelivery.DATA, equivalentPng);
            page.advanceUntil(true, page::resolved);
            if (width == 2)
                scenario.assertDisplay(page, Sample.SMALL_RGBA);
            else
                page.assertFailure(AssetLoadException.Reason.CONTENT);
            scenario.assertObservation(false);
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void namedColdReplyLeavesBothStoresEmptyAfterReopen(boolean equivalentEncoding) throws Exception {
        var sample = Sample.SMALL_RGBA;
        var identity = pages.withColdPage(sample, FIRST_DISPLAY, (scenario, page) -> {
            if (equivalentEncoding) {
                scenario.transport().deliverFramedData(redPng(sample.width()));
            } else {
                var reply = scenario.transport().serve(scenario.source(), scenario.serverPreviews());
                scenario.transport().deliver(reply, PresentationDelivery.DATA, sample.storedBytes());
            }
            page.advanceUntil(true, page::resolved);
            scenario.assertDisplay(page, sample);
            scenario.assertObservation(false);
        });
        pages.withReopenedPage(identity, (remote, session, transport, page) -> {
            assertTrue(remote.storageBinding().previews().readEncoded(identity.containerId()).isEmpty());
            assertTrue(remote.cachedImage(previewChunk(remote)).isEmpty());
            assertOfflineMissing(identity, session, transport, page);
            page.advanceUntil(true, () -> transport.requests() != 0 || page.resolved());
            assertEquals(1, transport.requests());
            assertTrue(page.image.loading());
            page.assertUndelivered();
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void independentColdReplyDisplaysDespiteOptionalWriteFailure(boolean blockWrite) throws Exception {
        var sample = Sample.STANDALONE;
        var bytes = sample.storedBytes();
        var identity = pages.withColdPage(sample, FIRST_DISPLAY, (scenario, page) -> {
            var cache = scenario.remote().storageBinding().region().cache();
            var blocker = cache.layoutRoot().resolve(Pool.REMOTE_PREVIEW.directory()).resolve("s");
            if (blockWrite) {
                Files.createDirectories(blocker.getParent());
                Files.writeString(blocker, "A file occupies the optional preview staging directory");
                assertThrows(IOException.class, () -> {
                    try (var staging = cache.reserve(Pool.REMOTE_PREVIEW)) {
                    }
                });
            }
            try {
                scenario.installIndependent(bytes);
                var reply = scenario.transport().serve(scenario.source(), scenario.serverPreviews());
                scenario.transport().deliver(reply, PresentationDelivery.DATA, bytes);
                page.advanceUntil(true, page::resolved);
                scenario.assertDisplay(page, sample);
                scenario.assertObservation(false);
                scenario.usage().awaitWrites();
            } finally {
                if (blockWrite)
                    Files.delete(blocker);
            }
        });
        pages.withReopenedPage(identity, (remote, session, transport, page) -> {
            var stored = remote.storageBinding().previews().readEncoded(identity.containerId());
            if (blockWrite) {
                assertTrue(stored.isEmpty());
                assertOfflineMissing(identity, session, transport, page);
            } else {
                try (var encoded = stored.orElseThrow()) {
                    assertEquals(ByteBuffer.wrap(bytes), encoded.nio());
                }
                page.advanceUntil(false, page::resolved);
                page.assertDisplayed(sample);
                assertEquals(0, transport.requests());
            }
        });
    }

    private static byte[] redPng(int width) throws IOException {
        var image = new BufferedImage(width, 1, BufferedImage.TYPE_INT_ARGB);
        for (int x = 0; x < width; x++)
            image.setRGB(x, 0, 0xffff0000);
        var output = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, "png", output));
        return output.toByteArray();
    }

    private static void assertOfflineMissing(ModelFileIdentity identity, ClientModelSession session,
        ColdPreviewTransportFixture transport, PreviewPageFixture page) {
        page.advanceUntil(false, () -> page.remoteProbeFinished);
        assertEquals(0, transport.requests());
        assertTrue(page.image.loading());
        assertFalse(page.resolved());
        page.assertUndelivered();
        session.drainPreviewObservations();
        assertFalse(session.previewAbsent(identity));
    }

    @Test
    void absentOnTheWireCannotReplaceADeclaredImage() throws Exception {
        pages.withColdPage(Sample.STATIC_PNG, PRIOR_USAGE, (scenario, page) -> {
            scenario.transport().deliverFragment(0, true, PresentationDelivery.ABSENT, new byte[0]);
            page.advanceUntil(true, page::resolved);
            page.assertFailure(AssetLoadException.Reason.CONTENT);
            scenario.assertObservation(false);
        });
    }

    @Test
    void overlappingFragmentsFailBeforeIndependentMediaClassification() throws Exception {
        pages.withColdPage(Sample.STANDALONE, PRIOR_USAGE, (scenario, page) -> {
            var bytes = Sample.STANDALONE.storedBytes();
            scenario.transport().deliverFragment(0, false, PresentationDelivery.DATA, Arrays.copyOf(bytes, 16));
            scenario.transport().deliverFragment(15, true, PresentationDelivery.DATA,
                Arrays.copyOfRange(bytes, 15, bytes.length));
            page.advanceUntil(true, page::resolved);
            page.assertFailure(AssetLoadException.Reason.CONTENT);
            assertTrue(page.image.failure().getMessage().contains("presentation data range"));
            scenario.assertObservation(false);
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void removedServerSourceFailsTheTransferRatherThanReportingAbsence(boolean named) throws Exception {
        pages.withColdPage(named ? Sample.SMALL_RGBA : Sample.STANDALONE, PRIOR_USAGE, (scenario, page) -> {
            var independent = scenario.installIndependent(Sample.STANDALONE.storedBytes());
            Files.delete(named ? scenario.source().file() : independent);
            var reply = scenario.transport().serve(scenario.source(), scenario.serverPreviews());
            var failure = reply.failure();
            assertNotNull(failure);
            assertEquals(ResourceFailureReason.UNAVAILABLE, failure.reason());
            assertTrue(reply.frames().isEmpty());
            scenario.transport().deliverFailure(failure);
            page.advanceUntil(true, page::resolved);
            page.assertFailure(AssetLoadException.Reason.ACCESS);
            scenario.assertObservation(false);
        });
    }

    @ParameterizedTest
    @EnumSource(Retirement.class)
    void latePreparationIsConsumedWithoutPublicationAfterRetirement(Retirement event) throws Exception {
        pages.withColdPage(Sample.SMALL_RGBA, PRIOR_USAGE, (scenario, page) -> {
            var reply = scenario.transport().serve(scenario.source(), scenario.serverPreviews());
            scenario.transport().deliver(reply, PresentationDelivery.DATA, Sample.SMALL_RGBA.storedBytes());
            page.advanceUntil(true, false, page.image::cpuReady);
            var preparation = page.image.claimPreparation();
            assertNotNull(preparation);
            try (preparation; var prepared = preparation.prepare()) {
                switch (event) {
                    case PAGE_CLOSED -> page.page.close();
                    case SLOT_REVOKED -> page.image.close();
                    case MEMBER_REMOVED -> scenario.removeMember();
                    case SESSION_REPLACED -> scenario.replaceSession();
                }
                page.image.publish(prepared);
                assertThrows(IllegalStateException.class, () -> page.residents.owner.publish(prepared));
                assertEquals(0, page.residents.host.registrations);
                page.assertUndelivered();
                scenario.assertObservation(false);
            }
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lateDecodedPixelsAreClosedAfterMemberRemovalOrPageClose(boolean closePage) throws Exception {
        var sample = Sample.SMALL_RGBA;
        pages.withColdPage(sample, PRIOR_USAGE, (scenario, page) -> {
            var deferred = page.deferReply();
            var reply = scenario.transport().serve(scenario.source(), scenario.serverPreviews());
            scenario.transport().deliver(reply, PresentationDelivery.DATA, sample.storedBytes());
            page.advanceUntil(true, false, deferred::ready);
            assertFalse(page.image.cpuReady());
            var pixels = deferred.pixels();
            pixels.borrow(data -> assertEquals(sample.pixels().length, data.remaining()));
            if (closePage)
                page.page.close();
            else
                scenario.removeMember();
            deferred.deliver();
            page.advanceOnce(true, false);
            assertThrows(IllegalStateException.class, () -> pixels.borrow(ignored -> fail("Late pixels stayed live")));
            page.assertUndelivered();
            scenario.assertObservation(false);
        });
    }

    @Test
    void lateAbsenceCannotSuppressANewSession() throws Exception {
        pages.withColdPage(Sample.STANDALONE, PRIOR_USAGE, (scenario, page) -> {
            var before = scenario.session().get();
            var identity = scenario.source().representation().identity();
            var observation = before.observePreview(identity).orElseThrow();
            var reply = scenario.transport().serve(scenario.source(), scenario.serverPreviews());
            scenario.replaceSession();
            scenario.transport().deliver(reply, PresentationDelivery.ABSENT, new byte[0]);
            page.advanceOnce(true, false);
            assertFalse(before.previewObservationCurrent(observation));
            before.drainPreviewObservations();
            assertFalse(before.previewAbsent(identity));
            assertFalse(page.image.absent());
            page.assertUndelivered();
            scenario.assertObservation(false);
        });
    }

    private enum GeometryReply {
        NAMED_RGBA, EQUIVALENT, INDEPENDENT
    }

    private enum IndependentReply {
        HEALTHY, CORRUPT, EMPTY, ABSENT
    }

    private enum Retirement {
        PAGE_CLOSED, SLOT_REVOKED, MEMBER_REMOVED, SESSION_REPLACED
    }
}
