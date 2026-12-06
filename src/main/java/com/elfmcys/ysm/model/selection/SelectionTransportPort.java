package com.elfmcys.ysm.model.selection;

import com.elfmcys.ysm.model.storage.NamedRoamingSnapshot;
import com.elfmcys.ysm.network.protocol.RoamingDictionary;
import com.elfmcys.ysm.proto.network.SelectionStateSyncProto;

/** Sends facts already admitted by the selection owner to its bound connection. */
public interface SelectionTransportPort {
    boolean selection(int entityId, long playerInstanceId, SelectionTarget target, long intentId,
        RoamingDictionary dictionary, NamedRoamingSnapshot initial, boolean directiveResponse);

    boolean texture(int entityId, long intentId, String texture);

    boolean report(SelectionStateSyncProto message);
}
