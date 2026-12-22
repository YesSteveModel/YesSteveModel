package com.elfmcys.ysm.client.renderer.trace;

import com.elfmcys.ysm.client.GlOwner;
import com.elfmcys.ysm.client.GlOwner.Kind;
import com.elfmcys.ysm.client.renderer.trace.RenderTrace.Span;
import com.elfmcys.ysm.client.renderer.trace.RenderTrace.Status;
import com.elfmcys.ysm.natives.NativeProfiler;
import org.lwjgl.opengl.GLCapabilities;

import static org.lwjgl.opengl.GL44C.*;

/** Paired reservations and an independent submission FIFO preserve nested timestamp order. */
final class TimestampPool {
    static final int LIMIT = 256;
    private final GlOwner owner = GlOwner.require();
    private final int[] queries = new int[2048];
    private final Span[] pairs = new Span[queries.length / 2];
    private final int[] free = new int[pairs.length];
    private final int[] order = new int[queries.length];
    private final boolean queryBuffer;
    private final long connection;
    private final int context;
    private int available = free.length;
    private int head, size;
    private boolean sealed, released;
    private long previous;

    static TimestampPool create(GLCapabilities caps, long connection) {
        if (connection == 0 || caps.glQueryCounter == 0 || caps.glGetQueryObjectui64v == 0
            || caps.glGetQueryObjectiv == 0 || caps.glGetQueryiv == 0 || caps.glGenQueries == 0
            || caps.glDeleteQueries == 0
            || (caps.OpenGL44 || caps.GL_ARB_query_buffer_object) && caps.glBindBuffer == 0)
            return null;
        try {
            if (glGetQueryi(GL_TIMESTAMP, GL_QUERY_COUNTER_BITS) != 64)
                return null;
            long anchor = caps.glGetInteger64v == 0 ? 0 : glGetInteger64(GL_TIMESTAMP);
            // A missing clock anchor rules out timeline placement, but not an elapsed pair.
            if (anchor <= 0)
                return new TimestampPool(caps, connection, -1);
            int ctx = NativeProfiler.openGpu(connection, anchor);
            return ctx < 0 ? null : new TimestampPool(caps, connection, ctx);
        } catch (RuntimeException | LinkageError failure) {
            return null;
        }
    }

    private TimestampPool(GLCapabilities caps, long connection, int context) {
        this.connection = connection;
        this.context = context;
        queryBuffer = caps.OpenGL44 || caps.GL_ARB_query_buffer_object;
        for (int i = 0; i < free.length; i++)
            free[i] = i;
        glGenQueries(queries);
        for (int query : queries) {
            if (query == 0) {
                release();
                break;
            }
        }
    }

    void begin(Span row, NativeProfiler.Location location) {
        if (sealed)
            return;
        if (available == 0) {
            row.status = Status.FULL;
            return;
        }
        int slot = free[available - 1];
        if (context >= 0 && !location.beginGpu(connection, context, 2 * slot)) {
            row.status = Status.REJECTED;
            return;
        }
        available--;
        pairs[slot] = row;
        row.slot = slot;
        row.pool = this;
        issue(2 * slot);
    }

    private void issue(int endpoint) {
        glQueryCounter(queries[endpoint], GL_TIMESTAMP);
        order[(head + size++) % order.length] = endpoint;
    }

    void end(Span row) {
        int endpoint = 2 * row.slot + 1;
        issue(endpoint);
        if (context >= 0 && !NativeProfiler.gpuEnd(connection, context, endpoint))
            seal(Status.LOST);
    }

    void poll() {
        if (size == 0 || sealed)
            return;
        int buffer = 0;
        try {
            if (queryBuffer) {
                buffer = glGetInteger(GL_QUERY_BUFFER_BINDING);
                if (buffer != 0)
                    glBindBuffer(GL_QUERY_BUFFER, 0);
            }
            for (int i = 0; size > 0 && i < LIMIT; i++) {
                int endpoint = order[head];
                int query = queries[endpoint];
                if (glGetQueryObjecti(query, GL_QUERY_RESULT_AVAILABLE) == 0)
                    break;
                long time = glGetQueryObjectui64(query, GL_QUERY_RESULT);
                if (time < previous || time <= 0) {
                    seal(Status.CLOCK);
                    break;
                }
                previous = time;
                if (context >= 0 && !NativeProfiler.gpuTime(connection, context, endpoint, time)) {
                    seal(Status.LOST);
                    break;
                }
                int slot = endpoint / 2;
                var row = pairs[slot];
                if ((endpoint & 1) == 0)
                    row.gpuStart = time;
                else {
                    row.gpuEnd = time;
                    pairs[slot] = null;
                    free[available++] = slot;
                    row.complete(context < 0 ? Status.LOCAL : Status.OK);
                }
                head = (head + 1) % order.length;
                size--;
            }
        } catch (RuntimeException | LinkageError failure) {
            seal(Status.LOST);
        } finally {
            if (buffer != 0)
                glBindBuffer(GL_QUERY_BUFFER, buffer);
        }
    }

    private void seal(Status reason) {
        sealed = true;
        for (int i = 0; i < pairs.length; i++) {
            if (pairs[i] != null) {
                pairs[i].complete(reason);
                pairs[i] = null;
            }
        }
    }

    void release() {
        if (released)
            return;
        released = true;
        seal(Status.LOST);
        owner.retire(Kind.QUERY, queries);
    }
}
