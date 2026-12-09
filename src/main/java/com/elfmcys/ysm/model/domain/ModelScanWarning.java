package com.elfmcys.ysm.model.domain;

import java.util.List;
import java.util.Objects;

/** Non-fatal source-quality fact attached to one catalog build. */
public record ModelScanWarning(CatalogRootKind rootKind, String source, ModelId modelId, Kind kind, int occurrences,
    List<SyntaxDetail> syntaxDetails) {
    public ModelScanWarning {
        Objects.requireNonNull(rootKind, "rootKind");
        source = Objects.requireNonNullElse(source, "");
        Objects.requireNonNull(modelId, "modelId");
        Objects.requireNonNull(kind, "kind");
        if (occurrences <= 0) {
            throw new IllegalArgumentException("Warning occurrences must be positive");
        }
        syntaxDetails = List.copyOf(syntaxDetails);
        if (syntaxDetails.size() != (kind == Kind.MOLANG_SYNTAX_DEGRADED ? occurrences : 0)) {
            throw new IllegalArgumentException("Molang syntax warnings require one location per occurrence");
        }
    }

    public enum Kind {
        UNKNOWN_AUDIO, INVALID_AUDIO, MOLANG_SYNTAX_DEGRADED, PHYSICS_MODE2_UNANCHORED
    }

    public record SyntaxDetail(String field, int segmentIndex, int sourceOffset, String reason) {
    }
}
