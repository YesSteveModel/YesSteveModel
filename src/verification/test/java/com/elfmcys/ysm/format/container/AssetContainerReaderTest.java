package com.elfmcys.ysm.format.container;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

class AssetContainerReaderTest {
    @Test
    void inlineStructureRejectsNonzeroPaddingWithoutConsumingThePayload() throws Exception {
        var output = new ByteArrayOutputStream();
        try (var writer = new AssetContainerWriter(); var channel = Channels.newChannel(output);
            var payload = com.elfmcys.ysm.buffer.ArrayBuffer.borrow(new byte[] {1, 2, 3}).copyNative()) {
            writer.setSchema("test");
            writer.addChunk("ordinary", "", 0, 8, 0, payload, 0);
            writer.write(channel);
        }
        var bytes = output.toByteArray();
        var descriptor = AssetContainerReader.readPreamble(bytes);
        var ordinary = descriptor.getChunkInfo("ordinary");
        assertTrue(ordinary.alignSize() > 0);
        bytes[ordinary.offset()] ^= 1;
        try (var channel = new ByteArraySeekableChannel(bytes)) {
            var admitted = AssetContainerReader.readInlineStructure(channel);
            assertTrue(descriptor.sameContents(admitted));
            assertThrows(IOException.class, () -> InlineChunkReader.readPayloadBytes(channel, ordinary));
        }
        bytes[ordinary.offset() - 1] ^= 1;
        try (var channel = new ByteArraySeekableChannel(bytes)) {
            assertThrows(IOException.class, () -> AssetContainerReader.readInlineStructure(channel));
        }
    }

    @Test
    void preambleAdmissionNeverReadsOrdinaryPayloadEvenForSmallContainers() throws Exception {
        var output = new ByteArrayOutputStream();
        try (var writer = new AssetContainerWriter(); var channel = Channels.newChannel(output);
            var payload = com.elfmcys.ysm.buffer.NativeBuffer.allocate(8192)) {
            writer.setSchema("test");
            writer.addChunk("ordinary", "", 0, 0, 0, payload, 0);
            writer.write(channel);
        }
        var bytes = output.toByteArray();
        var preambleSize = bytes.length - 8192;
        var expected = AssetContainerReader.readPreamble(bytes);
        assertEquals(preambleSize, expected.getContainerPreambleSize());
        assertTrue(expected.sameContents(AssetContainerReader.readPreamble(Arrays.copyOf(bytes, preambleSize))));
        var changedPayload = bytes.clone();
        changedPayload[changedPayload.length - 1] ^= 1;
        assertTrue(expected.sameContents(AssetContainerReader.readPreamble(changedPayload)));
        var changedCid = bytes.clone();
        changedCid[expected.getChunkInfo(AssetContainerConstant.VERIFICATION_CHUNK_TYPE).offset()] ^= 1;
        assertThrows(IOException.class, () -> AssetContainerReader.readPreamble(changedCid));
        try (var physical = new ByteArraySeekableChannel(bytes)) {
            var guarded = (java.nio.channels.SeekableByteChannel)java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {java.nio.channels.SeekableByteChannel.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("read")) {
                        var requested = ((ByteBuffer)arguments[0]).remaining();
                        assertTrue(physical.position() + requested <= preambleSize,
                            "Preamble reader requested ordinary payload bytes");
                    }
                    var result = method.invoke(physical, arguments);
                    return result == physical ? proxy : result;
                });
            assertTrue(expected.sameContents(AssetContainerReader.read(guarded)));
        }
    }

    @Test
    void preambleValueComparisonIncludesHashBytesAndItsCollectionsStayReadOnly() throws Exception {
        var bytes = writeEmptyContainer();
        var first = AssetContainerReader.readPreamble(bytes);
        var second = AssetContainerReader.readPreamble(bytes);
        assertTrue(first.sameContents(second));
        var chunk = first.getChunkInfo(AssetContainerConstant.VERIFICATION_CHUNK_TYPE);
        var copiedHash = chunk.hash();
        copiedHash[0] = 1;
        assertEquals(0, chunk.hash()[0]);
        assertThrows(UnsupportedOperationException.class, () -> first.getChunkTable().clear());
        var different = new AssetContainerView.ChunkInfo(chunk.type(), chunk.encoding(), chunk.offset(), chunk.size(),
            chunk.decodeSize(), chunk.flags(), chunk.alignSize(), chunk.alignmentShift(), copiedHash);
        assertNotEquals(chunk, different);
        copiedHash[0] = 0;
        assertFalse(java.util.Arrays.equals(chunk.hash(), different.hash()));
    }

    @Test
    void rejectsPreambleWithInvalidMagicBeforeParsingMetadata() {
        var invalidPreamble = new byte[AssetContainerConstant.HEAD.length + 1];

        assertThrows(IOException.class, () -> AssetContainerReader.readPreamble(invalidPreamble));
    }

    @Test
    void writerPublishesContainerIdFromTheVerificationPayload() throws Exception {
        var container = writeEmptyContainer();

        var view = AssetContainerReader.readPreamble(container);
        var verification = view.getChunkInfo(AssetContainerConstant.VERIFICATION_CHUNK_TYPE);

        assertEquals(AssetContainerConstant.VERIFICATION_PAYLOAD_HEADER_SIZE, verification.size());
        assertArrayEquals(view.getContainerId().bytes(), Arrays.copyOfRange(container, verification.offset(),
            verification.offset() + AssetContainerConstant.HASH_SIZE));
        assertEquals(0, container[verification.offset() + AssetContainerConstant.HASH_SIZE]);
        assertEquals(0, container[verification.offset() + AssetContainerConstant.HASH_SIZE + 1]);
    }

    @Test
    void rejectsLegacyVerificationPayloadWithoutSignatureLength() throws Exception {
        var current = writeEmptyContainer();
        var verificationRecord = findVerificationRecord(current);
        ByteBuffer.wrap(current).order(ByteOrder.LITTLE_ENDIAN).putInt(
            verificationRecord + 1 + "verification".length() + 1 + AssetContainerConstant.HASH_NAME.length(),
            AssetContainerConstant.HASH_SIZE);
        var legacy = Arrays.copyOf(current, current.length - Short.BYTES);

        assertThrows(IOException.class, () -> AssetContainerReader.readPreamble(legacy));
    }

    @Test
    void rejectsDifferentDevelopmentQualifierAtTheContainerBoundary() throws Exception {
        var container = writeEmptyContainer();
        var qualifierOffset = AssetContainerConstant.HEAD.length + 1 + 7;
        Arrays.fill(container, qualifierOffset, qualifierOffset + AssetContainerConstant.HEADER_QUALIFIER_VERSION_SIZE,
            (byte)0);
        System.arraycopy("snapshot".getBytes(StandardCharsets.US_ASCII), 0, container, qualifierOffset,
            "snapshot".length());

        assertThrows(UnsupportedEncodingException.class, () -> AssetContainerReader.readPreamble(container));
    }

    @Test
    void writerCompletesEveryPartialChannelWrite() throws Exception {
        var expected = writeEmptyContainer();
        var output = new ByteArrayOutputStream();
        try (var writer = new AssetContainerWriter(); var channel = new PartialChannel(output, 3)) {
            writer.setSchema("test");
            writer.write(channel);
        }

        assertArrayEquals(expected, output.toByteArray());
    }

    @Test
    void writerRejectsAChannelThatMakesNoProgress() throws Exception {
        try (var writer = new AssetContainerWriter();
            var channel = new PartialChannel(new ByteArrayOutputStream(), 0)) {
            writer.setSchema("test");
            assertThrows(IOException.class, () -> writer.write(channel));
        }
    }

    private static byte[] writeEmptyContainer() throws IOException {
        var output = new ByteArrayOutputStream();
        try (var writer = new AssetContainerWriter(); var channel = Channels.newChannel(output)) {
            writer.setSchema("test");
            writer.write(channel);
        }
        return output.toByteArray();
    }

    private static int findVerificationRecord(byte[] container) {
        var marker = "\fverification\u0006BLAKE3".getBytes(StandardCharsets.US_ASCII);
        outer:
        for (var offset = 0; offset <= container.length - marker.length; offset++) {
            for (var index = 0; index < marker.length; index++) {
                if (container[offset + index] != marker[index]) {
                    continue outer;
                }
            }
            return offset;
        }
        throw new AssertionError("Verification record not found");
    }

    private static final class PartialChannel implements WritableByteChannel {
        private final ByteArrayOutputStream output;
        private final int limit;
        private boolean open = true;

        private PartialChannel(ByteArrayOutputStream output, int limit) {
            this.output = output;
            this.limit = limit;
        }

        @Override
        public int write(ByteBuffer source) {
            int size = Math.min(source.remaining(), limit);
            var bytes = new byte[size];
            source.get(bytes);
            output.writeBytes(bytes);
            return size;
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public void close() {
            open = false;
        }
    }
}
