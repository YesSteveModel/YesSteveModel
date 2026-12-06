package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.session.client.RemoteRuntimePermissions;
import com.elfmcys.ysm.proto.network.RuntimePermissionEntryProto;
import com.elfmcys.ysm.proto.network.RuntimePermissionFragmentProto;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jetbrains.annotations.Nullable;

/** A DECLINE connection uses the same ordered publication FIFO without taking ownership of a remote catalog. */
final class RuntimePermissionPublication {
    // A fragment of maximum-length ModelIds still fits in one attachment-free frame.
    static final int CHANGES_PER_FRAGMENT = 128;

    private RuntimePermissionPublication() {}

    static List<RuntimePermissionFragmentProto> fullFragments(Map<ModelId, Boolean> permissions, long transferId) {
        requireBounded(permissions);
        return fragments(permissions, Set.of(), transferId, true);
    }

    static List<RuntimePermissionFragmentProto> deltaFragments(Map<ModelId, Boolean> previous,
        Map<ModelId, Boolean> current, long transferId) {
        requireBounded(previous);
        requireBounded(current);
        var removed = new HashSet<>(previous.keySet());
        removed.removeAll(current.keySet());
        var changed = new HashMap<>(current);
        changed.entrySet().removeAll(previous.entrySet());
        if (removed.isEmpty() && changed.isEmpty())
            return List.of();
        return fragments(changed, removed, transferId, false);
    }

    private static void requireBounded(Map<ModelId, Boolean> permissions) {
        if (permissions.size() > RemoteRuntimePermissions.MAX_MODELS)
            throw new IllegalArgumentException("Runtime permissions exceed the publication limit");
    }

    private static List<RuntimePermissionFragmentProto> fragments(Map<ModelId, Boolean> entries, Set<ModelId> removed,
        long transferId, boolean full) {
        if (transferId == 0)
            throw new IllegalArgumentException("Runtime permission transfer ID must be unsigned-positive");
        var additions = entries.entrySet().stream().sorted(Map.Entry.comparingByKey()).iterator();
        var removals = removed.stream().sorted().iterator();
        var result = new ArrayList<RuntimePermissionFragmentProto>();
        do {
            var fragment = RuntimePermissionFragmentProto.newBuilder().setTransferId(transferId)
                .setSequence(result.size()).setFull(full);
            int remaining = CHANGES_PER_FRAGMENT;
            while (remaining > 0 && removals.hasNext()) {
                fragment.addRemovedModelIds(removals.next().toString());
                remaining--;
            }
            while (remaining > 0 && additions.hasNext()) {
                var entry = additions.next();
                fragment.addEntries(RuntimePermissionEntryProto.newBuilder().setModelId(entry.getKey().toString())
                    .setAllowed(entry.getValue()).build());
                remaining--;
            }
            result.add(fragment.setFinalFragment(!removals.hasNext() && !additions.hasNext()).build());
        } while (removals.hasNext() || additions.hasNext());
        return List.copyOf(result);
    }

    enum Status {
        PENDING, COMPLETE, INVALID_WIRE
    }

    record Result(Status status, @Nullable RemoteRuntimePermissions publication, @Nullable RuntimeException cause) {
        private static final Result PENDING = new Result(Status.PENDING, null, null);
    }

    static final class Receiver {
        private long completedId;
        private @Nullable Transfer transfer;

        Result accept(RuntimePermissionFragmentProto fragment) {
            try {
                var current = transfer;
                if (current == null) {
                    boolean first = completedId == 0;
                    if (fragment.full() != first || first && fragment.transferId() != 1
                        || Long.compareUnsigned(fragment.transferId(), completedId) <= 0)
                        throw new IllegalArgumentException("Invalid runtime permission transfer order");
                    current = new Transfer(fragment.transferId(), fragment.full());
                    transfer = current;
                }
                current.append(fragment);
                if (!fragment.finalFragment())
                    return Result.PENDING;
                var publication = new RemoteRuntimePermissions(current.full, current.entries, current.removals);
                completedId = current.id;
                transfer = null;
                return new Result(Status.COMPLETE, publication, null);
            } catch (IllegalArgumentException invalid) {
                transfer = null;
                return new Result(Status.INVALID_WIRE, null, invalid);
            }
        }
    }

    private static final class Transfer {
        private final long id;
        private final boolean full;
        private final Map<ModelId, Boolean> entries = new HashMap<>();
        private final Set<ModelId> removals = new HashSet<>();
        private int nextSequence;

        private Transfer(long id, boolean full) {
            this.id = id;
            this.full = full;
        }

        private void append(RuntimePermissionFragmentProto fragment) {
            if (fragment.transferId() != id || fragment.full() != full || fragment.sequence() != nextSequence)
                throw new IllegalArgumentException("Runtime permission fragment does not continue its transfer");
            int additions = fragment.entries().size();
            int removed = fragment.removedModelIds().size();
            int changes = additions + removed;
            if (changes > CHANGES_PER_FRAGMENT
                || changes == 0 && !(full && nextSequence == 0 && fragment.finalFragment()) || full && removed != 0
                || entries.size() + additions > RemoteRuntimePermissions.MAX_MODELS
                || removals.size() + removed > RemoteRuntimePermissions.MAX_MODELS)
                throw new IllegalArgumentException("Invalid runtime permission fragment size");

            for (var entry : fragment.entries()) {
                var model = ModelId.parse(entry.modelId());
                if (removals.contains(model) || entries.putIfAbsent(model, entry.allowed()) != null)
                    throw new IllegalArgumentException("Runtime permission transfer repeats a ModelId");
            }
            for (var removedId : fragment.removedModelIds()) {
                var model = ModelId.parse(removedId);
                if (entries.containsKey(model) || !removals.add(model))
                    throw new IllegalArgumentException("Runtime permission transfer repeats a ModelId");
            }
            nextSequence++;
        }
    }
}
