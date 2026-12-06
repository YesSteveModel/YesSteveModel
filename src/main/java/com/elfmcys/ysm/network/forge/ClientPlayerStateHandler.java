package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.capability.CommittedSelection;
import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.network.NetworkHandler;
import com.elfmcys.ysm.network.NetworkTrace;
import com.elfmcys.ysm.network.protocol.MessageDirection;
import com.elfmcys.ysm.network.protocol.ModelReferenceCodec;
import com.elfmcys.ysm.network.protocol.PlayerStateValidator;
import com.elfmcys.ysm.network.protocol.SelectionCodec;
import com.elfmcys.ysm.proto.network.EntityStateSyncProto;
import com.elfmcys.ysm.proto.network.EntityTrackProto;
import com.elfmcys.ysm.proto.network.PlayerFlagsProto;
import com.elfmcys.ysm.proto.network.SelectionChangeProto;
import com.elfmcys.ysm.proto.network.SelectionDirectiveProto;
import com.elfmcys.ysm.proto.network.SelectionStateSyncProto;
import com.elfmcys.ysm.proto.network.ServerFlagsProto;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import net.minecraftforge.network.NetworkEvent;
import us.hebi.quickbuf.ProtoMessage;

/** Validates player-state wire messages before handing them to the exact connection inbox. */
@OnlyIn(Dist.CLIENT)
final class ClientPlayerStateHandler {
    private ClientPlayerStateHandler() {}

    static void selection(SelectionChangeProto message, NetworkEvent.Context context) {
        if (!message.hasSelection()) {
            dropped(context, message, "missing-selection");
            return;
        }
        if (message.directiveResponse()) {
            dropped(context, message, "unexpected-directive-response");
            return;
        }
        final CommittedSelection selected;
        try {
            selected = SelectionCodec.read(message.selectionUnsafe(), null);
        } catch (IllegalArgumentException invalid) {
            dropped(context, message, "invalid-selection");
            return;
        }
        var forcedDefault = selected.intentId() == 0 && selected.model().isIntrinsicDefault();
        var directed = message.hasPlayerInstanceId();
        if (message.hasObservedSelectionIntentId() != directed
            || directed && (!forcedDefault || message.playerInstanceId().orElseThrow() <= 0
                || message.observedSelectionIntentId().orElseThrow() < 0)) {
            dropped(context, message, "invalid-selection-order");
            return;
        }
        if (directed) {
            ClientNetworkIngress.submitState(context.getNetworkManager(), message,
                (protocol, owner, trace) -> owner.forceDefault(message.selectionUnsafe().entityId(),
                    message.playerInstanceId().orElseThrow(), message.observedSelectionIntentId().orElseThrow()));
        } else {
            ClientNetworkIngress.submitState(context.getNetworkManager(), message,
                (protocol, owner, trace) -> owner.selection(message, selected, trace));
        }
    }

    static void selectionState(SelectionStateSyncProto message, NetworkEvent.Context context) {
        if (!PlayerStateValidator.validSyncShape(message)) {
            dropped(context, message, "invalid-sync");
            return;
        }
        ClientNetworkIngress.submitState(context.getNetworkManager(), message,
            (protocol, owner, trace) -> owner.selectionState(message, trace));
    }

    static void entityState(EntityStateSyncProto message, NetworkEvent.Context context) {
        if (message.entityId() < 0 || !message.hasState()
            || !PlayerStateValidator.validEntityState(message.stateUnsafe(), false)) {
            dropped(context, message, "invalid-entity-state");
            return;
        }
        ClientNetworkIngress.submitState(context.getNetworkManager(), message,
            (protocol, owner, trace) -> owner.entityState(message, trace));
    }

    static void track(EntityTrackProto message, NetworkEvent.Context context) {
        if (!message.hasSelection() || !message.hasState() || !message.hasFlags()
            || !PlayerStateValidator.validEntityState(message.stateUnsafe(), true)) {
            dropped(context, message, "invalid-track");
            return;
        }
        final CommittedSelection selected;
        try {
            selected = SelectionCodec.read(message.selectionUnsafe(), null);
        } catch (IllegalArgumentException invalid) {
            dropped(context, message, "invalid-selection");
            return;
        }
        ClientNetworkIngress.submitState(context.getNetworkManager(), message,
            (protocol, owner, trace) -> owner.track(message, selected, trace));
    }

    static void flags(PlayerFlagsProto message, NetworkEvent.Context context) {
        if (!PlayerStateValidator.validFlags(message)) {
            dropped(context, message, "invalid-flags");
            return;
        }
        ClientNetworkIngress.submitState(context.getNetworkManager(), message,
            (protocol, owner, trace) -> owner.flags(message, trace));
    }

    static void serverFlags(ServerFlagsProto message, NetworkEvent.Context context) {
        ClientNetworkIngress.submitState(context.getNetworkManager(), message,
            (protocol, owner, trace) -> protocol.serverFlags(message.canSwitchModel()));
    }

    static void directive(SelectionDirectiveProto message, NetworkEvent.Context context) {
        if (!message.hasModel() || !ModelReferenceCodec.valid(message.modelUnsafe())
            || !PlayerStateValidator.validTextureId(message.textureId()) || message.playerInstanceId() <= 0
            || message.observedSelectionIntentId() < 0) {
            dropped(context, message, "invalid-directive");
            return;
        }
        var target = new SelectionTarget(ModelReferenceCodec.read(message.modelUnsafe()), message.textureId());
        ClientNetworkIngress.submitState(context.getNetworkManager(), message, (protocol, owner, trace) -> owner
            .directive(target, message.playerInstanceId(), message.observedSelectionIntentId()));
    }

    private static void dropped(NetworkEvent.Context context, ProtoMessage<?> message, String reason) {
        NetworkTrace.dropped(NetworkHandler.receiveTrace(context), MessageDirection.SERVER_TO_CLIENT, message, reason);
    }
}
