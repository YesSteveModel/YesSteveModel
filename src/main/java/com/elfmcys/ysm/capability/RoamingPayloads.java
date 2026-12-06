package com.elfmcys.ysm.capability;

import com.elfmcys.ysm.util.StringPool;
import dev.semaweave.RoamingPayload;
import it.unimi.dsi.fastutil.ints.Int2FloatMap;
import it.unimi.dsi.fastutil.ints.Int2FloatOpenHashMap;

import java.util.List;

/**
 * Adapts the StringPool wire format used by projectiles and vehicles. Inbound maps have passed wire validation, and
 * buffered maps stay read-only. Outbound values are finite module exports, and each caller supplies the exact module
 * layout that owns the local field ids.
 */
final class RoamingPayloads {
    private RoamingPayloads() {}

    static RoamingPayload fromNetwork(Int2FloatMap values, List<String> targetFields) {
        int count = 0;
        for (var entry : values.int2FloatEntrySet()) {
            if (targetFields.contains(StringPool.getString(entry.getIntKey())))
                count++;
        }
        var fields = new short[count];
        var numbers = new float[count];
        int next = 0;
        for (var entry : values.int2FloatEntrySet()) {
            int field = targetFields.indexOf(StringPool.getString(entry.getIntKey()));
            if (field >= 0) {
                fields[next] = (short)field;
                numbers[next++] = entry.getFloatValue();
            }
        }
        return new RoamingPayload(fields, numbers);
    }

    static Int2FloatOpenHashMap toNetwork(RoamingPayload payload, List<String> sourceFields) {
        var result = new Int2FloatOpenHashMap(payload.values().length);
        for (int index = 0; index < payload.fields().length; index++) {
            var name = sourceFields.get(payload.fields()[index]);
            result.put(StringPool.computeIfAbsent(name), payload.values()[index]);
        }
        return result;
    }
}
