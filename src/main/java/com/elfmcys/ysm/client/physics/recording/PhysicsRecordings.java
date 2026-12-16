package com.elfmcys.ysm.client.physics.recording;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.client.physics.debug.PhysicsDebugController;
import java.nio.file.Path;
import java.util.UUID;
import org.jetbrains.annotations.Nullable;

/**
 * <p>
 * Execution: main thread only. Commands and tick poll the same job. Only controlled close waits for I/O.
 * <p>
 * Ownership: the client service retains at most one live recording or its last receipt. No connection callback survives
 * a disconnect.
 * <p>
 * Seam: [recording lifetime](docs/architecture/runtime/overview.md#穿戴录制写出).
 */
public final class PhysicsRecordings implements AutoCloseable {
    public sealed interface Start {}

    public record Destination(UUID id, Path file) implements Start {
    }

    public enum Refusal implements Start {
        BUSY, OTHER_TARGET, UNAVAILABLE, START_FAILED
    }

    /** While writing, the file is only a proposed destination. A null reason indicates active reception. */
    public record Status(UUID id, int samples, int events, @Nullable String reason, boolean writing,
        @Nullable Path file, @Nullable String error) {
    }

    private final Path directory;
    private Recording current;
    private Status last;
    private boolean closed;

    public PhysicsRecordings(Path directory) {
        this.directory = directory;
    }

    /** A destination confirms acceptance only. A failed start never takes over an existing manual selection. */
    public Start start(AnimatableEntity<?> player, int limit) {
        tick();
        if (closed)
            return Refusal.UNAVAILABLE;
        if (current != null)
            return Refusal.BUSY;
        var target = PhysicsDebugController.target();
        if (target != null && target != player)
            return Refusal.OTHER_TARGET;
        var job = new Recording(directory, limit);
        try {
            var header = PhysicsDebugController.observe(player, job.id, job);
            if (header == null)
                return Refusal.UNAVAILABLE;
            job.start(header);
            current = job;
            last = null;
            return new Destination(job.id, job.file);
        } catch (RuntimeException failure) {
            YesSteveModel.LOGGER.warn("Could not start physics recording", failure);
            return Refusal.START_FAILED;
        } finally {
            if (current != job)
                PhysicsDebugController.stopObserving(job.id);
        }
    }

    public boolean stop() {
        tick();
        if (current == null || !current.stop("MANUAL"))
            return false;
        PhysicsDebugController.stopObserving(current.id);
        return true;
    }

    public @Nullable Status status() {
        tick();
        return current == null ? last : current.status();
    }

    public void tick() {
        var job = current;
        if (job == null)
            return;
        boolean finished = !job.running();
        if ((finished || job.failed()) && job.stop("OUTPUT_FAILED"))
            PhysicsDebugController.stopObserving(job.id);
        if (finished) {
            last = job.status();
            current = null;
        }
    }

    @Override
    public void close() {
        closed = true;
        tick();
        var job = current;
        if (job == null)
            return;
        current = null;
        try {
            if (job.stop("CLOSED"))
                PhysicsDebugController.stopObserving(job.id);
        } finally {
            job.cancelAndJoin();
        }
    }
}
