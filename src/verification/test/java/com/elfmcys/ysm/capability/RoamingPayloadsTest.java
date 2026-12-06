package com.elfmcys.ysm.capability;

import static com.elfmcys.ysm.expression.TestRoamingPayloads.named;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.elfmcys.ysm.util.StringPool;
import it.unimi.dsi.fastutil.ints.Int2FloatOpenHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class RoamingPayloadsTest {
    @Test
    void networkAdapterUsesTheSourceAndTargetLayouts() {
        int key = StringPool.computeIfAbsent("custom_state");
        var network = new Int2FloatOpenHashMap();
        network.put(key, 5.0f);
        var fields = List.of("other", "custom_state");

        var payload = RoamingPayloads.fromNetwork(network, fields);

        assertEquals(Map.of("custom_state", 5.0f), named(payload, fields));
        assertEquals(5.0f, RoamingPayloads.toNetwork(payload, fields).get(key));
    }
}
