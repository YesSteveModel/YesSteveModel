package com.elfmcys.ysm.model.storage;

import java.util.LinkedHashMap;

/** Single-owner state. Published arrays stay stable across subsequent edits. */
public final class RoamingAccumulator {
    private final LinkedHashMap<String, Float> fields = new LinkedHashMap<>();
    private NamedRoamingSnapshot cached;

    public RoamingAccumulator(NamedRoamingSnapshot initial) {
        apply(initial);
        cached = initial;
    }

    public void apply(NamedRoamingSnapshot patch) {
        for (int index = 0; index < patch.names().length; index++)
            fields.put(patch.names()[index], patch.values()[index]);
        cached = null;
    }

    void remove(String[] names) {
        for (var name : names)
            fields.remove(name);
        cached = null;
    }

    public NamedRoamingSnapshot snapshot() {
        if (cached == null) {
            var names = new String[fields.size()];
            var values = new float[fields.size()];
            int index = 0;
            for (var entry : fields.entrySet()) {
                names[index] = entry.getKey();
                values[index++] = entry.getValue();
            }
            cached = new NamedRoamingSnapshot(names, values);
        }
        return cached;
    }
}
