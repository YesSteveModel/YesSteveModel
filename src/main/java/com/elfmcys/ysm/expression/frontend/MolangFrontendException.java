package com.elfmcys.ysm.expression.frontend;

import java.io.Serial;
import java.util.Objects;

public final class MolangFrontendException extends Exception {
    @Serial
    private static final long serialVersionUID = 1L;

    public enum Kind {
        SYNTAX, UNSUPPORTED, LOWERING
    }

    private final Kind kind;
    private final MolangFrontend.SourceLocation location;
    private final int segmentIndex;
    private final int sourceOffset;
    private final String detail;

    MolangFrontendException(Kind kind, MolangFrontend.SourceLocation location, int sourceOffset, String message,
        Throwable cause) {
        this(kind, location, 0, sourceOffset, message, cause);
    }

    MolangFrontendException(Kind kind, MolangFrontend.SourceLocation location, int segmentIndex, int sourceOffset,
        String message, Throwable cause) {
        super(message(kind, location, sourceOffset, message), cause);
        this.kind = Objects.requireNonNull(kind, "kind");
        this.location = Objects.requireNonNull(location, "location");
        this.segmentIndex = segmentIndex;
        this.sourceOffset = sourceOffset;
        this.detail = message;
    }

    public Kind kind() {
        return kind;
    }

    public MolangFrontend.SourceLocation location() {
        return location;
    }

    public int sourceOffset() {
        return sourceOffset;
    }

    public int segmentIndex() {
        return segmentIndex;
    }

    public String detail() {
        return detail;
    }

    MolangFrontend.SourceFailure sourceFailure() {
        return sourceFailure(segmentIndex);
    }

    MolangFrontend.SourceFailure sourceFailure(int segment) {
        return new MolangFrontend.SourceFailure(location, segment, sourceOffset, detail);
    }

    private static String message(Kind kind, MolangFrontend.SourceLocation location, int sourceOffset, String detail) {
        return kind + " at " + location.value() + ':' + sourceOffset + ": " + detail;
    }
}
