package com.elfmcys.ysm.model.storage;

import java.util.Objects;

/** Selects a fixed store from provenance captured by the admitted content. */
@FunctionalInterface
public interface PreviewStorage {
    PreviewStore forBinding(ContentStorageBinding binding);

    static PreviewStorage routed() {
        return binding -> Objects.requireNonNull(binding, "Storage provenance").previews();
    }
}
