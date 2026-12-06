package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

/** Non-fatal fact from the source scan or from parsing authored Molang. */
public record RawModelDiagnostic(Kind kind, @Nullable MolangFrontend.SourceFailure sourceFailure) {
    public RawModelDiagnostic {
        Objects.requireNonNull(kind, "kind");
        if ((kind == Kind.MOLANG_SYNTAX_DEGRADED) != (sourceFailure != null)) {
            throw new IllegalArgumentException("Only Molang syntax diagnostics carry a source failure");
        }
    }

    public RawModelDiagnostic(Kind kind) {
        this(kind, null);
    }

    public static RawModelDiagnostic molangSyntax(MolangFrontend.SourceFailure failure) {
        return new RawModelDiagnostic(Kind.MOLANG_SYNTAX_DEGRADED, failure);
    }

    public enum Kind {
        UNKNOWN_AUDIO, INVALID_AUDIO, MOLANG_SYNTAX_DEGRADED
    }
}
