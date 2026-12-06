package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelPackDescriptor;
import com.elfmcys.ysm.model.session.client.state.PublicationEntry;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import com.elfmcys.ysm.network.forge.SessionCollectionPublication.PublicationBudget;
import com.elfmcys.ysm.network.forge.SessionCollectionPublication.PublicationCapacityExceeded;
import com.elfmcys.ysm.proto.network.SessionDeltaFragmentProto;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.jetbrains.annotations.Nullable;

/** Plans a single catalog delta from the actual FIFO baseline to the latest committed view. */
final class CatalogRecovery {
    private final RemotePublicationSnapshot baseline;
    private final RemotePublicationSnapshot target;
    private final long transferId;
    private final List<Group> groups = new ArrayList<>();
    private PublicationBudget budget;

    private CatalogRecovery(RemotePublicationSnapshot baseline, RemotePublicationSnapshot target, long transferId) {
        this.baseline = baseline;
        this.target = target;
        this.transferId = transferId;
        budget = new PublicationBudget(transferId);
    }

    record Batch(RemotePublicationSnapshot view, List<SessionDeltaFragmentProto> parts) {
    }

    static Batch next(RemotePublicationSnapshot baseline, RemotePublicationSnapshot target, long transferId) {
        var recovery = new CatalogRecovery(baseline, target, transferId);
        recovery.collect();
        return recovery.encode();
    }

    private void collect() {
        var changes = memberChanges();
        var occupied = new HashMap<HierarchyPath, ModelId>();
        baseline.entries().values().forEach(entry -> occupied.put(entry.path(), entry.modelId()));
        var blocker = new HashMap<ModelId, ModelId>();
        var dependent = new HashMap<ModelId, ModelId>();
        for (var change : changes.values()) {
            var occupant = change.after == null ? null : occupied.get(change.after.path());
            if (occupant != null && !occupant.equals(change.id)) {
                blocker.put(change.id, occupant);
                dependent.put(occupant, change.id);
            }
        }

        // A member wants at most one occupied address, and only one member can want that address.
        // Each component is therefore an independent chain or cycle.
        while (!changes.isEmpty()) {
            var first = changes.firstKey();
            var head = first;
            var previous = dependent.get(head);
            while (previous != null && !previous.equals(first)) {
                head = previous;
                previous = dependent.get(head);
            }
            var cycle = previous != null;
            if (cycle)
                head = first;
            var component = new ArrayList<MemberEdit>();
            do {
                component.add(changes.remove(head));
                head = blocker.get(head);
            } while (head != null && changes.containsKey(head));

            if (add(new Group(component, cycle)))
                continue;
            if (groups.isEmpty())
                split(component, cycle);
            return;
        }

        var before = SessionCollectionPublication.packsByHierarchy(baseline.packs());
        var after = SessionCollectionPublication.packsByHierarchy(target.packs());
        var paths = new TreeSet<String>(CatalogLocation::compareUtf8);
        paths.addAll(before.keySet());
        paths.addAll(after.keySet());
        for (var path : paths) {
            var current = after.get(path);
            if (!Objects.equals(before.get(path), current) && !add(Group.single(new PackEdit(path, current)))) {
                if (groups.isEmpty())
                    throw new PublicationCapacityExceeded("A pack change cannot fit in a catalog publication");
                return;
            }
        }
    }

    private TreeMap<ModelId, MemberEdit> memberChanges() {
        var ids = new HashSet<>(baseline.entries().keySet());
        ids.addAll(target.entries().keySet());
        var changes = new TreeMap<ModelId, MemberEdit>();
        for (var id : ids) {
            var before = baseline.entries().get(id);
            var after = target.entries().get(id);
            var grantedBefore = baseline.grants().contains(id);
            var grantedAfter = target.grants().contains(id);
            if (!Objects.equals(before, after) || grantedBefore != grantedAfter)
                changes.put(id, new MemberEdit(id, before, after, grantedBefore, grantedAfter));
        }
        return changes;
    }

    private boolean add(Group group) {
        var next = new PublicationBudget(budget);
        try {
            for (var edit : group.edits)
                edit.count(next);
        } catch (PublicationCapacityExceeded exceeded) {
            return false;
        }
        budget = next;
        groups.add(group);
        return true;
    }

    private void split(List<MemberEdit> component, boolean cycle) {
        if (cycle) {
            addFirst(component.get(0).openCycle());
            return;
        }
        // Applying a suffix frees the occupied addresses needed by the remaining prefix.
        for (int index = component.size() - 1; index >= 0; index--) {
            if (!add(Group.single(component.get(index)))) {
                if (groups.isEmpty())
                    throw new PublicationCapacityExceeded("A member change cannot fit in a catalog publication");
                return;
            }
        }
    }

    private void addFirst(Edit edit) {
        if (!add(Group.single(edit)))
            throw new PublicationCapacityExceeded("An address cycle cannot be opened in a catalog publication");
    }

    private Batch encode() {
        int length = groups.size();
        while (true) {
            try {
                return encode(groups.subList(0, length));
            } catch (PublicationCapacityExceeded exceeded) {
                // The physical frame check needs the final canonical order and sequence numbers.
                if (length > 1) {
                    length /= 2;
                    continue;
                }
                if (length == 0 || groups.get(0).edits.size() == 1)
                    throw exceeded;
                var firstGroup = groups.get(0);
                var members = firstGroup.edits;
                var first =
                    firstGroup.cycle ? ((MemberEdit)members.get(0)).openCycle() : members.get(members.size() - 1);
                return encode(List.of(Group.single(first)));
            }
        }
    }

    private Batch encode(List<Group> selected) {
        var entries = new HashMap<>(baseline.entries());
        var grants = new HashSet<>(baseline.grants());
        var packs = SessionCollectionPublication.packsByHierarchy(baseline.packs());
        for (var group : selected) {
            for (var edit : group.edits)
                edit.apply(entries, grants, packs);
        }
        var next = new RemotePublicationSnapshot(entries, grants, packs.values().stream().sorted().toList(),
            baseline.defaultAnimations());
        return new Batch(next, SessionCollectionPublication.deltaFragments(baseline, next, transferId));
    }

    private record Group(List<? extends Edit> edits, boolean cycle) {
        private static Group single(Edit edit) {
            return new Group(List.of(edit), false);
        }
    }

    private interface Edit {
        void count(PublicationBudget budget);

        void apply(Map<ModelId, PublicationEntry> entries, Set<ModelId> grants, Map<String, ModelPackDescriptor> packs);
    }

    private record MemberEdit(ModelId id, @Nullable PublicationEntry before, @Nullable PublicationEntry after,
        boolean grantedBefore, boolean grantedAfter) implements Edit {
        @Override
        public void count(PublicationBudget budget) {
            budget.changeMember(id, before, after, grantedBefore, grantedAfter);
        }

        @Override
        public void apply(Map<ModelId, PublicationEntry> entries, Set<ModelId> grants,
            Map<String, ModelPackDescriptor> packs) {
            if (after == null)
                entries.remove(id);
            else
                entries.put(id, after);
            if (grantedAfter)
                grants.add(id);
            else
                grants.remove(id);
        }

        private MemberEdit openCycle() {
            var current = Objects.requireNonNull(before);
            var next = Objects.requireNonNull(after);
            if (current.runtimeContentAllowed() && !next.runtimeContentAllowed()) {
                // The receiver must observe the refusal before the old address temporarily disappears.
                var denied = new PublicationEntry(current.identity(), current.path(), next.access(), false);
                return new MemberEdit(id, before, denied, grantedBefore, grantedAfter);
            }
            return new MemberEdit(id, before, null, grantedBefore, false);
        }
    }

    private record PackEdit(String path, @Nullable ModelPackDescriptor after) implements Edit {
        @Override
        public void count(PublicationBudget budget) {
            budget.changePack(path, after);
        }

        @Override
        public void apply(Map<ModelId, PublicationEntry> entries, Set<ModelId> grants,
            Map<String, ModelPackDescriptor> packs) {
            if (after == null)
                packs.remove(path);
            else
                packs.put(path, after);
        }
    }
}
