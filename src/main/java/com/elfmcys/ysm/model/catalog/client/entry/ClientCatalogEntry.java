package com.elfmcys.ysm.model.catalog.client.entry;

import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogEntry;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.catalog.source.SourceObservation;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelRepresentation;
import java.util.Objects;
import org.jetbrains.annotations.Nullable;

/** Client presentation plus an internal content lease; representation identity is not exposed. */
public record ClientCatalogEntry(CatalogRecord record, Origin origin) {
    public ClientCatalogEntry {
        Objects.requireNonNull(record, "record");
        Objects.requireNonNull(origin, "origin");
    }

    public CatalogEntry entry() {
        return record.entry();
    }

    public ModelContent content() {
        return record.binding().content();
    }

    public @Nullable SourceObservation source() {
        return record.source();
    }

    public ModelId modelHash() {
        return entry().modelId();
    }

    public ModelRepresentation displayRepresentation() {
        return content().representation();
    }

    public String displayPath() {
        return entry().path().value();
    }

    public boolean builtin() {
        return origin == Origin.BUILTIN;
    }

    public boolean hasLocalSource() {
        return origin != Origin.SERVER;
    }

    public boolean authorizationRequired() {
        return entry().access() == CatalogAccess.AUTHORIZED;
    }

    public enum Origin {
        BUILTIN, MODELS, SERVER
    }
}
