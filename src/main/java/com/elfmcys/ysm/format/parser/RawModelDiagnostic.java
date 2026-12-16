package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsBindPose;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

/** Source-relative diagnostics survive capture and cache reuse without retaining parser state or exceptions. */
public record RawModelDiagnostic(Kind kind, String location, String detail, int segmentIndex, int sourceOffset) {
    public RawModelDiagnostic {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(detail, "detail");
        if (location.isBlank() || (kind == Kind.MOLANG_SYNTAX_DEGRADED ? segmentIndex < 0 || sourceOffset < 0
            : segmentIndex != -1 || sourceOffset != -1)) {
            throw new IllegalArgumentException("Invalid diagnostic location");
        }
    }

    public RawModelDiagnostic(Kind kind, String location, String detail) {
        this(kind, location, detail, -1, -1);
    }

    public static RawModelDiagnostic molangSyntax(MolangFrontend.SourceFailure failure) {
        return new RawModelDiagnostic(Kind.MOLANG_SYNTAX_DEGRADED, failure.location().value(), failure.detail(),
            failure.segmentIndex(), failure.sourceOffset());
    }

    public @Nullable MolangFrontend.SourceFailure sourceFailure() {
        return kind == Kind.MOLANG_SYNTAX_DEGRADED ? new MolangFrontend.SourceFailure(
            new MolangFrontend.SourceLocation(location), segmentIndex, sourceOffset, detail) : null;
    }

    static RawModelDiagnostic unanchoredMode2(String file, PhysicsBindPose.Bone bone,
        PhysicsBindPose.@Nullable Bone ancestor, boolean mirroredX) {
        var p = bone.positionMeters();
        var detail = "Unanchored Mode 2 bone " + bone.name() + ". Expected pivot [" + (float)p.x() + ", " + (float)p.y()
            + ", " + (float)p.z() + "] m. "
            + (ancestor == null ? "No ancestor has a rigid body."
                : "Nearest ancestor with a rigid body: " + ancestor.name() + ".")
            + " Connect directly to a body on that ancestor and lock translation to zero."
            + (mirroredX ? " Check for an unmirrored X coordinate." : "")
            + " Omit anchor_position or use anchor_bone = " + bone.name() + ".";
        return new RawModelDiagnostic(Kind.PHYSICS_MODE2_UNANCHORED, file, detail);
    }

    public boolean requiresCompilation() {
        return switch (kind) {
            case UNKNOWN_AUDIO, INVALID_AUDIO -> false;
            case MOLANG_SYNTAX_DEGRADED, PHYSICS_MODE2_UNANCHORED, IMAGE_RECOMPRESSION_FAILED -> true;
        };
    }

    public enum Kind {
        UNKNOWN_AUDIO, INVALID_AUDIO, MOLANG_SYNTAX_DEGRADED, PHYSICS_MODE2_UNANCHORED, IMAGE_RECOMPRESSION_FAILED
    }
}
