package com.elfmcys.ysm.format.parser;

import java.io.IOException;

/** Keeps the source member separate from exception text that may contain private host paths. */
public final class RawSourceFailure extends IOException {
    private final String member;

    RawSourceFailure(String member, String message, Throwable cause) {
        super(message, cause);
        this.member = member;
    }

    public String member() {
        return member;
    }
}
