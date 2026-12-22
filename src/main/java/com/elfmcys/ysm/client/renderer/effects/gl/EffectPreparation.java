package com.elfmcys.ysm.client.renderer.effects.gl;

import com.elfmcys.ysm.client.renderer.trace.RenderTrace;
import java.util.LinkedHashSet;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/**
 * Render-thread admission for both kinds of work. A worker publishes into its original reservation. Only that handoff
 * and the accounting for cancelled workers cross threads.
 *
 * <p>
 * Seam: [effect preparation](docs/architecture/rendering/overview.md#特效设备服务).
 */
public final class EffectPreparation {
    private static final int MAX_JOBS = 8;
    private static final long MAX_STAGING = 64L << 20;
    private static final int MAX_WAITING = 128;
    private static final int MAX_UPLOADS = 4;
    private static final long MAX_TRANSFER = 16L << 20;
    private static final long MAX_NANOS = 2_000_000;

    /** Outlives a reload or lost context. Only startup batches or outer frames renew the allowances. */
    public static final class Budget {
        private int count;
        private long bytes;
        private long frame;
        private long elapsed;
        private long transfer;
        private int uploads;
        private boolean synchronousStart;
        private boolean preferUpload;

        private synchronized boolean reserve(long size) {
            if (count >= MAX_JOBS || count != 0 && bytes + size > MAX_STAGING)
                return false;
            count++;
            bytes += size;
            return true;
        }

        private synchronized void release(long size, boolean finished) {
            bytes -= size;
            if (finished)
                count--;
        }

        public long frame() {
            return frame;
        }

        public void beginFrame() {
            frame++;
            elapsed = transfer = uploads = 0;
            synchronousStart = false;
        }

        boolean available() {
            return elapsed < MAX_NANOS;
        }

        void charge(long start) {
            elapsed += System.nanoTime() - start;
        }

        boolean canStart(boolean parallel) {
            return parallel || !synchronousStart;
        }

        void starting(boolean parallel) {
            synchronousStart |= !parallel;
        }

        private boolean upload(long size) {
            if (!available() || uploads >= MAX_UPLOADS || uploads > 0 && transfer + size > MAX_TRANSFER)
                return false;
            uploads++;
            transfer += size;
            return true;
        }
    }

    /** Subclasses own only frozen inputs and intermediate data, never an installation or render-thread handle. */
    abstract static class Job implements Runnable {
        private Budget budget;
        private long bytes;
        private volatile boolean cancelled;
        volatile boolean complete;
        private RenderTrace.Exit exit;
        private long start;
        private long end;

        abstract void prepare();

        abstract void dispose();

        final boolean cancelled() {
            return cancelled;
        }

        final void shrink(long remaining) {
            if (remaining < bytes) {
                budget.release(bytes - remaining, false);
                bytes = remaining;
            }
        }

        @Override
        public final void run() {
            try {
                if (!cancelled) {
                    if (exit != null)
                        start = System.nanoTime();
                    prepare();
                }
            } finally {
                if (exit != null)
                    end = System.nanoTime();
                synchronized (this) {
                    complete = true;
                    if (cancelled)
                        release();
                }
            }
        }

        final synchronized void discard() {
            cancelled = true;
            if (complete)
                release();
        }

        private void release() {
            try {
                dispose();
            } finally {
                budget.release(bytes, true);
                if (exit != null)
                    exit.released(start, end);
            }
        }
    }

    /** Frame pins may outlive the target reference. Retain only numeric milestones. */
    public static final class TraceUse {
        private final long session = RenderTrace.session();
        private final long source;
        private final int pass;
        private boolean selected;
        private boolean drawn;

        public TraceUse(long source, int pass) {
            this.source = source;
            this.pass = pass;
        }

        long source() {
            return session == RenderTrace.session() ? source : 0;
        }

        void select(long resource, long job, int reason) {
            if (!selected && session == RenderTrace.session()) {
                selected = true;
                RenderTrace.event("Selected", source, resource, job, 0, reason, pass);
            }
        }

        void draw(long resource, long job, int reason) {
            if (!drawn && session == RenderTrace.session()) {
                drawn = true;
                RenderTrace.event("FirstDraw", source, resource, job, 0, reason, pass);
            }
        }
    }

    /** One entry per shared program or image, independent of the number of targets or representations. */
    abstract static class Request<T extends Job> {
        T job;
        private long session;
        private long resource;
        private long work;

        final long traceId() {
            if (session != RenderTrace.session()) {
                session = RenderTrace.session();
                resource = RenderTrace.id();
                work = 0;
            }
            return resource;
        }

        final long traceJob() {
            return session == RenderTrace.session() ? work : 0;
        }

        final long demandJob() {
            traceId();
            if (work == 0)
                work = RenderTrace.id();
            return work;
        }

        final void endJob() {
            work = 0;
        }

        final void event(String label, int reason) {
            RenderTrace.event(label, 0, traceId(), traceJob(), 0, reason);
        }

        final void harvestTrace(int result) {
            Job completed = job;
            if (completed.exit != null)
                completed.exit.harvested(completed.start, completed.end);
            event("Harvest", result);
        }

        final RenderTrace.Span span(String label, int reason) {
            var span = RenderTrace.begin(label, false);
            if (span != null)
                span.work(0, traceId(), traceJob(), 0, reason);
            return span;
        }

        abstract long peakBytes();

        abstract T createJob();

        final void withdraw(EffectPreparation queue) {
            if (job == null)
                queue.waiting.remove(this);
            else {
                job.discard();
                job = null;
            }
        }

        private boolean dispatch(Executor executor, Budget budget) {
            long size = peakBytes();
            if (!budget.reserve(size)) {
                if (RenderTrace.enabled())
                    event("Deferred", 1);
                return false;
            }
            try {
                job = createJob();
                Job submitted = job;
                submitted.budget = budget;
                submitted.bytes = size;
                if (RenderTrace.enabled()) {
                    submitted.exit = new RenderTrace.Exit(demandJob());
                }
                executor.execute(submitted);
            } catch (RejectedExecutionException full) {
                if (RenderTrace.enabled())
                    event("Deferred", 2);
                job = null;
                budget.release(size, true);
                return false;
            } catch (RuntimeException | Error failure) {
                job = null;
                budget.release(size, true);
                throw failure;
            }
            Job accepted = job;
            if (accepted.exit != null)
                accepted.exit.dispatched(resource, size);
            return true;
        }
    }

    private final Executor workers;
    final Budget budget;
    private final LinkedHashSet<Request<?>> waiting = new LinkedHashSet<>();

    public EffectPreparation(Executor workers, Budget budget) {
        this.workers = workers;
        this.budget = budget;
    }

    boolean awaitingDispatch(Request<?> request) {
        return waiting.contains(request);
    }

    boolean offer(Request<?> request) {
        if (waiting.size() >= MAX_WAITING)
            return false;
        waiting.add(request);
        if (RenderTrace.enabled()) {
            request.demandJob();
            request.event("Queued", 0);
        }
        return true;
    }

    public void dispatch() {
        var iterator = waiting.iterator();
        while (iterator.hasNext()) {
            // Do not refill around an oversized head. Existing jobs can release their slots independently.
            if (!iterator.next().dispatch(workers, budget))
                return;
            iterator.remove();
        }
    }

    /** When both classes have work, alternate the first opportunity even after a single over-budget driver call. */
    public boolean imagesFirst(boolean programsReady, boolean imagesReady) {
        return budget.preferUpload = imagesReady && (!programsReady || !budget.preferUpload);
    }

    boolean upload(long size) {
        return budget.upload(size);
    }
}
