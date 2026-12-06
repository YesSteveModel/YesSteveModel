package com.elfmcys.ysm.network.dispatch;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.model.session.server.ServerModelSession;
import com.elfmcys.ysm.network.NetworkTrace;
import com.elfmcys.ysm.network.NetworkTrace.Event;
import com.elfmcys.ysm.network.NetworkTrace.Frame;
import com.elfmcys.ysm.network.frame.FrameCodec;
import com.elfmcys.ysm.network.frame.OutboundFrame;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import org.jetbrains.annotations.Nullable;

/**
 * Sole owner of accepted resource packets, fragment cursors, retries and global rate limiting.
 *
 * <p>
 * <b>Invariant:</b> Queue acceptance is neither transmission completion nor client publication. Retrying rebuilds only
 * the current fragment. Session keys are exact ServerModelSession objects; the caller must already establish their
 * connection and business eligibility.
 *
 * <p>
 * <b>Execution:</b> The producer serializes fragment production and transport attempts per session. Detached packet
 * close and production-failure callbacks run outside the dispatch session monitor. Close seals queues and joins the
 * producer; the producer must not close its own worker.
 *
 * <p>
 * <b>Seam:</b> [dispatch ownership frontier](docs/architecture/network/overview.md#传输接管与发送终态).
 */
public final class ResourceDispatchWorker implements AutoCloseable {
    public static final long RETRY_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    private final Supplier<Settings> settings;
    private final @Nullable TraceContext trace;
    private final BandwidthLimiter limiter;
    private final Map<ServerModelSession, Session> sessions = new LinkedHashMap<>();
    private final Thread thread;
    private boolean started;
    private boolean closed;
    private int roundRobinIndex;

    public ResourceDispatchWorker(int softLimit, int hardLimit, long bytesPerSecond) {
        this(() -> new Settings(softLimit, hardLimit, bytesPerSecond));
    }

    public ResourceDispatchWorker(Supplier<Settings> settings) {
        this(settings, null);
    }

    public ResourceDispatchWorker(Supplier<Settings> settings, @Nullable TraceContext trace) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.trace = trace;
        settings();
        limiter = new BandwidthLimiter();
        thread = new Thread(this::run, "YSM Resource Dispatch Worker");
        thread.setDaemon(true);
    }

    public synchronized void start() {
        if (!started && !closed) {
            started = true;
            thread.start();
        }
    }

    @Nullable
    TraceContext trace() {
        return trace;
    }

    /** Binds the exact connection once, before the offered session can publish any work. */
    public synchronized void register(ServerModelSession owner, TransportPort transport) {
        register(owner, transport, null);
    }

    public synchronized void register(ServerModelSession owner, TransportPort transport, @Nullable UUID player) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(transport, "transport");
        if (closed || sessions.putIfAbsent(owner, new Session(transport, player)) != null)
            throw new IllegalStateException("Dispatch is closed or session is already registered");
    }

    /**
     * Atomically transfers the complete packet set to one exact session, or transfers none.
     *
     * @param owner the non-null admitted session; this method does not check its business permission
     * @param transport the non-null port that must match this session's already registered port by identity
     * @param packets the non-null stable packet list with non-null, caller-owned entries
     * @return true only when dispatch takes every packet's close duty; false leaves every packet with the caller
     * @throws RuntimeException if settings or packet inputs violate their contract; the caller retains the packets
     */
    public boolean enqueue(ServerModelSession owner, TransportPort transport, List<? extends LogicalPacket> packets) {
        return enqueue(owner, transport, packets, false, 0, false);
    }

    public boolean enqueueBroadcast(ServerModelSession owner, TransportPort transport,
        List<? extends LogicalPacket> packets) {
        return enqueue(owner, transport, packets, true, 0, false);
    }

    boolean enqueueTransfer(ServerModelSession owner, TransportPort transport, List<? extends LogicalPacket> packets,
        long transferId) {
        return enqueue(owner, transport, packets, false, transferId, false);
    }

    public boolean enqueuePublication(ServerModelSession owner, TransportPort transport,
        SessionPublicationPacket packet, boolean broadcast) {
        return enqueue(owner, transport, List.of(packet), broadcast, 0, true);
    }

    /** While control is pending, other work can use all but one place in the existing bounded queue. */
    public synchronized void setPublicationPending(ServerModelSession owner, boolean pending) {
        var session = sessions.get(owner);
        if (session != null)
            session.publicationPending = pending;
    }

    /** Avoids assembling a potentially large view until dispatch has capacity for the whole logical packet. */
    public synchronized boolean publicationSlotAvailable(ServerModelSession owner, TransportPort transport) {
        var session = sessions.get(owner);
        if (session == null || session.transport != transport)
            return false;
        synchronized (session) {
            return !session.closed && session.queue.size() < settings().hardLimit();
        }
    }

    private synchronized boolean enqueue(ServerModelSession owner, TransportPort transport,
        List<? extends LogicalPacket> packets, boolean broadcast, long transferId, boolean publication) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(transport, "transport");
        Objects.requireNonNull(packets, "packets");
        var session = sessions.get(owner);
        if (session == null || session.transport != transport || packets.isEmpty()
            || !(owner.active() || publication && owner.declined() && owner.hasPublishedCatalog())) {
            return false;
        }
        packets.forEach(packet -> Objects.requireNonNull(packet, "packet"));
        var current = settings();
        synchronized (session) {
            if (session.closed)
                return false;
            var reserved = session.publicationPending && !publication ? 1 : 0;
            if (packets.size() > current.hardLimit() - session.queue.size() - reserved) {
                session.record(Event.HARD_REJECT, "queue-capacity");
                return false;
            }
            var transfer = transferId == 0 ? null : new TransferProgress(transferId, packets.size());
            for (var packet : packets)
                session.queue.add(new QueuedPacket(packet, broadcast, transfer, publication));
        }
        notifyAll();
        return true;
    }

    public synchronized int queued(ServerModelSession owner) {
        var session = sessions.get(owner);
        if (session == null) {
            return 0;
        }
        synchronized (session) {
            return session.queue.size();
        }
    }

    public void disconnect(ServerModelSession owner) {
        final Session session;
        synchronized (this) {
            session = sessions.remove(owner);
        }
        if (session != null) {
            session.closeAll("disconnect");
        }
    }

    /** Deterministic scheduling seam used by contract tests. */
    public boolean dispatchOnce() {
        var current = settings();
        final Session selected;
        synchronized (this) {
            selected = nextReadySession(System.nanoTime());
        }
        if (selected == null) {
            return false;
        }
        visit(selected, current);
        return true;
    }

    private void run() {
        while (true) {
            synchronized (this) {
                while (!closed && sessions.values().stream().allMatch(Session::empty)) {
                    waitUninterruptibly(0);
                }
                if (closed) {
                    return;
                }
            }
            final boolean dispatched;
            try {
                dispatched = dispatchOnce();
            } catch (IllegalArgumentException invalidHotConfig) {
                synchronized (this) {
                    if (!closed) {
                        waitUninterruptibly(TimeUnit.MILLISECONDS.toMillis(100));
                    }
                }
                continue;
            }
            if (!dispatched) {
                synchronized (this) {
                    if (!closed) {
                        waitUninterruptibly(TimeUnit.MILLISECONDS.toMillis(100));
                    }
                }
            }
        }
    }

    private Session nextReadySession(long now) {
        var nonEmpty = sessions.values().stream().filter(value -> !value.empty()).toList();
        if (nonEmpty.isEmpty()) {
            return null;
        }
        for (var visited = 0; visited < nonEmpty.size(); visited++) {
            var candidate = nonEmpty.get(Math.floorMod(roundRobinIndex++, nonEmpty.size()));
            if (candidate.ready(now)) {
                return candidate;
            }
        }
        return null;
    }

    private void visit(Session session, Settings current) {
        final int initialBudget;
        synchronized (session) {
            if (session.closed || session.queue.isEmpty())
                return;
            var limited = session.queue.size() >= current.softLimit();
            session.observe(Limit.SOFT, limited);
            initialBudget = limited ? 1 : Integer.MAX_VALUE;
        }
        var budget = initialBudget;
        while (budget-- > 0) {
            long sentBytes = 0;
            var remove = false;
            var stop = false;
            var advance = false;
            LogicalPacket finishedPacket = null;
            List<LogicalPacket> abandonedPackets = List.of();
            CancellablePacket failedPacket = null;
            RuntimeException productionFailure = null;
            synchronized (session) {
                if (session.closed || session.queue.isEmpty()) {
                    return;
                }
                var queued = session.queue.peek();
                var packet = queued.packet;
                var cursor = session.cursor;
                boolean cancelled;
                if (!session.transport.isOpen()) {
                    abandonedPackets = session.detachAllLocked("connection-closed");
                    remove = true;
                } else if ((cancelled = packet.isCancelled()) || cursor >= packet.fragmentCount()) {
                    finishedPacket = session.detachHeadLocked(cancelled ? "cancelled" : "complete");
                    budget++;
                    advance = true;
                } else {
                    var estimate = packet.estimateFrameBytes(cursor);
                    if (estimate < 0)
                        return;
                    var unwritable = !session.transport.isWritable();
                    session.observe(Limit.WRITABLE, unwritable);
                    if (unwritable)
                        return;
                    var highWater = session.transport.highWatermarkBytes();
                    if (estimate <= highWater && wouldExceed(session.transport.pendingBytes(), estimate, highWater)) {
                        session.observe(Limit.WATER, true);
                        return;
                    }
                    OutboundFrame built;
                    try {
                        built = Objects.requireNonNull(packet.buildFragment(cursor), "buildFragment returned null");
                    } catch (RuntimeException failure) {
                        productionFailure = failure;
                        built = null;
                    }
                    if (built != null) {
                        var frame = built;
                        try (frame) {
                            var frameBytes = frame.size();
                            var pendingBytes = session.transport.pendingBytes();
                            var highWatermarkBytes = session.transport.highWatermarkBytes();
                            if (frameBytes <= 0 || frameBytes > FrameCodec.MAX_BODY_BYTES + 14 || pendingBytes < 0
                                || highWatermarkBytes < 0 || frameBytes > highWatermarkBytes) {
                                productionFailure =
                                    new IllegalStateException("Built resource frame cannot be dispatched: frame="
                                        + frameBytes + ", pending=" + pendingBytes + ", high=" + highWatermarkBytes);
                            } else if (pendingBytes > highWatermarkBytes - frameBytes) {
                                session.observe(Limit.WATER, true);
                                session.retryAtNanos = System.nanoTime() + RETRY_NANOS;
                                stop = true;
                            } else {
                                session.observe(Limit.WATER, false);
                                session.observeFrame(queued, frame, Frame.DISPATCH_ATTEMPT);
                                var result = session.transport.trySend(frame);
                                if (result == SendResult.SUCCESS) {
                                    session.observeFrame(queued, frame, Frame.DISPATCH_SUBMITTED);
                                    session.cursor++;
                                    session.retryAtNanos = 0;
                                    sentBytes = frameBytes;
                                    if (session.cursor >= packet.fragmentCount()) {
                                        if (queued.transfer != null && --queued.transfer.remaining == 0)
                                            NetworkTrace.transfer(trace, session.player, queued.transfer.id,
                                                Event.TRANSFER_DONE, "transport-submitted");
                                        finishedPacket = session.detachHeadLocked("complete");
                                    }
                                } else {
                                    session.observeFrame(queued, frame, Frame.DISPATCH_FAILED);
                                    if (!session.transport.isOpen()) {
                                        abandonedPackets = session.detachAllLocked("connection-closed");
                                        remove = true;
                                    } else if (result == SendResult.PERMANENT_FAILURE) {
                                        productionFailure =
                                            new IllegalStateException("Transport permanently rejected a frame");
                                    } else {
                                        session.retryAtNanos = System.nanoTime() + RETRY_NANOS;
                                        stop = true;
                                    }
                                }
                            }
                        }
                    }
                    if (productionFailure != null) {
                        if (queued.publication) {
                            // Later packets can depend on fragments the peer will never receive.
                            abandonedPackets = session.detachAllLocked("publication-failed");
                        } else {
                            finishedPacket = session.detachHeadLocked("production-failed");
                        }
                        if (packet instanceof CancellablePacket cancellable)
                            failedPacket = cancellable;
                        stop = true;
                    }
                }
            }
            closeDetached(finishedPacket);
            closeDetached(abandonedPackets);
            if (failedPacket != null) {
                reportProductionFailure(failedPacket, productionFailure);
            }
            if (remove) {
                removeSession(session);
                return;
            }
            if (stop) {
                return;
            }
            if (advance) {
                continue;
            }
            if (sentBytes > 0) {
                limiter.afterSuccessfulSend(session, sentBytes, current.bytesPerSecond());
            }
        }
    }

    private static void reportProductionFailure(CancellablePacket packet, RuntimeException failure) {
        try {
            packet.productionFailed(failure);
        } catch (RuntimeException callbackFailure) {
            YesSteveModel.LOGGER.error("Failed to report resource packet production failure", callbackFailure);
        }
    }

    private static void closeDetached(LogicalPacket packet) {
        if (packet != null) {
            try {
                packet.close();
            } catch (RuntimeException closeFailure) {
                YesSteveModel.LOGGER.error("Failed to close a detached resource packet", closeFailure);
            }
        }
    }

    private static void closeDetached(List<? extends LogicalPacket> packets) {
        packets.forEach(ResourceDispatchWorker::closeDetached);
    }

    private Settings settings() {
        return Objects.requireNonNull(settings.get(), "settings supplier returned null");
    }

    private static boolean wouldExceed(long pending, long next, long high) {
        return pending < 0 || next < 0 || high < 0 || pending > high - next;
    }

    private synchronized void removeSession(Session session) {
        sessions.values().removeIf(value -> value == session);
    }

    private void waitUninterruptibly(long millis) {
        var interrupted = false;
        while (!closed) {
            try {
                if (millis == 0) {
                    wait();
                } else {
                    wait(millis);
                }
                break;
            } catch (InterruptedException ignored) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        List<Session> abandoned = null;
        synchronized (this) {
            if (!closed) {
                closed = true;
                abandoned = new ArrayList<>(sessions.values());
                sessions.clear();
                notifyAll();
            }
        }
        try {
            if (abandoned != null) {
                abandoned.forEach(session -> session.closeAll("worker-closed"));
            }
        } finally {
            joinProducer();
        }
    }

    private void joinProducer() {
        var interrupted = false;
        while (thread.isAlive()) {
            try {
                thread.join();
            } catch (InterruptedException ignored) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private enum Limit {
        SOFT(Event.SOFT_ENTER, Event.SOFT_POLL, Event.SOFT_RESUME, Event.SOFT_END),
        WRITABLE(Event.WRITABLE_ENTER, Event.WRITABLE_POLL, Event.WRITABLE_RESUME, Event.WRITABLE_END),
        WATER(Event.WATER_ENTER, Event.WATER_POLL, Event.WATER_RESUME, Event.WATER_END);

        private static final Limit[] ALL = values();
        private final int bit = 1 << ordinal();
        private final Event enter;
        private final Event poll;
        private final Event resume;
        private final Event end;

        Limit(Event enter, Event poll, Event resume, Event end) {
            this.enter = enter;
            this.poll = poll;
            this.resume = resume;
            this.end = end;
        }
    }

    private final class Session {
        private final TransportPort transport;
        private final @Nullable UUID player;
        private final ArrayDeque<QueuedPacket> queue = new ArrayDeque<>();
        private int cursor;
        private long retryAtNanos;
        private int limits;
        private boolean publicationPending;
        private boolean closed;

        private Session(TransportPort transport, @Nullable UUID player) {
            this.transport = transport;
            this.player = player;
        }

        private void record(Event event, @Nullable String reason) {
            NetworkTrace.event(trace, event, player, reason);
        }

        private void observeFrame(QueuedPacket queued, OutboundFrame frame, Frame stage) {
            NetworkTrace.dispatchFrame(trace, frame, stage, player, queued.broadcast,
                queued.transfer == null ? 0 : queued.transfer.id);
        }

        private void observe(Limit limit, boolean blocked) {
            var wasBlocked = (limits & limit.bit) != 0;
            if (blocked) {
                limits |= limit.bit;
                record(wasBlocked ? limit.poll : limit.enter, wasBlocked ? null : "limited");
            } else if (wasBlocked) {
                limits &= ~limit.bit;
                record(limit.resume, "eligible");
            }
        }

        private void endLimits(int mask, String reason) {
            if ((limits & mask) == 0)
                return;
            for (var limit : Limit.ALL) {
                if ((limits & mask & limit.bit) != 0)
                    record(limit.end, reason);
            }
            limits &= ~mask;
        }

        private synchronized boolean empty() {
            return closed || queue.isEmpty();
        }

        private synchronized boolean ready(long now) {
            return !closed && !queue.isEmpty() && retryAtNanos <= now;
        }

        private void closeAll(String reason) {
            final List<LogicalPacket> abandoned;
            synchronized (this) {
                abandoned = detachAllLocked(reason);
            }
            closeDetached(abandoned);
        }

        private List<LogicalPacket> detachAllLocked(String reason) {
            if (closed) {
                return List.of();
            }
            closed = true;
            endLimits(-1, reason);
            var abandoned = queue.stream().map(QueuedPacket::packet).toList();
            queue.clear();
            cursor = 0;
            retryAtNanos = 0;
            return abandoned;
        }

        private LogicalPacket detachHeadLocked(String reason) {
            var finished = queue.remove().packet;
            endLimits(queue.isEmpty() ? -1 : Limit.WRITABLE.bit | Limit.WATER.bit, reason);
            cursor = 0;
            retryAtNanos = 0;
            return finished;
        }
    }

    private record QueuedPacket(LogicalPacket packet, boolean broadcast, @Nullable TransferProgress transfer,
        boolean publication) {
    }

    private static final class TransferProgress {
        private final long id;
        private int remaining;

        private TransferProgress(long id, int remaining) {
            this.id = id;
            this.remaining = remaining;
        }
    }

    public record Settings(int softLimit, int hardLimit, long bytesPerSecond) {
        public Settings {
            if (softLimit < 1 || softLimit >= hardLimit || hardLimit > 256) {
                throw new IllegalArgumentException("Dispatch limits must satisfy 1 <= soft < hard <= 256");
            }
            if (bytesPerSecond != 0 && bytesPerSecond < 32 * 1024) {
                throw new IllegalArgumentException("Bandwidth must be 0 or at least 32 KiB/s");
            }
        }
    }

    private final class BandwidthLimiter {
        private long nextNanos;

        private synchronized void afterSuccessfulSend(Session session, long bytes, long bytesPerSecond) {
            if (bytesPerSecond == 0 || bytes == 0) {
                return;
            }
            var now = System.nanoTime();
            nextNanos = Math.max(nextNanos, now);
            long delay = (long)Math.ceil((double)bytes * TimeUnit.SECONDS.toNanos(1) / bytesPerSecond);
            nextNanos = saturatingAdd(nextNanos, delay);
            delay = nextNanos - System.nanoTime();
            if (delay <= 0)
                return;
            session.record(Event.RATE_ENTER, "bandwidth-pacing");
            do {
                session.record(Event.RATE_POLL, null);
                LockSupport.parkNanos(delay);
            } while ((delay = nextNanos - System.nanoTime()) > 0);
            if (NetworkTrace.enabled(trace)) {
                synchronized (session) {
                    session.record(session.closed ? Event.RATE_END : Event.RATE_RESUME,
                        session.closed ? "session-closed" : "bandwidth-available");
                }
            }
        }

        private static long saturatingAdd(long left, long right) {
            return right > 0 && left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
        }
    }
}
