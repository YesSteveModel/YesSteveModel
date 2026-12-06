package com.elfmcys.ysm.model.catalog.snapshot;

import com.elfmcys.ysm.model.domain.CatalogRootIdentity;
import com.elfmcys.ysm.model.domain.ModelScanReport;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Fully built worker result with the source roots that established a baseline in this catalog lifetime. */
public record CatalogCandidate(CatalogIndexSnapshot index, CatalogSnapshot snapshot,
    Set<CatalogRootIdentity> observedRoots) {
    public CatalogCandidate(CatalogIndexSnapshot index, CatalogSnapshot snapshot) {
        this(index, snapshot, Set.of());
    }

    public CatalogCandidate {
        Objects.requireNonNull(index, "index");
        Objects.requireNonNull(snapshot, "snapshot");
        observedRoots = Set.copyOf(observedRoots);
        if (!index.packs().equals(snapshot.packs()) || !index.report().equals(snapshot.report())) {
            throw new IllegalArgumentException("Catalog index and content snapshot metadata do not match");
        }
    }

    public static CatalogCandidate empty() {
        var report = ModelScanReport.empty();
        return new CatalogCandidate(new CatalogIndexSnapshot(List.of(), List.of(), report),
            new CatalogSnapshot(Map.of(), List.of(), report));
    }
}
