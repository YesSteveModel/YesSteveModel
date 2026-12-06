package com.elfmcys.ysm.diagnostics;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.session.server.ServerModelSession;
import com.elfmcys.ysm.network.NetworkTrace;
import com.elfmcys.ysm.network.dispatch.LogicalPacket;
import com.elfmcys.ysm.network.dispatch.ResourceDispatchWorker;
import com.elfmcys.ysm.network.dispatch.SendResult;
import com.elfmcys.ysm.network.dispatch.SessionPublicationPacket;
import com.elfmcys.ysm.network.dispatch.TransportPort;
import com.elfmcys.ysm.network.frame.FrameCodec;
import com.elfmcys.ysm.network.frame.OutboundFrame;
import com.elfmcys.ysm.network.protocol.ProtocolMessages;
import com.elfmcys.ysm.proto.network.ServerFlagsProto;
import com.elfmcys.ysm.testutil.LogCapture;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class NetworkDispatchTraceTest {
    private static final int MESSAGE_ID = ProtocolMessages.CHUNK_FRAGMENT_ID;
    private static final UUID USER = UUID.fromString("9053cae3-d203-4e16-ac2e-346ce7a75924");

    @Test
    void countsEachRetryAndOnlyTheFrameTheTransportTook() throws InterruptedException {
        var port = new RecordingPort();
        port.reject = 2;
        var player = player();
        var packet = new Packet(42, 20);
        try (var log = new TraceLog(); var worker = log.worker(2, 3, 0)) {
            worker.register(player, port, USER);
            assertTrue(worker.enqueue(player, port, List.of(packet)));

            for (var attempt = 0; attempt < 2; attempt++) {
                assertTrue(worker.dispatchOnce());
                assertEquals(1, worker.queued(player));
                assertTrue(port.delivered.isEmpty());
                TimeUnit.NANOSECONDS.sleep(ResourceDispatchWorker.RETRY_NANOS);
            }
            assertTrue(worker.dispatchOnce());
            assertEquals(0, worker.queued(player));
            assertTrue(packet.closed);
            assertEquals(3, port.attempts.size());
            assertEquals(1, port.delivered.size());
            var received = port.delivered.get(0);
            for (var attempted : port.attempts)
                assertArrayEquals(received, attempted);
            try (var decoded = FrameCodec.decode(received, id -> id == MESSAGE_ID)) {
                assertEquals(42, decoded.protobuf().nio().get(0));
            }

            log.flush();
            var prefix = "s2c_u_" + MESSAGE_ID;
            assertEquals(3, log.total(prefix + "_dtry"));
            assertEquals(2, log.total(prefix + "_dfail"));
            assertEquals(1, log.total(prefix + "_dsub"));
            assertEquals(received.length, log.total(prefix + "_dbytes"));
        }
    }

    @Test
    void separatesQueueLimitsBackpressureRateAndCancelledTail() {
        var port = new RecordingPort();
        var player = player();
        var first = new Packet(1, 4096);
        var second = new Packet(2, 100);
        var overflow = new Packet(3, 100);
        try (var log = new TraceLog(); var worker = log.worker(1, 2, 32 * 1024)) {
            worker.register(player, port, USER);
            assertTrue(worker.enqueue(player, port, List.of(first, second)));
            assertFalse(worker.enqueue(player, port, List.of(overflow)));
            assertFalse(overflow.closed);
            overflow.close();

            port.writable = false;
            assertTrue(worker.dispatchOnce());
            assertTrue(worker.dispatchOnce());
            assertTrue(port.attempts.isEmpty());
            log.flush();
            assertEquals(1, log.total("hard_reject"));
            assertEquals(1, log.total("soft_enter"));
            assertEquals(1, log.total("soft_poll"));
            assertEquals(1, log.total("writable_enter"));
            assertEquals(1, log.total("writable_poll"));
            assertTrue(log.text().lines()
                .anyMatch(row -> row.contains("peer=" + USER) && row.contains("reason=queue-capacity")));

            port.writable = true;
            port.pending = 30_000;
            assertTrue(worker.dispatchOnce());
            assertTrue(port.attempts.isEmpty());
            port.pending = 0;
            assertTrue(worker.dispatchOnce());
            assertEquals(1, port.delivered.size());
            assertEquals(1, worker.queued(player));
            log.flush();
            assertEquals(1, log.total("writable_resume"));
            assertEquals(1, log.total("water_enter"));
            assertEquals(1, log.total("water_resume"));
            assertEquals(1, log.total("rate_enter"));
            assertTrue(log.total("rate_poll") >= 1);
            assertEquals(1, log.total("rate_resume"));

            port.writable = false;
            assertTrue(worker.dispatchOnce());
            second.cancelled = true;
            assertTrue(worker.dispatchOnce());
            assertFalse(worker.dispatchOnce());
            assertTrue(second.closed);
            assertEquals(1, port.delivered.size());
            log.flush();
            assertEquals(1, log.total("writable_end"));
            assertTrue(
                log.text().lines().anyMatch(row -> row.contains("peer=" + USER) && row.contains("reason=cancelled")));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void serverFlagsCountInitialAndBroadcastFramesPerRecipient(int recipients) {
        var initial = ServerFlagsProto.newBuilder().setCanSwitchModel(true).build();
        var changed = ServerFlagsProto.newBuilder().setCanSwitchModel(false).build();
        var first = player();
        var second = player();
        var firstPort = new RecordingPort();
        var secondPort = new RecordingPort();
        var other = new UUID(0, 2);
        try (var log = new TraceLog(); var worker = log.worker(8, 16, 0)) {
            worker.register(first, firstPort, USER);
            assertTrue(worker.enqueue(first, firstPort, List.of(new SessionPublicationPacket(List.of(initial)))));
            NetworkTrace.stateQueue(log.server.context(), USER, initial, false, true);
            assertTrue(
                worker.enqueueBroadcast(first, firstPort, List.of(new SessionPublicationPacket(List.of(changed)))));
            NetworkTrace.stateQueue(log.server.context(), USER, changed, true, true);
            if (recipients == 2) {
                worker.register(second, secondPort, other);
                assertTrue(worker.enqueueBroadcast(second, secondPort,
                    List.of(new SessionPublicationPacket(List.of(changed)))));
                NetworkTrace.stateQueue(log.server.context(), other, changed, true, true);
            }
            for (int i = 0; i < recipients; i++)
                assertTrue(worker.dispatchOnce());
            assertFalse(worker.dispatchOnce());
            assertEquals(2, firstPort.delivered.size());
            assertEquals(recipients - 1, secondPort.delivered.size());
            if (recipients == 2)
                assertArrayEquals(firstPort.delivered.get(1), secondPort.delivered.get(0));
            var id = ProtocolMessages.SERVER_FLAGS_ID;
            for (var frame : firstPort.delivered) {
                try (var decoded = FrameCodec.decode(frame, known -> known == id)) {
                    assertEquals(id, decoded.messageId());
                }
            }

            log.flush();
            var unicast = "s2c_u_" + id;
            var broadcast = "s2c_b_" + id;
            assertEquals(1, log.total(unicast + "_enq", USER));
            assertEquals(1, log.total(unicast + "_dtry", USER));
            assertEquals(1, log.total(unicast + "_dsub", USER));
            assertEquals(firstPort.delivered.get(0).length, log.total(unicast + "_dbytes", USER));
            assertEquals(1, log.total(broadcast + "_enq", USER));
            assertEquals(1, log.total(broadcast + "_dtry", USER));
            assertEquals(1, log.total(broadcast + "_dsub", USER));
            assertEquals(firstPort.delivered.get(1).length, log.total(broadcast + "_dbytes", USER));
            assertEquals(0, log.total(unicast + "_dsub", other));
            assertEquals(recipients - 1, log.total(broadcast + "_enq", other));
            assertEquals(recipients - 1, log.total(broadcast + "_dtry", other));
            assertEquals(recipients - 1, log.total(broadcast + "_dsub", other));
            assertEquals(secondPort.delivered.stream().mapToInt(frame -> frame.length).sum(),
                log.total(broadcast + "_dbytes", other));
            assertEquals(0, log.total("s2c_" + id + "_dsub"));
        }
    }

    private static ServerModelSession player() {
        var session = new ServerModelSession(CatalogSnapshot::empty, false);
        assertTrue(session.activate());
        return session;
    }

    private static final class TraceLog implements AutoCloseable {
        private final AtomicLong time = new AtomicLong();
        private final LogCapture capture = new LogCapture(YesSteveModel.LOGGER);
        private final TraceRuntime runtime = new TraceRuntime(YesSteveModel.LOGGER, time::get, Map.of());
        private final TraceScope server = runtime.startServer(Map.of("YSM_TRACE_NETWORK", ""));

        ResourceDispatchWorker worker(int soft, int hard, long bandwidth) {
            return new ResourceDispatchWorker(() -> new ResourceDispatchWorker.Settings(soft, hard, bandwidth),
                server.context());
        }

        void flush() {
            time.addAndGet(TimeUnit.SECONDS.toNanos(1));
            runtime.flushDue();
        }

        String text() {
            return String.join("\n", capture.events().stream().filter(event -> event.getLevel() == Level.INFO)
                .map(event -> event.getMessage().getFormattedMessage()).toList());
        }

        long total(String key) {
            return Pattern.compile("(?<![a-z0-9_-])" + key + "=([0-9]+)").matcher(text()).results()
                .mapToLong(match -> Long.parseLong(match.group(1))).sum();
        }

        long total(String key, UUID peer) {
            var column = Pattern.compile("(?<![a-z0-9_-])" + key + "=([0-9]+)");
            return text().lines().filter(line -> line.contains("peer=" + peer + " "))
                .flatMap(line -> column.matcher(line).results()).mapToLong(match -> Long.parseLong(match.group(1)))
                .sum();
        }

        @Override
        public void close() {
            runtime.stopServer(server);
            capture.close();
        }
    }

    private static final class RecordingPort implements TransportPort {
        private final List<byte[]> attempts = new ArrayList<>();
        private final List<byte[]> delivered = new ArrayList<>();
        private boolean writable = true;
        private long pending;
        private int reject;

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public boolean isWritable() {
            return writable;
        }

        @Override
        public long highWatermarkBytes() {
            return 32_768;
        }

        @Override
        public long pendingBytes() {
            return pending;
        }

        @Override
        public SendResult trySend(OutboundFrame frame) {
            var bytes = frame.bytes();
            attempts.add(bytes);
            if (reject-- > 0)
                return SendResult.FAILED;
            delivered.add(bytes);
            return SendResult.SUCCESS;
        }
    }

    private static final class Packet implements LogicalPacket {
        private final byte[] content;
        private boolean cancelled;
        private boolean closed;

        Packet(int marker, int bytes) {
            content = new byte[bytes];
            content[0] = (byte)marker;
        }

        @Override
        public int fragmentCount() {
            return 1;
        }

        @Override
        public long estimateFrameBytes(int index) {
            return content.length + 1;
        }

        @Override
        public OutboundFrame buildFragment(int index) {
            return FrameCodec.encode(MESSAGE_ID, content, null);
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
