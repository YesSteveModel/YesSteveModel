package com.elfmcys.ysm.model.storage;

import dev.semaweave.RoamingPayload;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Preserves field identity across compilations. Arrays are stable and read-only after publication; storage entry points
 * validate external values before retaining them.
 */
public record NamedRoamingSnapshot(String[] names, float[] values) {
    @Override
    public boolean equals(Object other) {
        return other instanceof NamedRoamingSnapshot snapshot && Arrays.equals(names, snapshot.names)
            && Arrays.equals(values, snapshot.values);
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(names) + Arrays.hashCode(values);
    }

    public static NamedRoamingSnapshot fromPayload(List<String> fieldNames, RoamingPayload payload) {
        var names = new String[payload.fields().length];
        for (int index = 0; index < names.length; index++)
            names[index] = fieldNames.get(payload.fields()[index]);
        return new NamedRoamingSnapshot(names, payload.values());
    }

    public NamedRoamingSnapshot retain(Set<String> allowed) {
        int count = 0;
        for (var name : names)
            if (allowed.contains(name))
                count++;
        if (count == names.length)
            return this;
        var keptNames = new String[count];
        var keptValues = new float[count];
        int next = 0;
        for (int index = 0; index < names.length; index++) {
            if (allowed.contains(names[index])) {
                keptNames[next] = names[index];
                keptValues[next++] = values[index];
            }
        }
        return new NamedRoamingSnapshot(keptNames, keptValues);
    }

    /** Only a snapshot already projected onto this module can be numbered. */
    public RoamingPayload toPayload(List<String> fieldNames) {
        var fields = new short[names.length];
        // Reordered full local layouts can contain thousands of names. Keep sparse lookups allocation-free.
        Object2IntOpenHashMap<String> slots = null;
        if (names.length > 16) {
            slots = new Object2IntOpenHashMap<>(fieldNames.size());
            slots.defaultReturnValue(-1);
            int slot = 0;
            for (var name : fieldNames)
                slots.put(name, slot++);
        }
        for (int index = 0; index < names.length; index++) {
            int field = slots == null ? fieldNames.indexOf(names[index]) : slots.getInt(names[index]);
            if (field < 0 || field > Short.MAX_VALUE)
                throw new IllegalArgumentException("Roaming value does not match the target layout");
            fields[index] = (short)field;
        }
        return new RoamingPayload(fields, values);
    }
}
