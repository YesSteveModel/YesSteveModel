package com.elfmcys.ysm.model.catalog.snapshot;

import com.elfmcys.ysm.format.schema.model.ModelFileConstant;
import com.elfmcys.ysm.format.schema.model.ModelFileView;
import com.elfmcys.ysm.model.catalog.content.AssetRef;
import com.elfmcys.ysm.model.catalog.content.ContentBinding;
import com.elfmcys.ysm.model.catalog.source.SourceObservation;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.domain.ModelId;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.jetbrains.annotations.Nullable;

public record CatalogRecord(CatalogEntry entry, CatalogLocation location, ContentBinding binding,
    @Nullable SourceObservation source) {
    public CatalogRecord {
        Objects.requireNonNull(entry, "entry");
        Objects.requireNonNull(location, "location");
        Objects.requireNonNull(binding, "binding");
        if (!entry.modelId().equals(binding.modelId())) {
            throw new IllegalArgumentException("Catalog entry does not match its binding");
        }
        if (!entry.path().value().equals(location.value()))
            throw new IllegalArgumentException("Catalog entry does not match its publication location");
    }

    public CatalogRecord(CatalogEntry entry, CatalogLocation location, ContentBinding binding) {
        this(entry, location, binding, null);
    }

    public CatalogRecord(CatalogLocation location, ContentBinding binding, @Nullable SourceObservation source) {
        this(localEntry(location, binding), location, binding, source);
    }

    public CatalogRecord(CatalogLocation location, ContentBinding binding) {
        this(localEntry(location, binding), location, binding);
    }

    public boolean selectableWith(Set<ModelId> grants) {
        return entry.access() == CatalogAccess.PUBLIC || grants.contains(entry.modelId());
    }

    private static CatalogEntry localEntry(CatalogLocation location, ContentBinding binding) {
        var path = new HierarchyPath(location.value());
        var content = binding.content();
        var view = content.modelFile();
        var metadata = view.getMetadata().getMetadata();
        return new CatalogEntry(binding.modelId(), path, CatalogAccess.PUBLIC,
            new CatalogPresentation(metadata == null ? "" : metadata.name(),
                metadata == null ? "" : metadata.tips().orElse(""),
                asset(view, ModelFileConstant.THUMB_ICON_CHUNK_NAME, AssetRef.Kind.ICON),
                asset(view, ModelFileConstant.THUMB_BUTTON_CHUNK_NAME, AssetRef.Kind.PREVIEW)));
    }

    private static Optional<AssetRef> asset(ModelFileView view, String name, AssetRef.Kind kind) {
        var chunk = view.getFileView().getAssetView().getChunkInfo(name);
        if (chunk == null || chunk.hash() == null || chunk.hash().length != Hash256.SIZE) {
            return Optional.empty();
        }
        return Optional.of(
            new AssetRef(kind, name, new Hash256(chunk.hash()), chunk.size(), chunk.decodeSize(), chunk.encoding()));
    }
}
