package com.elfmcys.ysm.diagnostics;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.testutil.LogCapture;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.List;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;

public final class TraceTestScope implements AutoCloseable {
    private final LogCapture capture = new LogCapture(YesSteveModel.LOGGER);
    private final AtomicLong clock = new AtomicLong();
    private final TraceRuntime runtime = new TraceRuntime(YesSteveModel.LOGGER, clock::get, Map.of());

    public TraceScope client() {
        return runtime.client(Map.of());
    }

    public TraceScope startServer() {
        return runtime.startServer(Map.of());
    }

    public void flush() {
        clock.addAndGet(TraceRuntime.WINDOW_NANOS);
        runtime.flushDue();
    }

    public List<LogEvent> events() {
        return capture.events();
    }

    public long count(Level level, String key) {
        var pattern = Pattern.compile("(?<![a-z0-9_-])" + Pattern.quote(key) + "=([0-9]+)");
        return events().stream().filter(event -> event.getLevel() == level)
            .map(event -> event.getMessage().getFormattedMessage()).flatMap(line -> pattern.matcher(line).results())
            .mapToLong(match -> Long.parseLong(match.group(1))).sum();
    }

    @Override
    public void close() {
        capture.close();
    }
}
