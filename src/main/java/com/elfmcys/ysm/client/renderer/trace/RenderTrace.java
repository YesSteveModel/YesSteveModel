package com.elfmcys.ysm.client.renderer.trace;

import com.elfmcys.ysm.natives.NativeProfiler;
import java.nio.file.Path;
import java.util.HashMap;
import org.lwjgl.opengl.GL;
import com.elfmcys.ysm.client.GlOwner;

/** Render-thread capture. A span owns a row until both CPU submission and asynchronous collection finish. */
public final class RenderTrace {
    private static final HashMap<String, NativeProfiler.Location> locations = new HashMap<>();
    private static RenderTrace active;
    private static long generation;
    private static long sequence;
    private final long session = ++generation;
    private final TraceWriter writer;
    private final int detail;
    private GlOwner owner;
    private TimestampPool pool;
    private long frame, context, connection, call, parentCall;
    private long budget;
    private long connectionEpoch;
    private boolean inside;
    private int stage;
    private Span top;
    // A writer may catch up inside a lost subtree. Only its matching close restores the parent.
    private final Span suppressed = new Span();
    private int suppressedDepth;
    private final Exit[] exits = new Exit[16];

    private RenderTrace(Path path, int detail) {
        suppressed.trace = this;
        this.detail = detail;
        writer = new TraceWriter(path);
        writer.start();
    }

    public static boolean start(Path path, int detail) {
        if (active != null || !NativeProfiler.available() || TraceWriter.busy())
            return false;
        active = new RenderTrace(path, detail);
        return true;
    }

    public static boolean enabled() {
        return active != null;
    }

    public static void countDraw(int vertices) {
        var row = active.top;
        if (active.suppressedDepth == 0 && row != null) {
            row.draws++;
            row.vertices += vertices;
        }
    }

    public static boolean detail() {
        return active != null && active.detail > 0;
    }

    public static long id() {
        return active == null ? 0 : ++sequence;
    }

    public static long session() {
        return active == null ? 0 : active.session;
    }

    public static void frame() {
        var trace = active;
        if (trace == null)
            return;
        if (trace.writer.failed || trace.detail > 0 && trace.frame >= trace.detail) {
            stop();
            return;
        }
        trace.inside = true;
        trace.frame++;
        trace.sync();
        trace.collectExits(false);
        if (trace.pool != null)
            trace.pool.poll();
    }

    public static void budget(long frame) {
        active.budget = frame;
    }

    public static void leaveFrame() {
        if (active != null)
            active.inside = false;
    }

    public static void reset() {
        GlOwner.current();
        if (active != null)
            active.retire();
    }

    public static void stop() {
        GlOwner.current();
        var trace = active;
        if (trace != null) {
            trace.collectExits(true);
            active = null;
            trace.retire();
            trace.writer.finish();
        }
    }

    private void retire() {
        if (pool != null) {
            pool.release();
            pool = null;
        }
        owner = null;
    }

    private void sync() {
        var caps = GlOwner.current();
        long next;
        try {
            next = NativeProfiler.connectionId();
        } catch (LinkageError unavailable) {
            next = 0;
        }
        if (owner == caps && connection == next)
            return;
        retire();
        if (connection != next)
            connectionEpoch++;
        connection = next;
        owner = caps;
        context++;
        if (caps != null)
            pool = TimestampPool.create(GL.getCapabilities(), next);
    }

    public static Span world() {
        return begin("WORLD", false);
    }

    /**
     * Use fixed labels only. Close every non-null scope, including when its row was dropped. Only a disabled capture
     * returns null.
     */
    public static Span begin(String label, boolean gpu) {
        var trace = active;
        if (trace == null)
            return null;
        var row = trace.writer.reserve(trace.suppressedDepth != 0);
        if (row == null) {
            trace.suppressedDepth++;
            return trace.suppressed;
        }
        if ("WORLD".equals(label))
            trace.sync();
        row.open(trace, label);
        if (trace.connection != 0 && trace.owner == GlOwner.current()) {
            try {
                var location = locations.computeIfAbsent(label, NativeProfiler.Location::new);
                row.token = location.beginCpu();
                if (gpu && trace.pool != null)
                    trace.pool.begin(row, location);
            } catch (RuntimeException | LinkageError failure) {
                trace.retire();
            }
        }
        if (gpu && row.pool == null && row.status == Status.CPU)
            row.status = trace.connection == 0 ? Status.DISCONNECTED : Status.UNAVAILABLE;
        return row;
    }

    public static void event(String label, long source, long resource, long job, long bytes, int reason) {
        event(label, source, resource, job, bytes, reason, 0);
    }

    public static void event(String label, long source, long resource, long job, long bytes, int reason, int pass) {
        try (var row = begin(label, false)) {
            if (row != null && row != row.trace.suppressed) {
                row.work(source, resource, job, bytes, reason);
                row.pass = pass;
            }
        }
    }

    /** The worker owns only these numeric fields, never a render span, model or query. */
    public static final class Exit {
        private final long session = RenderTrace.session();
        private final long epoch = active.connectionEpoch;
        private final long job;
        private volatile long released;
        private long start;
        private long end;
        private boolean harvested;
        private boolean tracked;

        public Exit(long job) {
            this.job = job;
        }

        public void released(long start, long end) {
            this.start = start;
            this.end = end;
            released = System.nanoTime();
        }

        public void harvested(long start, long end) {
            if (tracked && !harvested && session == RenderTrace.session()) {
                harvested = true;
                record(start, end);
            }
        }

        // Track admission, not withdrawal. Stop must account for jobs still owned by live requests.
        public void dispatched(long resource, long bytes) {
            if (session != RenderTrace.session())
                return;
            try (var row = begin("Dispatch", false)) {
                if (row == active.suppressed)
                    return;
                row.work(0, resource, job, bytes, 0);
            }
            active.collectExits(false);
            for (int i = 0; i < active.exits.length; i++) {
                if (active.exits[i] == null) {
                    active.exits[i] = this;
                    tracked = true;
                    return;
                }
            }
            lost();
        }

        private void record(long start, long end) {
            if (epoch == active.connectionEpoch)
                background("Background", job, start, end);
            else
                lost();
        }

        private void lost() {
            long now = System.nanoTime();
            background("ExitLost", job, now, now);
        }

        private void publish() {
            if (!harvested && start != 0)
                record(start, end);
            background("Released", job, released, released);
        }
    }

    private void collectExits(boolean stopping) {
        for (int i = 0; i < exits.length; i++) {
            var exit = exits[i];
            if (exit == null)
                continue;
            if (exit.released != 0)
                exit.publish();
            else if (stopping)
                exit.lost();
            else
                continue;
            exits[i] = null;
        }
    }

    private static void background(String label, long job, long start, long end) {
        if (active == null)
            return;
        var row = active.writer.reserve(active.suppressedDepth != 0);
        if (row != null) {
            // Collection can run under an unrelated world or stage. Only the job identifies the work.
            row.reset(active, label);
            row.parentId = row.call = row.parentCall = row.stage = 0;
            row.job = job;
            row.cpuStart = start;
            row.cpuEnd = end;
            row.ready = true;
        }
    }

    enum Status {
        CPU, OK, LOCAL, DISCONNECTED, UNAVAILABLE, FULL, REJECTED, CLOCK, LOST
    }

    public static final class Span implements AutoCloseable {
        RenderTrace trace;
        Span parent;
        String kind;
        long id, frame, budget, call, parentCall, parentId, context, connection, cpuStart, cpuEnd, token;
        int stage, previousStage;
        long priorCall, priorParent;
        int vertices, variant, pass, width, height, output, program, draws, x, y, w, h, input;
        long source, resource, job, bytes;
        int reason, slot, item;
        long gpuStart, gpuEnd, collected;
        TimestampPool pool;
        Status status;
        boolean closed;
        volatile boolean ready;

        private void reset(RenderTrace owner, String label) {
            format = fbo = inputs = item = 0;
            java.util.Arrays.fill(textures, 0);
            trace = owner;
            kind = label;
            id = ++sequence;
            frame = owner.frame;
            budget = owner.budget;
            connection = owner.connection;
            context = owner.context;
            outside = !owner.inside;
            cpuEnd = token = source = resource = job = bytes = gpuStart = gpuEnd = collected = 0;
            vertices = variant = pass = width = height = output = program = draws = x = y = w = h = input = reason = 0;
            closed = false;
            status = Status.CPU;
        }

        private void open(RenderTrace owner, String label) {
            reset(owner, label);
            parent = owner.top;
            owner.top = this;
            parentId = parent == null ? 0 : parent.id;
            priorCall = owner.call;
            priorParent = owner.parentCall;
            previousStage = owner.stage;
            if ("WORLD".equals(label)) {
                owner.parentCall = priorCall;
                owner.call = id;
                owner.stage = 0;
            } else if ("A".equals(label))
                owner.stage = 1;
            else if ("B".equals(label))
                owner.stage = 2;
            call = owner.call;
            parentCall = owner.parentCall;
            stage = owner.stage;
            cpuStart = System.nanoTime();
        }

        boolean outside;
        int format, fbo, inputs;
        final int[] textures = new int[9];

        public void item(int item) {
            if (this == trace.suppressed)
                return;
            this.item = item;
        }

        public void target(int format, int fbo) {
            if (this == trace.suppressed)
                return;
            this.format = format;
            this.fbo = fbo;
        }

        public void texture(int unit, int name) {
            if (this == trace.suppressed)
                return;
            inputs |= 1 << unit;
            if (trace.detail > 0)
                textures[unit] = name;
        }

        public void work(long source, long resource, long job, long bytes, int reason) {
            if (this == trace.suppressed)
                return;
            this.source = source;
            this.resource = resource;
            this.job = job;
            this.bytes = bytes;
            this.reason = reason;
        }

        public void draw(int program, int variant, int pass, int width, int height, int input, int output, int count) {
            if (this == trace.suppressed)
                return;
            this.program = program;
            this.variant = variant;
            this.pass = pass;
            this.width = w = width;
            this.height = h = height;
            this.input = input;
            this.output = output;
            draws = count;
        }

        public void range(int x, int y, int width, int height) {
            if (this == trace.suppressed)
                return;
            this.x = x;
            this.y = y;
            w = width;
            h = height;
        }

        void complete(Status result) {
            pool = null;
            status = result;
            collected = trace.frame;
            if (closed)
                ready = true;
        }

        @Override
        public void close() {
            if (this == trace.suppressed) {
                trace.suppressedDepth--;
                return;
            }
            try {
                if (pool != null) {
                    if (trace.owner == GlOwner.current())
                        pool.end(this);
                    else
                        trace.retire();
                }
            } catch (RuntimeException | LinkageError failure) {
                trace.retire();
            } finally {
                try {
                    NativeProfiler.endCpu(token);
                } catch (RuntimeException | LinkageError unavailable) {
                    trace.retire();
                }
                if (cpuEnd == 0)
                    cpuEnd = System.nanoTime();
                trace.top = parent;
                trace.call = priorCall;
                trace.parentCall = priorParent;
                trace.stage = previousStage;
                parent = null;
                closed = true;
                if (pool == null)
                    ready = true;
            }
        }

        String csv() {
            return trace.session + "," + (trace.detail > 0 ? "detail" : "continuous") + "," + connection + "," + context
                + "," + frame + "," + outside + "," + call + "," + parentCall + "," + id + "," + parentId + "," + stage
                + "," + kind + "," + variant + "," + pass + "," + width + "," + height + "," + input + "," + output
                + "," + x + "," + y + "," + w + "," + h + "," + program + "," + draws + "," + source + "," + resource
                + "," + job + "," + bytes + "," + reason + "," + cpuStart + "," + cpuEnd + "," + gpuStart + "," + gpuEnd
                + "," + collected + "," + status + "," + format + "," + fbo + "," + inputs + "," + textures[0] + ","
                + textures[1] + "," + textures[2] + "," + textures[3] + "," + textures[4] + "," + textures[5] + ","
                + textures[6] + "," + textures[7] + "," + textures[8] + "," + vertices + "," + budget + "," + item;
        }
    }
}
