package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.capability.CommittedSelection;
import com.elfmcys.ysm.expression.inventory.MolangEventCatalog;
import com.elfmcys.ysm.expression.inventory.SharedExpressionSemantics;
import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.model.selection.SelectionTransportPort;
import com.elfmcys.ysm.model.storage.NamedRoamingSnapshot;
import com.elfmcys.ysm.network.protocol.EntityRefEncoder;
import com.elfmcys.ysm.network.protocol.ExpressionProtocol;
import com.elfmcys.ysm.network.protocol.RoamingDictionary;
import com.elfmcys.ysm.network.protocol.SelectionCodec;
import com.elfmcys.ysm.proto.network.*;
import it.unimi.dsi.fastutil.floats.FloatList;
import java.util.Arrays;
import java.util.function.Predicate;
import net.minecraft.world.InteractionHand;
import us.hebi.quickbuf.ProtoMessage;

/** Encodes admitted client actions for one physical connection. */
public final class ClientProtocolGateway implements SelectionTransportPort {
    private final Predicate<ProtoMessage<?>> send;

    ClientProtocolGateway(Predicate<ProtoMessage<?>> send) {
        this.send = send;
    }

    @Override
    public boolean selection(int entityId, long playerInstanceId, SelectionTarget target, long intentId,
        RoamingDictionary dictionary, NamedRoamingSnapshot initial, boolean directiveResponse) {
        return send.test(
            prepareSelection(entityId, playerInstanceId, target, intentId, initial, dictionary, directiveResponse));
    }

    @Override
    public boolean texture(int entityId, long intentId, String texture) {
        return report(SelectionStateSyncProto.newBuilder().setEntityId(entityId).setIntentId(intentId)
            .setState(SelectionStateProto.newBuilder().setTextureId(texture).build()).build());
    }

    @Override
    public boolean report(SelectionStateSyncProto message) {
        return send.test(message);
    }

    public boolean configAction(SharedExpressionSemantics semantics, int entityId, ConfigActionProto action) {
        return send.test(configActionRequest(semantics, EntityRefEncoder.encode(entityId), action));
    }

    public boolean molangSync(int entityId, long intentId, FloatList values) {
        return report(molangSyncMessage(entityId, intentId, values));
    }

    public boolean swingHand(InteractionHand hand) {
        return send.test(SwingHandRequestProto.newBuilder()
            .setHand(hand == InteractionHand.MAIN_HAND ? Hand.MAIN : Hand.OFF).build());
    }

    static SelectionChangeProto prepareSelection(int entityId, long playerInstanceId, SelectionTarget target,
        long intentId, NamedRoamingSnapshot initial, RoamingDictionary dictionary, boolean directiveResponse) {
        var selected = new CommittedSelection(target.identity(), intentId, null, dictionary,
            dictionary.encode(initial.toPayload(Arrays.asList(dictionary.names()))), target.texture(), "");
        return SelectionChangeProto.newBuilder().setSelection(SelectionCodec.write(entityId, selected))
            .setDirectiveResponse(directiveResponse).setPlayerInstanceId(playerInstanceId).build();
    }

    static SubmitConfigActionRequestProto configActionRequest(SharedExpressionSemantics semantics,
        EntityRefProto target, ConfigActionProto action) {
        return SubmitConfigActionRequestProto.newBuilder().setTarget(target)
            .setIdentity(ExpressionProtocol.identity(semantics)).setAction(action).build();
    }

    static SelectionStateSyncProto molangSyncMessage(int entityId, long intentId, FloatList values) {
        if (values.size() > MolangEventCatalog.SYNC_MAX_ARGUMENTS)
            throw new IllegalArgumentException("sync payload exceeds catalog bound");
        for (int i = 0; i < values.size(); i++)
            if (!Float.isFinite(values.getFloat(i)))
                throw new IllegalArgumentException("sync payload must be finite");
        return SelectionStateSyncProto.newBuilder().setEntityId(entityId).setIntentId(intentId)
            .setSync(SyncArgumentsProto.newBuilder().addArguments(values.toFloatArray()).build()).build();
    }
}
