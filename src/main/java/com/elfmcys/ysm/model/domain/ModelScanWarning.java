package com.elfmcys.ysm.model.domain;

import java.util.List;
import java.util.Objects;

/** Local scan details retain the catalog address and one source position per occurrence. */
public record ModelScanWarning(CatalogRootKind rootKind, String source, ModelId modelId, Kind kind,
    List<Detail> details) {
    public ModelScanWarning {
        Objects.requireNonNull(rootKind, "rootKind");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(modelId, "modelId");
        Objects.requireNonNull(kind, "kind");
        details = List.copyOf(details);
        if (details.isEmpty()) {
            throw new IllegalArgumentException("Expected at least one warning");
        }
    }

    public int occurrences() {
        return details.size();
    }

    public enum Kind {
        UNKNOWN_AUDIO, INVALID_AUDIO, MOLANG_SYNTAX_DEGRADED, PHYSICS_MODE2_UNANCHORED, IMAGE_RECOMPRESSION_FAILED,
        LARGE_TEXTURE
    }

    /** Only Molang has segment and UTF-16 offset coordinates. Other diagnostics use -1 for both. */
    public record Detail(String field, int segmentIndex, int sourceOffset, String reason) {
    }
}
