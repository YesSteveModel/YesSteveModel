package com.elfmcys.ysm.model.session.client;

import com.elfmcys.ysm.model.catalog.client.entry.ClientCatalogEntry;
import com.elfmcys.ysm.model.catalog.client.entry.ClientFailedCatalogEntry;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelPackDescriptor;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.resource.client.ModelTextureLimit;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Client presentation adapter; content lookup remains in the wrapped Catalog snapshot. */
public final class ClientCatalogSnapshot {
    private final CatalogSnapshot catalog;
    private final List<ClientFailedCatalogEntry> failed;
    private final RemotePublicationSnapshot publication;

    public ClientCatalogSnapshot(CatalogSnapshot catalog) {
        this(catalog, List.of());
    }

    public ClientCatalogSnapshot(CatalogSnapshot catalog, List<ClientFailedCatalogEntry> failed) {
        this(catalog, failed, null);
    }

    public ClientCatalogSnapshot(CatalogSnapshot catalog, List<ClientFailedCatalogEntry> failed,
        RemotePublicationSnapshot publication) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.failed = List.copyOf(failed);
        this.publication = publication;
    }

    public boolean permitsRuntimeContent(ModelId modelId) {
        var record = catalog.byModelId().get(modelId);
        if (record == null)
            return false;
        if (publication == null)
            return true;
        var entry = publication.entries().get(modelId);
        if (entry != null)
            return entry.runtimeContentAllowed();
        return false;
    }

    public boolean permitsRuntimeContent(PublishedModelId modelId) {
        return modelId instanceof PublishedModelId.Model model ? permitsRuntimeContent(model.hash())
            : catalog.intrinsicDefault() != null;
    }

    /** Rendering additionally depends on the selected representation and the current physical client. */
    public boolean permitsRendering(ModelId modelId) {
        return permitsRuntimeContent(modelId)
            && ModelTextureLimit.allows(catalog.byModelId().get(modelId).binding().content().modelFile());
    }

    public boolean permitsRendering(PublishedModelId modelId) {
        return modelId instanceof PublishedModelId.Model model ? permitsRendering(model.hash())
            : catalog.intrinsicDefault() != null
                && ModelTextureLimit.allows(catalog.intrinsicDefault().binding().content().modelFile());
    }

    ClientCatalogSnapshot refreshPresentation() {
        return new ClientCatalogSnapshot(catalog, failed, publication);
    }

    public static ClientCatalogSnapshot empty() {
        return new ClientCatalogSnapshot(CatalogSnapshot.empty());
    }

    public Map<ModelId, ClientCatalogEntry> models() {
        var result = new LinkedHashMap<ModelId, ClientCatalogEntry>();
        catalog.byModelId()
            .forEach((modelId, record) -> result.put(modelId, new ClientCatalogEntry(record, origin(record))));
        return Map.copyOf(result);
    }

    public List<ModelPackDescriptor> packs() {
        return catalog.packs();
    }

    public List<ClientFailedCatalogEntry> failed() {
        return failed;
    }

    public Optional<ClientCatalogEntry> find(ModelId modelId) {
        var record = catalog.byModelId().get(modelId);
        return record == null ? Optional.empty() : Optional.of(new ClientCatalogEntry(record, origin(record)));
    }

    public Optional<ClientCatalogEntry> find(PublishedModelId modelId) {
        if (modelId instanceof PublishedModelId.Model model)
            return find(model.hash());
        var record = catalog.intrinsicDefault();
        return record == null ? Optional.empty()
            : Optional.of(new ClientCatalogEntry(record, ClientCatalogEntry.Origin.BUILTIN));
    }

    public CatalogSnapshot catalog() {
        return catalog;
    }

    private static ClientCatalogEntry.Origin origin(CatalogRecord record) {
        var content = record.binding().content();
        var binding = content.storageBinding();
        if (binding != null) {
            return switch (binding.kind()) {
                case REMOTE -> ClientCatalogEntry.Origin.SERVER;
                case BUILTIN -> ClientCatalogEntry.Origin.BUILTIN;
                case LOCAL -> record.source() == null ? ClientCatalogEntry.Origin.MODELS
                    : localOrigin(record.source().key().root().rootKind());
            };
        }
        if (content instanceof ManagedContainer local)
            return localOrigin(local.location().rootKind());
        return localOrigin(record.location().rootKind());
    }

    private static ClientCatalogEntry.Origin localOrigin(CatalogRootKind kind) {
        return switch (kind) {
            case BUILTIN -> ClientCatalogEntry.Origin.BUILTIN;
            case MODELS -> ClientCatalogEntry.Origin.MODELS;
        };
    }
}
