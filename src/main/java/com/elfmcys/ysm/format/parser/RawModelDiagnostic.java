package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

/** Non-fatal fact from a raw source scan or compilation. */
public record RawModelDiagnostic(Kind kind, @Nullable MolangFrontend.SourceFailure sourceFailure,
    @Nullable String physicsBone) {
    public RawModelDiagnostic {
        Objects.requireNonNull(kind, "kind");
        if ((kind == Kind.MOLANG_SYNTAX_DEGRADED) != (sourceFailure != null)) {
            throw new IllegalArgumentException("Only Molang syntax diagnostics carry a source failure");
        }
        if ((kind == Kind.PHYSICS_MODE2_UNANCHORED) != (physicsBone != null)) {
            throw new IllegalArgumentException("Only Mode 2 support diagnostics carry a physics bone");
        }
    }

    public RawModelDiagnostic(Kind kind) {
        this(kind, null, null);
    }

    public static RawModelDiagnostic molangSyntax(MolangFrontend.SourceFailure failure) {
        return new RawModelDiagnostic(Kind.MOLANG_SYNTAX_DEGRADED, failure, null);
    }

    public static RawModelDiagnostic unanchoredMode2(String bone) {
        return new RawModelDiagnostic(Kind.PHYSICS_MODE2_UNANCHORED, null, bone);
    }

    public boolean requiresCompilation() {
        return kind == Kind.MOLANG_SYNTAX_DEGRADED || kind == Kind.PHYSICS_MODE2_UNANCHORED;
    }

    public enum Kind {
        UNKNOWN_AUDIO, INVALID_AUDIO, MOLANG_SYNTAX_DEGRADED, PHYSICS_MODE2_UNANCHORED
    }
}
