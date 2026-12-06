package com.elfmcys.ysm.client.gui.overlay;

import java.util.Arrays;
import org.apache.logging.log4j.Level;

/** The display keeps its most recent submissions in one bounded ring. */
final class TraceOverlayRecords {
    private static final int CAPACITY = 64;
    private static final DisplayRecord[] EMPTY = new DisplayRecord[0];

    private final DisplayRecord[] records = new DisplayRecord[CAPACITY];
    private volatile boolean visible;
    private int next;
    private int size;

    boolean isVisible() {
        return visible;
    }

    synchronized boolean setVisible(boolean visible) {
        if (this.visible == visible)
            return false;
        clear();
        this.visible = visible;
        return true;
    }

    synchronized void clear() {
        Arrays.fill(records, null);
        next = 0;
        size = 0;
    }

    synchronized void accept(long timeMillis, Level level, String scope, String content) {
        if (!visible)
            return;
        records[next] = new DisplayRecord(timeMillis, level, scope, content);
        next = (next + 1) % CAPACITY;
        size = Math.min(size + 1, CAPACITY);
    }

    /** Borrows only the newest records that could contribute a row. */
    synchronized DisplayRecord[] latest(int limit) {
        int count = Math.min(size, limit);
        if (count == 0)
            return EMPTY;
        var snapshot = new DisplayRecord[count];
        for (int index = 0; index < count; index++)
            snapshot[index] = records[(next + CAPACITY - 1 - index) % CAPACITY];
        return snapshot;
    }

    record DisplayRecord(long timeMillis, Level level, String scope, String content) {
    }
}
