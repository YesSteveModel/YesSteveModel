package com.elfmcys.ysm.model.selection;

/** Tracks the later of the last model switch request and its first admission. */
public final class SwitchCooldown {
    private boolean hasLast;
    private long lastAt;

    public Base request(long now) {
        var base = new Base(hasLast, lastAt);
        admit(now);
        return base;
    }

    public void admit(long now) {
        hasLast = true;
        lastAt = now;
    }

    public void reset() {
        hasLast = false;
    }

    public record Base(boolean present, long at) {
        private static final long LOCAL_MILLIS = 300;
        private static final long REMOTE_MILLIS = 700;

        public boolean waiting(long now, boolean localContent) {
            return present && now - (at + (localContent ? LOCAL_MILLIS : REMOTE_MILLIS)) < 0;
        }
    }
}
