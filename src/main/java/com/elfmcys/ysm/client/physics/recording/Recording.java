package com.elfmcys.ysm.client.physics.recording;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.physics.debug.PhysicsObservation.*;
import com.elfmcys.ysm.util.ThreadScheduling;
import java.io.IOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import org.jetbrains.annotations.Nullable;

/**
 * One main-thread receiver and one FIFO writer. A finish entry always fits, including the final failure if present. The
 * writer never visits the installation. Only the controller can revoke the observation.
 */
final class Recording implements Receiver {
    private record Entry(@Nullable Update update, @Nullable String end) {
    }

    final UUID id;
    final Path file;
    private final int limit;
    private final ArrayBlockingQueue<Entry> pending = new ArrayBlockingQueue<>(17);
    private int samples;
    private int events;
    private String reason;
    private Thread worker;
    private volatile String error;
    private boolean published;

    Recording(Path directory, int limit) {
        this.id = UUID.randomUUID();
        this.file = directory.resolve(id + ".jsonl");
        this.limit = limit;
    }

    void start(Header header) {
        worker = new Thread(ThreadScheduling.entry(ThreadScheduling.ThreadRole.PHYSICS_RECORDING,
            ThreadScheduling.ThreadPolicy.BELOW_NORMAL, () -> publish(header)), "YSM physics recording");
        worker.setDaemon(true);
        worker.start();
    }

    private void publish(Header header) {
        var part = file.resolveSibling(id + ".part");
        boolean owned = false;
        try {
            Files.createDirectories(file.getParent());
            try (var out = Files.newBufferedWriter(part, StandardOpenOption.CREATE_NEW)) {
                owned = true;
                write(header, out);
            }
            Files.move(part, file);
            published = true;
            owned = false;
        } catch (InterruptedException cancelled) {
            error = "Interrupted";
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            error = failure.getClass().getSimpleName();
            YesSteveModel.LOGGER.warn("Could not publish physics recording {}", id, failure);
        } finally {
            if (owned) {
                try {
                    Files.deleteIfExists(part);
                } catch (IOException | RuntimeException failure) {
                    YesSteveModel.LOGGER.warn("Could not clean up physics recording {}", id, failure);
                }
            }
        }
    }

    void write(Header header, Writer out) throws IOException, InterruptedException {
        var json = new RecordingJson(out, id, header);
        for (;;) {
            var entry = pending.take();
            if (entry.update != null)
                json.append(entry.update);
            if (entry.end != null) {
                json.finish(entry.end);
                return;
            }
        }
    }

    @Override
    public boolean accept(Update update) {
        if (!id.equals(update.id()) || reason != null)
            return false;
        if (error != null)
            return finish("OUTPUT_FAILED", null);
        if (update.result() instanceof Failure failure && failure.terminal()) {
            events++;
            return finish(failure.reason().name(), update);
        }
        // Only this thread enqueues. The consumer can only increase the observed free space.
        if (pending.remainingCapacity() <= 1)
            return finish("BACKLOG", null);
        pending.add(new Entry(update, null));
        if (update.result() instanceof Sample) {
            if (++samples == limit)
                return finish("SAMPLE_LIMIT", null);
        } else if (++events == 128) {
            return finish("EVENT_LIMIT", null);
        }
        return true;
    }

    @Override
    public void ended(UUID id, End end) {
        if (this.id.equals(id))
            finish(end.name(), null);
    }

    private boolean finish(String end, @Nullable Update terminal) {
        if (reason == null) {
            reason = end;
            pending.add(new Entry(terminal, end));
        }
        return false;
    }

    boolean stop(String end) {
        if (reason != null)
            return false;
        finish(end, null);
        return true;
    }

    boolean failed() {
        return error != null;
    }

    boolean running() {
        return worker.isAlive();
    }

    PhysicsRecordings.Status status() {
        boolean writing = running();
        // Only actual publication establishes success, even if a fatal error escaped the thread entry.
        String failure = !writing && !published && error == null ? "Aborted" : error;
        return new PhysicsRecordings.Status(id, samples, events, reason, writing, failure == null ? file : null,
            failure);
    }

    void cancelAndJoin() {
        worker.interrupt();
        awaitExit();
    }

    void awaitExit() {
        boolean interrupted = false;
        while (running()) {
            try {
                worker.join();
            } catch (InterruptedException ignored) {
                interrupted = true;
            }
        }
        if (interrupted)
            Thread.currentThread().interrupt();
    }
}
