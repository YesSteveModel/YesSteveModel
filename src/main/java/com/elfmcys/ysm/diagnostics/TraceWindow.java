package com.elfmcys.ysm.diagnostics;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.apache.logging.log4j.Level;
import org.jetbrains.annotations.Nullable;

/** Two instances per bucket alternate between collection and reporting. */
final class TraceWindow {
    private static final int SAMPLE_COUNT = 4;
    private static final int PEER_LIMIT = 512;
    private static final int TRANSFER_LIMIT = 128;

    private final TraceCategory category;
    private final boolean error;
    private final long[] totals;
    private final Sample[] samples;
    private final boolean sampleByColumn;
    private int sampleCount;
    private int categoryMask;
    private long omitted;
    private final int sampleBytes;
    private boolean pending;
    private long started;
    private Map<UUID, TraceWindow> peers;
    private Map<Transfer, TraceWindow> transfers;
    private long ungrouped;

    TraceWindow(TraceCategory category, boolean error) {
        this(category, error, false);
    }

    private TraceWindow(TraceCategory category, boolean error, boolean sampleByColumn) {
        this.category = category;
        this.error = error;
        totals = new long[error ? TraceCounter.ERROR_SLOTS : TraceCounter.INFO_SLOTS];
        this.sampleByColumn = sampleByColumn;
        samples = new Sample[sampleByColumn ? totals.length : SAMPLE_COUNT];
        sampleBytes = error ? 256 : 128;
    }

    void count(long now, TraceCounter counter, long amount, String detail, Supplier<String> sample, Throwable failure) {
        start(now);
        categoryMask |= counter.category.bit;
        totals[counter.slot] += amount;
        if (detail == null && sample == null && failure == null)
            return;
        var sampleIndex = sampleByColumn ? counter.slot : sampleCount;
        if (sampleIndex == samples.length || samples[sampleIndex] != null) {
            omitted++;
            return;
        }
        try {
            var value = new StringBuilder(sampleBytes);
            int remaining = sampleBytes;
            boolean modelFailure = failure != null && counter.category.describesModelFailure();
            if (failure != null && !modelFailure)
                remaining -= TraceText.append(value, failure.getClass().getName() + " ", remaining / 3);
            var subject = sample != null ? sample.get() : detail;
            if (subject != null)
                remaining -= TraceText.append(value, subject, failure == null ? remaining : remaining / 2);
            if (modelFailure) {
                TraceText.appendFailure(value, failure, remaining);
            } else if (failure != null && remaining > 1) {
                value.append(' ');
                var message = failure.getMessage();
                if (message != null)
                    TraceText.append(value, message, remaining - 1);
            }
            samples[sampleIndex] = new Sample(counter, value.toString());
            sampleCount++;
        } catch (RuntimeException | LinkageError | AssertionError failureToDescribe) {
            omitted++;
        }
    }

    void countFor(long now, @Nullable UUID peer, long transfer, TraceCounter counter, @Nullable TraceCounter units,
        long amount, @Nullable Supplier<String> sample) {
        start(now);
        if (peer != null) {
            if (peers == null)
                peers = new LinkedHashMap<>();
            var window = group(peers, peer, PEER_LIMIT);
            if (window == null) {
                ungrouped++;
                window = this;
            }
            window.countPair(now, counter, units, amount, sample);
        }
        if (transfer != 0) {
            if (transfers == null)
                transfers = new LinkedHashMap<>();
            var window = group(transfers, new Transfer(peer, transfer), TRANSFER_LIMIT);
            if (window != null)
                window.countPair(now, counter, units, amount, sample);
            else {
                ungrouped++;
                if (peer == null)
                    countPair(now, counter, units, amount, sample);
            }
        }
    }

    private void countPair(long now, TraceCounter counter, TraceCounter units, long amount, Supplier<String> sample) {
        count(now, counter, units == null ? amount : 1, null, sample, null);
        if (units != null && amount != 0)
            count(now, units, amount, null, null, null);
    }

    private <K> TraceWindow group(Map<K, TraceWindow> groups, K key, int limit) {
        var window = groups.get(key);
        if (window == null && groups.size() < limit) {
            window = new TraceWindow(category, false, true);
            groups.put(key, window);
        }
        return window;
    }

    private void start(long now) {
        if (!pending) {
            started = now;
            pending = true;
        }
    }

    boolean due(long now) {
        return pending && now - started >= TraceRuntime.WINDOW_NANOS;
    }

    void write(TraceHostLog host, TraceScope.Display display, String origin, long now) {
        long durationMs = (now - started) / 1_000_000;
        var header = "origin=" + origin + " window-ms=" + durationMs;
        write(new Line(host, display, header));
        if (peers != null)
            peers.forEach((peer, window) -> window.write(new Line(host, display, header + " peer=" + peer)));
        if (transfers != null) {
            transfers.forEach((transfer, window) -> {
                var peer = transfer.peer == null ? "" : " peer=" + transfer.peer;
                window
                    .write(new Line(host, display, header + peer + " transfer=" + Long.toUnsignedString(transfer.id)));
            });
        }
    }

    private void write(Line line) {
        for (int slot = 0; slot < totals.length; slot++) {
            long total = totals[slot];
            if (total != 0) {
                var counter = TraceCounter.at(category, error, slot);
                line.append(counter.category.bit, key(counter) + "=" + encodeCount(total));
            }
        }
        if (omitted != 0)
            line.append(categoryMask, "samples-omitted=" + encodeCount(omitted));
        if (ungrouped != 0)
            line.append(category.bit, "grouping-omitted=" + encodeCount(ungrouped));
        for (var sample : samples) {
            if (sample == null)
                continue;
            line.append(sample.counter.category.bit,
                "sample-" + key(sample.counter) + "[" + TraceText.utf8Bytes(sample.text) + "]=" + sample.text);
        }
        line.emit();
    }

    private String key(TraceCounter counter) {
        return error ? counter.category.name().toLowerCase(java.util.Locale.ROOT) + "." + counter.name : counter.name;
    }

    private static String encodeCount(long count) {
        // Keep normal quantities readable and bound every 64-bit quantity to 18 columns.
        return count < 0 || count > 9_999_999_999_999_999L ? "0x" + Long.toHexString(count) : Long.toString(count);
    }

    void clear() {
        if (!pending)
            return;
        pending = false;
        Arrays.fill(totals, 0);
        Arrays.fill(samples, 0, sampleByColumn ? samples.length : sampleCount, null);
        sampleCount = 0;
        categoryMask = 0;
        omitted = 0;
        ungrouped = 0;
        if (peers != null)
            peers.clear();
        if (transfers != null)
            transfers.clear();
    }

    private final class Line {
        private final TraceHostLog host;
        private final TraceScope.Display display;
        private final String header;
        private final StringBuilder text = new StringBuilder();
        private int categoryMask;
        private int bytes;

        Line(TraceHostLog host, TraceScope.Display display, String header) {
            this.host = host;
            this.display = display;
            this.header = header;
        }

        void append(int fieldMask, String field) {
            int fieldBytes = TraceText.utf8Bytes(field);
            if (bytes + fieldBytes + 1 > TraceHostLog.BODY_BYTES)
                emit();
            if (bytes == 0) {
                text.append(header);
                bytes = header.length();
            }
            text.append(' ').append(field);
            bytes += 1 + fieldBytes;
            categoryMask |= fieldMask;
        }

        void emit() {
            if (bytes == 0)
                return;
            String scope = error ? TraceHostLog.scopeNames(categoryMask) : category.name();
            host.write(display, error ? Level.ERROR : Level.INFO, scope, text.toString());
            text.setLength(0);
            bytes = 0;
            categoryMask = 0;
        }
    }

    private record Sample(TraceCounter counter, String text) {
    }

    private record Transfer(@Nullable UUID peer, long id) {
    }
}
