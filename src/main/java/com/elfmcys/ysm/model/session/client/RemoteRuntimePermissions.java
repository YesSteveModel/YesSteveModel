package com.elfmcys.ysm.model.session.client;

import com.elfmcys.ysm.model.domain.ModelId;
import java.util.Map;
import java.util.Set;

/** A complete publication of the receiving connection's ordinary runtime permissions. */
public record RemoteRuntimePermissions(boolean full, Map<ModelId, Boolean> entries, Set<ModelId> removals) {

    public static final int MAX_MODELS = 16_384;

    public RemoteRuntimePermissions {
        entries = Map.copyOf(entries);
        removals = Set.copyOf(removals);
    }
}
