package com.elfmcys.ysm.client.entity;

/** The ordinary installation opportunity belongs to the world subject, across all its model sessions. */
final class WorldInstallationSchedule {
    private final int period;
    private final int phase;
    private long decidedFrame = Long.MIN_VALUE;
    private long checkedPeriod;

    WorldInstallationSchedule(int period, int phase) {
        this.period = period;
        this.phase = phase;
    }

    boolean check(long frame, int entityTick, float partialTick, boolean immutable, boolean pausedTextureChange) {
        boolean first = decidedFrame == Long.MIN_VALUE;
        if (decidedFrame == frame || !first && !immutable)
            return false;
        decidedFrame = frame;
        if (period == 0)
            return true;
        long current = (long)Math.floor((entityTick + (double)partialTick) / period - phase / 101.0);
        if (!first && current <= checkedPeriod)
            return pausedTextureChange;
        checkedPeriod = current;
        return true;
    }
}
