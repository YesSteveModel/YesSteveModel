package com.elfmcys.ysm.model.catalog.source;

import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.parser.RawModelDiagnostic;
import com.elfmcys.ysm.model.catalog.RawModelImporter;
import com.elfmcys.ysm.model.catalog.content.ConvertedContainerAdmission;
import com.elfmcys.ysm.model.catalog.content.DirectContainerAdmission;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexEntry;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.CatalogRootIdentity;
import com.elfmcys.ysm.model.storage.ContentStorageBinding;
import com.elfmcys.ysm.model.storage.ConvertedObjectStore;
import com.elfmcys.ysm.model.storage.ConvertedSourceIndex;
import com.elfmcys.ysm.model.storage.ConvertedSourceIndexStore;
import com.elfmcys.ysm.model.storage.ModelStorageInfra;
import com.elfmcys.ysm.natives.legacy.LegacyModelImportException;
import com.elfmcys.ysm.natives.legacy.LegacyModelImporter;
import com.elfmcys.ysm.natives.storage.NativeCacheCatalog;
import com.google.common.base.Suppliers;
import java.io.IOException;
import java.nio.file.FileSystemException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import org.jetbrains.annotations.Nullable;

public final class ModelSourceResolver {
    private final ModelStorageInfra storage;
    private final RawModelImporter importer;
    private final LegacyModelImporter legacyImporter;
    private final ConvertedSourceIndexStore indexes;
    private final ConvertedObjectStore objects;

    public ModelSourceResolver(RawModelImporter importer, ConvertedSourceIndexStore indexes,
        ConvertedObjectStore objects) {
        this(importer, new LegacyModelImporter(), indexes, objects);
    }

    public ModelSourceResolver(RawModelImporter importer, LegacyModelImporter legacyImporter,
        ConvertedSourceIndexStore indexes, ConvertedObjectStore objects) {
        this.storage = null;
        this.importer = Objects.requireNonNull(importer, "importer");
        this.legacyImporter = Objects.requireNonNull(legacyImporter, "legacyImporter");
        this.indexes = Objects.requireNonNull(indexes, "indexes");
        this.objects = Objects.requireNonNull(objects, "objects");
    }

    public ModelSourceResolver(RawModelImporter importer, ModelStorageInfra storage) {
        this.importer = Objects.requireNonNull(importer);
        this.legacyImporter = new LegacyModelImporter();
        this.storage = Objects.requireNonNull(storage);
        this.indexes = null;
        this.objects = null;
    }

    private ContentStorageBinding binding(SourceObservation source) {
        return storage == null ? null : storage.binding(source.key().root());
    }

    private ConvertedSourceIndexStore indexFor(SourceObservation observation) {
        return storage == null ? indexes : storage.scope(observation.key().root()).indexes();
    }

    private static String sourcePath(SourceObservation source) {
        return source.key().root().rootKind().namespace() + "/" + source.key().relativePath().value();
    }

    /** The first worker that needs a converted candidate performs the lookup. Direct files never wait on it. */
    public static final class ScanBatch {
        private final ConvertedSourceIndexStore owner;
        private final Supplier<Map<String, ConvertedSourceIndex>> candidates;

        private ScanBatch(ConvertedSourceIndexStore owner, List<SourceObservation> sources) {
            this.owner = owner;
            candidates = Suppliers.memoize(() -> {
                var paths = sources.stream().filter(source -> switch (source.key().sourceKind()) {
                    case DIRECT_CONTAINER, UNSUPPORTED_YSM -> false;
                    default -> true;
                }).map(ModelSourceResolver::sourcePath).filter(NativeCacheCatalog::acceptsSourceKey).toList();
                return candidates(owner, paths);
            });
        }
    }

    /** One scan page belongs to a single root. The coordinator publishes new conversions before handing off content. */
    public ScanBatch scanBatch(List<SourceObservation> sources) {
        return new ScanBatch(indexFor(sources.get(0)), sources);
    }

    public Resolution resolve(SourceObservation observation) throws CatalogBuildException {
        return resolve(observation, true, null);
    }

    private Resolution resolve(SourceObservation observation, boolean allowReuse, @Nullable ScanBatch batch)
        throws CatalogBuildException {
        var indexes = indexFor(observation);
        var objects = storage == null ? this.objects : storage.scope(observation.key().root()).objects();
        var location = observation.key().root().location(observation.key().relativePath());
        if (observation.key().sourceKind() == ModelSourceKind.DIRECT_CONTAINER) {
            return validateDirect(observation, location);
        }
        if (observation.key().sourceKind() == ModelSourceKind.LEGACY_ARCHIVE) {
            return resolveLegacy(observation, location, allowReuse, batch);
        }
        if (observation.key().sourceKind() == ModelSourceKind.UNSUPPORTED_YSM) {
            throw new ModelSourceException("Unsupported .ysm container");
        }

        var rawRelativePath = sourcePath(observation);
        try {
            var indexed = candidate(indexes, rawRelativePath, allowReuse, batch);
            if (SourceReuseObservation.standardArchive(observation)) {
                // Keep the directory table and the parse under the same archive owner on a miss.
                try (var archive = com.elfmcys.ysm.natives.NativeArchive.open(observation.logicalPath().toString())) {
                    var reuse = SourceReuseObservation.capture(observation, archive);
                    var hit = reusable(indexes, observation, indexed, reuse);
                    if (hit.isPresent())
                        return hit.get();
                    return convertRaw(observation, indexes, objects, archive, rawRelativePath, reuse, batch);
                }
            }
            var reuse = SourceReuseObservation.capture(observation);
            var hit = reusable(indexes, observation, indexed, reuse);
            if (hit.isPresent())
                return hit.get();
            if (observation.key().sourceKind() == ModelSourceKind.CURRENT_RAW_DIRECTORY) {
                try (var directory = new com.elfmcys.ysm.format.vfs.Directory(observation.absolutePath())) {
                    return convertRaw(observation, indexes, objects, directory, rawRelativePath, reuse, batch);
                }
            }
            // v1/v2 open their validated bundle only after the header hint has failed to select a candidate.
            try (var archive = com.elfmcys.ysm.natives.NativeArchive.open(observation.logicalPath().toString())) {
                return convertRaw(observation, indexes, objects, archive, rawRelativePath, reuse, batch);
            }
        } catch (ModelSourceException | CatalogInfrastructureException failure) {
            throw failure;
        } catch (IOException | SecurityException failure) {
            throw new CatalogInfrastructureException("Failed to access converted model storage", failure);
        } catch (java.util.concurrent.CancellationException | java.io.UncheckedIOException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new ModelSourceException("Failed to parse raw model: " + failure.getMessage(), failure);
        }
    }

    private Resolution convertRaw(SourceObservation observation, ConvertedSourceIndexStore indexes,
        ConvertedObjectStore objects, com.elfmcys.ysm.format.vfs.VirtualFileSystem input, String source,
        Optional<Hash256> reuse, @Nullable ScanBatch batch) throws IOException {
        try (var temporary = objects.stage()) {
            var compiled = importer.convert(input, temporary);
            var stored = ConvertedContainerAdmission.commit(compiled,
                observation.key().root().location(observation.key().relativePath()), temporary);
            var entry = new ConvertedSourceIndex(stored.identity(), source, indexes.cacheVersion(), stored.location(),
                stored.file(), reuse, compiled.diagnostics(), stored.metadataDigest());
            return converted(observation, indexes, entry, batch);
        }
    }

    private static Optional<ConvertedSourceIndex> candidate(ConvertedSourceIndexStore indexes, String source,
        boolean allowReuse, @Nullable ScanBatch batch) {
        if (!allowReuse)
            return Optional.empty();
        if (batch != null && batch.owner != indexes)
            throw new IllegalArgumentException("Source lookup belongs to another scope");
        if (batch != null && !NativeCacheCatalog.acceptsSourceKey(source))
            throw new IllegalArgumentException("Unrepresentable source path: " + source);
        var values = batch == null ? candidates(indexes, List.of(source)) : batch.candidates.get();
        return Optional.ofNullable(values.get(source));
    }

    private static Map<String, ConvertedSourceIndex> candidates(ConvertedSourceIndexStore indexes, List<String> paths) {
        try {
            return indexes.findAll(paths);
        } catch (IOException failure) {
            if (!com.elfmcys.ysm.model.storage.CacheReadFailure.recoverable(failure))
                throw new java.io.UncheckedIOException(failure);
            com.elfmcys.ysm.YesSteveModel.LOGGER.warn("Converted reuse failed for {}", paths, failure);
            return Map.of();
        }
    }

    private Optional<Resolution> reusable(ConvertedSourceIndexStore indexes, SourceObservation observation,
        Optional<ConvertedSourceIndex> indexed, Optional<Hash256> observed) {
        if (indexed.isEmpty() || observed.isEmpty()) {
            return Optional.empty();
        }
        var entry = indexed.get();
        if (!entry.observation().equals(observed))
            return Optional.empty();
        return Optional
            .of(new Resolution(catalogEntry(observation, entry, indexes), indexed, entry.diagnostics(), true));
    }

    private CatalogIndexEntry catalogEntry(SourceObservation source, ConvertedSourceIndex entry,
        @Nullable ConvertedSourceIndexStore owner) {
        var binding = binding(source);
        if (binding != null)
            binding = binding.withConverted(entry, owner);
        return new CatalogIndexEntry(entry.identity(), source.key().root().location(source.key().relativePath()),
            entry.file(), binding, entry, source);
    }

    private Resolution converted(SourceObservation observation, ConvertedSourceIndexStore owner,
        ConvertedSourceIndex entry, @Nullable ScanBatch batch) throws IOException {
        if (batch == null) {
            try {
                owner.publish(entry);
            } catch (IOException failure) {
                com.elfmcys.ysm.model.storage.CacheReadFailure.miss(entry.file(), failure);
                com.elfmcys.ysm.YesSteveModel.LOGGER.warn("Converted index publication failed for {}",
                    entry.rawRelativePath(), failure);
                owner = null;
            }
        }
        return new Resolution(catalogEntry(observation, entry, owner), Optional.of(entry), entry.diagnostics(), false);
    }

    public MaterializedResolution resolveMaterialized(SourceObservation observation)
        throws CatalogBuildException, IOException {
        return resolveMaterialized(observation, null);
    }

    public MaterializedResolution resolveMaterialized(SourceObservation observation,
        @Nullable ManagedContainer reusable) throws CatalogBuildException, IOException {
        return resolveMaterialized(observation, reusable, null);
    }

    public MaterializedResolution resolveMaterialized(SourceObservation observation,
        @Nullable ManagedContainer reusable, @Nullable ScanBatch batch) throws CatalogBuildException, IOException {
        if (observation.key().sourceKind() == ModelSourceKind.DIRECT_CONTAINER) {
            var location = observation.key().root().location(observation.key().relativePath());
            try {
                var opened = openDirect(observation, location, reusable);
                var content = storage == null ? opened : opened.withStorageBinding(binding(observation));
                try {
                    return new MaterializedResolution(
                        new CatalogIndexEntry(content.representation().identity(), location, observation.absolutePath(),
                            binding(observation), null, observation),
                        new ResolvedContent(content, reusable), Optional.empty(), List.of(), null);
                } catch (IOException | RuntimeException | Error failure) {
                    content.representation().close();
                    throw failure;
                }
            } catch (AssetLoadException failure) {
                if (failure.reason() == AssetLoadException.Reason.ACCESS) {
                    throw new CatalogInfrastructureException("Failed to access direct model container", failure);
                }
                throw new ModelSourceException("Direct model container is invalid", failure);
            } catch (FileSystemException | SecurityException failure) {
                throw new CatalogInfrastructureException("Failed to access direct model container", failure);
            } catch (IOException failure) {
                throw new ModelSourceException("Direct model container is invalid", failure);
            }
        }
        var resolved = resolve(observation, true, batch);
        ManagedContainer content;
        try {
            content = ManagedContainer.openIndexed(resolved.entry(), reusable);
        } catch (IOException failure) {
            if (!resolved.cacheCandidate())
                throw failure;
            com.elfmcys.ysm.model.storage.CacheReadFailure.miss(resolved.entry().backingFile(), failure);
            resolved = resolve(observation, false, batch);
            content = ManagedContainer.openIndexed(resolved.entry(), reusable);
        }
        try {
            return new MaterializedResolution(resolved.entry(), new ResolvedContent(content, reusable),
                resolved.convertedIndexEntry(), resolved.diagnostics(),
                batch != null && !resolved.cacheCandidate() ? batch.owner : null);
        } catch (IOException | RuntimeException | Error failure) {
            content.representation().close();
            throw failure;
        }
    }

    private ManagedContainer openDirect(SourceObservation observation, CatalogLocation location,
        @Nullable ManagedContainer reusable) throws IOException {
        return DirectContainerAdmission.open(observation.absolutePath(), location, reusable);
    }

    private Resolution validateDirect(SourceObservation observation, CatalogLocation location)
        throws CatalogBuildException {
        try {
            var content = openDirect(observation, location, null);
            try {
                return new Resolution(new CatalogIndexEntry(content.representation().identity(), location,
                    observation.absolutePath(), binding(observation), null, observation), Optional.empty(), List.of(),
                    false);
            } finally {
                content.representation().close();
            }
        } catch (AssetLoadException failure) {
            if (failure.reason() == AssetLoadException.Reason.ACCESS) {
                throw new CatalogInfrastructureException("Failed to access direct model container", failure);
            }
            throw new ModelSourceException("Direct model container is invalid", failure);
        } catch (FileSystemException | SecurityException failure) {
            throw new CatalogInfrastructureException("Failed to access direct model container", failure);
        } catch (IOException failure) {
            throw new ModelSourceException("Direct model container is invalid", failure);
        }
    }

    public void replaceIndex(Set<String> rootNamespaces, Collection<ConvertedSourceIndex> entries,
        Collection<CatalogIndexEntry> retained) throws CatalogInfrastructureException {
        try {
            var available = new LinkedHashMap<>(indexes.read());
            entries.forEach(entry -> available.put(entry.rawRelativePath(), entry));
            var selected = new java.util.ArrayList<ConvertedSourceIndex>();
            for (var entry : retained) {
                var key = entry.location().rootKind().namespace() + "/" + entry.location().path().value();
                var converted = available.get(key);
                if (converted != null && converted.identity().equals(entry.identity())
                    && converted.file().equals(entry.backingFile())) {
                    selected.add(converted);
                }
            }
            var references = new LinkedHashMap<String, com.elfmcys.ysm.model.domain.ModelFileIdentity>();
            for (var entry : retained) {
                var source = entry.location().rootKind().namespace() + "/" + entry.location().path().value();
                if (rootNamespaces.contains(entry.location().rootKind().namespace()))
                    references.put(source, entry.identity());
            }
            indexes.replaceScopes(rootNamespaces, selected, references);
        } catch (IOException failure) {
            throw new CatalogInfrastructureException("Failed to replace converted-source index", failure);
        }
    }

    public void replaceIndex(java.util.List<CatalogRootIdentity> completeRoots,
        Collection<ConvertedSourceIndex> entries, Collection<CatalogIndexEntry> retained)
        throws CatalogInfrastructureException {
        if (storage == null) {
            replaceIndex(completeRoots.stream().map(root -> root.rootKind().namespace())
                .collect(java.util.stream.Collectors.toSet()), entries, retained);
            return;
        }
        try {
            for (var group : storage.scopes(completeRoots).entrySet()) {
                var scope = group.getKey();
                var selected = new java.util.ArrayList<ConvertedSourceIndex>();
                var references = new LinkedHashMap<String, com.elfmcys.ysm.model.domain.ModelFileIdentity>();
                for (var entry : retained) {
                    var source = entry.source();
                    if (source == null || storage.scope(source.key().root()) != scope
                        || !group.getValue().contains(source.key().root().rootKind().namespace()))
                        continue;
                    var relativePath =
                        source.key().root().rootKind().namespace() + "/" + source.key().relativePath().value();
                    references.put(relativePath, entry.identity());
                    if (entry.convertedIndex() != null)
                        selected.add(entry.convertedIndex());
                }
                scope.indexes().replaceScopes(group.getValue(), selected, references);
            }
        } catch (IOException failure) {
            throw new CatalogInfrastructureException("Failed to replace converted-source scopes", failure);
        }
    }

    public record Resolution(CatalogIndexEntry entry, Optional<ConvertedSourceIndex> convertedIndexEntry,
        List<RawModelDiagnostic> diagnostics, boolean cacheCandidate) {
        public Resolution {
            Objects.requireNonNull(entry, "entry");
            Objects.requireNonNull(convertedIndexEntry, "convertedIndexEntry");
            diagnostics = List.copyOf(diagnostics);
        }
    }

    public record MaterializedResolution(CatalogIndexEntry entry, ResolvedContent resolvedContent,
        Optional<ConvertedSourceIndex> convertedIndexEntry, List<RawModelDiagnostic> diagnostics,
        @Nullable ConvertedSourceIndexStore pendingPublication) {
        public MaterializedResolution {
            Objects.requireNonNull(entry, "entry");
            Objects.requireNonNull(resolvedContent, "resolvedContent");
            Objects.requireNonNull(convertedIndexEntry, "convertedIndexEntry");
            diagnostics = List.copyOf(diagnostics);
        }
    }

    private Resolution resolveLegacy(SourceObservation observation, CatalogLocation location, boolean allowReuse,
        @Nullable ScanBatch batch) throws CatalogBuildException {
        var indexes = indexFor(observation);
        var objects = storage == null ? this.objects : storage.scope(observation.key().root()).objects();
        var sourcePath = sourcePath(observation);
        com.elfmcys.ysm.model.storage.AtomicSharedCache.Staging temporary = null;
        try {
            var indexed = candidate(indexes, sourcePath, allowReuse, batch);
            var reuse = SourceReuseObservation.capture(observation);
            var hit = reusable(indexes, observation, indexed, reuse);
            if (hit.isPresent())
                return hit.get();
            temporary = objects.stage();
            var staged = legacyImporter.stage(observation.absolutePath(), temporary);
            var stored = ConvertedContainerAdmission.commit(staged, location, temporary);
            var sourceIndex = new ConvertedSourceIndex(stored.identity(), sourcePath, indexes.cacheVersion(),
                stored.location(), stored.file(), reuse, staged.diagnostics(), stored.metadataDigest());
            return converted(observation, indexes, sourceIndex, batch);
        } catch (LegacyModelImportException failure) {
            throw new ModelSourceException("Legacy model import failed with status " + failure.statusCode(), failure);
        } catch (FileSystemException | SecurityException failure) {
            throw new CatalogInfrastructureException("Failed to access legacy conversion storage", failure);
        } catch (IOException failure) {
            throw new CatalogInfrastructureException("Failed to publish converted legacy model", failure);
        } finally {
            if (temporary != null) {
                try {
                    temporary.close();
                } catch (IOException cleanupFailure) {
                    // A failed best-effort cleanup must not change publication authority.
                }
            }
        }
    }
}
