package com.elfmcys.ysm.model.session.client;

import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelPackDescriptor;
import com.elfmcys.ysm.model.session.client.state.PublicationEntry;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.jetbrains.annotations.Nullable;

/** A complete, wire-validated operation. Only its receiving session can select the baseline. */
public record RemoteCatalogPublication(boolean full, List<Operation> operations) {
    public RemoteCatalogPublication {
        operations = List.copyOf(operations);
    }

    public enum Change {
        FULL, CLEAR, REMOVE, ADD
    }

    public sealed interface Operation permits Catalog, Grants, Packs, Animations {
        Change change();
    }

    public record Catalog(Change change, List<PublicationEntry> entries, List<ModelId> removals) implements Operation {
        public Catalog {
            entries = List.copyOf(entries);
            removals = List.copyOf(removals);
        }
    }

    public record Grants(Change change, List<ModelId> ids) implements Operation {
        public Grants {
            ids = List.copyOf(ids);
        }
    }

    public record Packs(Change change, List<ModelPackDescriptor> entries, List<String> removals) implements Operation {
        public Packs {
            entries = List.copyOf(entries);
            removals = List.copyOf(removals);
        }
    }

    public record Animations(Change change, List<Animation> entries, List<String> removals) implements Operation {
        public Animations {
            entries = List.copyOf(entries);
            removals = List.copyOf(removals);
        }
    }

    public record Animation(String name, Hash256 hash) {
    }

    Candidate applyTo(@Nullable RemotePublicationSnapshot baseline) {
        var entries = new LinkedHashMap<ModelId, PublicationEntry>();
        var grants = new LinkedHashSet<ModelId>();
        var packs = new LinkedHashMap<String, ModelPackDescriptor>();
        var animations = new LinkedHashMap<String, Hash256>();
        if (baseline != null) {
            entries.putAll(baseline.entries());
            grants.addAll(baseline.grants());
            baseline.packs().forEach(pack -> packs.put(pack.hierarchy(), pack));
            animations.putAll(baseline.defaultAnimations());
        }

        var introducedPaths = new HashSet<HierarchyPath>();
        var removedEntries = new HashSet<ModelId>();
        boolean catalogCleared = false;
        int missing = 0;
        for (var operation : operations) {
            if (operation instanceof Catalog catalog) {
                // A collision contained in this publication cannot be repaired by another baseline.
                for (var entry : catalog.entries()) {
                    if (!introducedPaths.add(entry.path()))
                        throw new IllegalArgumentException("Publication repeats a catalog hierarchy path");
                }
                catalogCleared |= catalog.change() == Change.CLEAR;
                removedEntries.addAll(catalog.removals());
                missing += apply(entries, catalog.change(), catalog.entries(), catalog.removals(),
                    PublicationEntry::modelId, Function.identity());
            } else if (operation instanceof Grants change) {
                switch (change.change()) {
                    case FULL, ADD -> {
                        for (var id : change.ids()) {
                            // An explicit catalog exclusion makes the new grant impossible on every baseline.
                            if (removedEntries.contains(id) || (catalogCleared && !entries.containsKey(id)))
                                throw new IllegalArgumentException(
                                    "Grant references a member excluded by the delta: " + id);
                            grants.add(id);
                        }
                    }
                    case CLEAR -> grants.clear();
                    case REMOVE -> {
                        for (var id : change.ids()) {
                            if (!grants.remove(id))
                                missing++;
                        }
                    }
                }
            } else if (operation instanceof Packs change) {
                missing += apply(packs, change.change(), change.entries(), change.removals(),
                    ModelPackDescriptor::hierarchy, Function.identity());
            } else if (operation instanceof Animations change) {
                missing += apply(animations, change.change(), change.entries(), change.removals(), Animation::name,
                    Animation::hash);
            }
        }
        return new Candidate(entries, grants, packs, animations, missing);
    }

    private static <K, V, T> int apply(Map<K, V> target, Change change, List<T> entries, List<K> removals,
        Function<T, K> key, Function<T, V> value) {
        int missing = 0;
        switch (change) {
            case FULL, ADD -> entries.forEach(entry -> target.put(key.apply(entry), value.apply(entry)));
            case CLEAR -> target.clear();
            case REMOVE -> {
                for (var removal : removals) {
                    if (target.remove(removal) == null)
                        missing++;
                }
            }
        }
        return missing;
    }

    record Candidate(Map<ModelId, PublicationEntry> entries, Set<ModelId> grants,
        Map<String, ModelPackDescriptor> packs, Map<String, Hash256> animations, int missingRemovals) {
        RemotePublicationSnapshot snapshot() {
            return new RemotePublicationSnapshot(entries, grants, packs.values().stream().sorted().toList(),
                animations);
        }
    }
}
