package com.elfmcys.ysm.diagnostics;

public enum TraceCategory {
    NETWORK, STORAGE, RESOURCE, ENTITY, ANIMATION, GUI, DEBUG;

    static final int BUSINESS_COUNT = ANIMATION.ordinal() + 1;
    static final int SERVER_MASK = (1 << (ENTITY.ordinal() + 1)) - 1;
    static final int CLIENT_MASK = (1 << DEBUG.ordinal()) - 1;

    final int bit = 1 << ordinal();

    boolean describesModelFailure() {
        return this == RESOURCE || this == ENTITY || this == ANIMATION;
    }
}
