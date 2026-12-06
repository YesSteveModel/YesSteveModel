package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.capability.*;
import com.elfmcys.ysm.config.ServerConfig;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.event.CapabilityEvent;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.service.ServerModelService;
import com.elfmcys.ysm.model.service.ServerModelService.SelectionNotice;
import com.elfmcys.ysm.model.session.server.ServerModelSession;
import com.elfmcys.ysm.network.NetworkHandler;
import com.elfmcys.ysm.network.protocol.*;
import com.elfmcys.ysm.proto.network.*;
import java.util.UUID;
import java.util.function.Supplier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import org.jetbrains.annotations.Nullable;
import us.hebi.quickbuf.ProtoMessage;

import static com.elfmcys.ysm.network.forge.ServerGameplayIngress.dropped;
import static com.elfmcys.ysm.network.forge.ServerGameplayIngress.enqueue;

/** State admission and publication run in the original player's server owner window. */
public final class PlayerStateHandler {
    private PlayerStateHandler() {}

    public static void handleSelectionChange(SelectionChangeProto message, Supplier<NetworkEvent.Context> source) {
        var context = source.get();
        if (context.getDirection() == NetworkDirection.PLAY_TO_CLIENT) {
            ClientPlayerStateHandler.selection(message, context);
            return;
        }
        var trace = NetworkHandler.receiveTrace(context);
        var peer = NetworkHandler.serverPeer(context);
        var sender = context.getSender();
        if (sender == null || !message.hasSelection()) {
            dropped(trace, peer, message, "missing-sender-or-selection");
            return;
        }
        enqueue(context, sender, trace, peer, message, session -> {
            var capability = sender.getCapability(ModelInfoCapabilityProvider.MODEL_INFO_CAP).orElse(null);
            if (capability == null) {
                dropped(trace, peer, message, "missing-capability");
                return;
            }
            boolean committed = receiveSelection(sender.getId(), ServerPlayerBinding.instanceId(sender), session,
                capability, message, ServerConfig.CAN_SWITCH_MODEL.get(), trace, peer);
            if (committed) {
                var notice =
                    capability.selection().intentId() == 0 ? SelectionNotice.ASSIGNMENT : SelectionNotice.PRODUCER;
                ServerModelService.instance().publishPlayerSelection(sender, capability, notice);
                if (!message.directiveResponse() && notice == SelectionNotice.PRODUCER && sender.getVehicle() != null
                    && sender.getVehicle().getFirstPassenger() == sender)
                    CapabilityEvent.onVehicleSetModel(sender.getVehicle(), sender);
            }
        });
    }

    static boolean receiveSelection(int entityId, long playerInstanceId, ServerModelSession session,
        ModelInfoCapability capability, SelectionChangeProto message, boolean canSwitch) {
        return receiveSelection(entityId, playerInstanceId, session, capability, message, canSwitch, null, null);
    }

    private static boolean receiveSelection(int entityId, long playerInstanceId, ServerModelSession session,
        ModelInfoCapability capability, SelectionChangeProto message, boolean canSwitch, @Nullable TraceContext trace,
        @Nullable UUID peer) {
        if (message.hasObservedSelectionIntentId()) {
            dropped(trace, peer, message, "server-selection-order");
            return false;
        }
        if (playerInstanceId <= 0 || message.playerInstanceId().orElse(0) != playerInstanceId) {
            dropped(trace, peer, message, "retired-player-instance");
            return false;
        }
        final CommittedSelection next;
        try {
            next = SelectionCodec.read(message.selectionUnsafe(), session);
        } catch (IllegalArgumentException invalid) {
            dropped(trace, peer, message, "invalid-selection");
            return false;
        }
        if (message.selectionUnsafe().entityId() != entityId || !session.observeSelectionRequest(next.intentId())) {
            dropped(trace, peer, message, "subject-or-intent");
            return false;
        }
        var response = message.directiveResponse();
        var previous = capability.selection();
        if (response && (previous == null || !previous.model().equals(next.model())
            || !previous.texture().equals(next.texture()))) {
            dropped(trace, peer, message, "directive-target");
            return false;
        }
        boolean allowed = response || canSwitch || next.model().isIntrinsicDefault();
        var decision =
            allowed ? session.validateSelection(next.selection()) : ServerModelSession.SelectionResult.INVALID_REQUEST;
        if (decision == ServerModelSession.SelectionResult.ACCEPTED) {
            var location =
                response ? capability.selectionLocation() : next.model() instanceof PublishedModelId.Model model
                    ? session.authority().catalog().byModelId().get(model.hash()).location() : null;
            capability.commitSelection(next, location);
        } else if (response) {
            dropped(trace, peer, message, "directive-" + decision.name());
            return false;
        } else {
            capability.forceIntrinsicDefault();
        }
        if (trace != null && trace.enabled(TraceCategory.ENTITY)) {
            var result = decision == ServerModelSession.SelectionResult.ACCEPTED ? "committed" : "default";
            trace.info(TraceCategory.ENTITY,
                "server-selection subject=" + entityId + " model=" + next.model() + " intent=" + next.intentId()
                    + " result=" + result + " reason=" + (allowed ? decision.name() : "switch-disabled"));
        }
        return true;
    }

    public static void handleSelectionState(SelectionStateSyncProto message, Supplier<NetworkEvent.Context> source) {
        var context = source.get();
        if (context.getDirection() == NetworkDirection.PLAY_TO_CLIENT) {
            ClientPlayerStateHandler.selectionState(message, context);
            return;
        }
        var trace = NetworkHandler.receiveTrace(context);
        var peer = NetworkHandler.serverPeer(context);
        if (!PlayerStateValidator.validSyncShape(message)) {
            dropped(trace, peer, message, "invalid-sync");
            return;
        }
        var sender = context.getSender();
        if (sender == null || message.entityId() != sender.getId() || message.intentId() <= 0) {
            dropped(trace, peer, message, "subject-or-intent");
            return;
        }
        enqueue(context, sender, trace, peer, message, session -> {
            var capability = sender.getCapability(ModelInfoCapabilityProvider.MODEL_INFO_CAP).orElse(null);
            var selection = capability == null ? null : capability.selection();
            if (selection == null || !selection.accepts(session, message.intentId())) {
                dropped(trace, peer, message, "selection-or-session");
                return;
            }
            if (acceptSelectionState(selection, session, message, ServerConfig.CAN_SWITCH_MODEL.get(), trace, peer))
                broadcast(sender, message);
        });
    }

    static boolean acceptSelectionState(CommittedSelection selection, ServerModelSession session,
        SelectionStateSyncProto message, boolean canSwitch, @Nullable TraceContext trace, @Nullable UUID peer) {
        if (!message.hasState())
            return true;
        var state = message.state();
        if (state.hasRoaming() && !session.syncRoaming()) {
            dropped(trace, peer, message, "roaming-disabled");
            return false;
        }
        if (!canSwitch && !selection.model().isIntrinsicDefault() && state.hasTextureId()
            && !selection.texture().equals(state.textureIdUnsafe())) {
            dropped(trace, peer, message, "switch-disabled");
            return false;
        }
        try {
            SelectionCodec.apply(selection, state);
            return true;
        } catch (IllegalArgumentException invalid) {
            dropped(trace, peer, message, "invalid-state");
            return false;
        }
    }

    public static void handleEntityState(EntityStateSyncProto message, Supplier<NetworkEvent.Context> source) {
        var context = source.get();
        if (context.getDirection() == NetworkDirection.PLAY_TO_CLIENT)
            ClientPlayerStateHandler.entityState(message, context);
        else
            dropped(NetworkHandler.receiveTrace(context), NetworkHandler.serverPeer(context), message,
                "server-authority");
        // Every field currently belongs to the game server; splitting packets grants no new C2S authority.
    }

    public static void handleTrack(EntityTrackProto message, Supplier<NetworkEvent.Context> source) {
        ClientPlayerStateHandler.track(message, source.get());
    }

    public static void handleFlags(PlayerFlagsProto message, Supplier<NetworkEvent.Context> source) {
        ClientPlayerStateHandler.flags(message, source.get());
    }

    public static void handleServerFlags(ServerFlagsProto message, Supplier<NetworkEvent.Context> source) {
        ClientPlayerStateHandler.serverFlags(message, source.get());
    }

    public static void handleDirective(SelectionDirectiveProto message, Supplier<NetworkEvent.Context> source) {
        ClientPlayerStateHandler.directive(message, source.get());
    }

    public static EntityStateSyncProto.Builder newDelta(int entityId) {
        return EntityStateSyncProto.newBuilder().setEntityId(entityId);
    }

    public static void broadcast(ServerPlayer subject, ProtoMessage<?> message) {
        ServerModelService.current().ifPresent(service -> service.sendTrackedState(subject, message));
    }

    public static void send(ProtoMessage<?> message, Player observer) {
        if (!(observer instanceof ServerPlayer player))
            return;
        ServerModelService.current().ifPresent(service -> service.sendState(player, message));
    }

    public static boolean publishSelection(ServerPlayer player) {
        var capability = player.getCapability(ModelInfoCapabilityProvider.MODEL_INFO_CAP).orElse(null);
        if (capability == null || capability.selection() == null)
            return false;
        var service = ServerModelService.current().orElse(null);
        if (service != null)
            service.publishPlayerSelection(player, capability, SelectionNotice.OBSERVERS);
        return true;
    }

    public static SelectionChangeProto committedUpdate(int entityId, ModelInfoCapability capability) {
        capability.consumeDirty();
        return SelectionChangeProto.newBuilder().setSelection(SelectionCodec.write(entityId, capability.selection()))
            .build();
    }

    public static SelectionChangeProto forcedDefault(SelectionChangeProto appearance, long playerInstanceId,
        long observedSelectionIntentId) {
        return SelectionChangeProto.newBuilder().setSelection(appearance.selectionUnsafe())
            .setPlayerInstanceId(playerInstanceId).setObservedSelectionIntentId(observedSelectionIntentId).build();
    }

    public static EntityStateSyncProto entityInitial(ServerPlayer player) {
        return EntityStateSyncProto.newBuilder().setEntityId(player.getId())
            .setState(java.util.Objects
                .requireNonNull(player.getCapability(ModelInfoCapabilityProvider.MODEL_INFO_CAP).orElse(null))
                .getPropertiesTracker().snapshot(player))
            .build();
    }

    public static void sendEntityInitial(ServerPlayer player) {
        send(entityInitial(player), player);
    }

    public static PlayerFlagsProto flags(ServerPlayer player) {
        var capability = player.getCapability(ModelInfoCapabilityProvider.MODEL_INFO_CAP).orElse(null);
        return PlayerFlagsProto.newBuilder().setEntityId(player.getId())
            .setState(
                PlayerFlagsStateProto.newBuilder().setDisabled(capability != null && capability.isDisabled()).build())
            .build();
    }

    public static ServerFlagsProto serverFlags() {
        return ServerFlagsProto.newBuilder().setCanSwitchModel(ServerConfig.CAN_SWITCH_MODEL.get()).build();
    }

    public static void sendFlags(ServerPlayer subject, Player observer) {
        send(flags(subject), observer);
    }

    public static void broadcastFlags(ServerPlayer subject) {
        broadcast(subject, flags(subject));
    }

    public static SelectionDirectiveProto directive(PublishedModelId model, String texture, long playerInstanceId,
        long observedSelectionIntentId) {
        return SelectionDirectiveProto.newBuilder().setModel(ModelReferenceCodec.create(model)).setTextureId(texture)
            .setPlayerInstanceId(playerInstanceId).setObservedSelectionIntentId(observedSelectionIntentId).build();
    }

}
