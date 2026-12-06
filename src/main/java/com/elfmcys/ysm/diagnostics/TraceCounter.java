package com.elfmcys.ysm.diagnostics;

/**
 * A fixed summary column declared once by its business domain. INFO slots are local to a category, ERROR slots are
 * shared across categories. A column is never created from an event's data.
 */
public final class TraceCounter {
    public static final int INFO_SLOTS = 512;
    public static final int ERROR_SLOTS = 128;
    private static final int NAME_LIMIT = 16;
    private static final TraceCounter[][] INFO = new TraceCounter[TraceCategory.BUSINESS_COUNT][INFO_SLOTS];
    private static final TraceCounter[] ERROR = new TraceCounter[ERROR_SLOTS];

    final TraceCategory category;
    final boolean error;
    final int slot;
    final String name;

    private TraceCounter(TraceCategory category, boolean error, int slot, String name) {
        this.category = category;
        this.error = error;
        this.slot = slot;
        this.name = name;
    }

    public static TraceCounter info(TraceCategory category, int slot, String name) {
        return register(INFO[category.ordinal()], category, false, slot, name);
    }

    public static TraceCounter error(TraceCategory category, int slot, String name) {
        if (category.ordinal() >= TraceCategory.BUSINESS_COUNT) {
            throw new IllegalArgumentException("Only business categories have error counters");
        }
        return register(ERROR, category, true, slot, name);
    }

    static TraceCounter at(TraceCategory category, boolean error, int slot) {
        return (error ? ERROR : INFO[category.ordinal()])[slot];
    }

    private static synchronized TraceCounter register(TraceCounter[] columns, TraceCategory category, boolean error,
        int slot, String name) {
        if (slot < 0 || slot >= columns.length || columns[slot] != null || name.length() > NAME_LIMIT
            || !name.matches("[a-z0-9][a-z0-9_-]*")) {
            throw new IllegalArgumentException("Invalid trace counter " + category + "/" + slot + "/" + name);
        }
        for (var column : columns) {
            if (column != null && column.category == category && column.name.equals(name)) {
                throw new IllegalArgumentException("Duplicate trace counter " + category + "/" + name);
            }
        }
        var counter = new TraceCounter(category, error, slot, name);
        columns[slot] = counter;
        return counter;
    }
}
