package com.elfmcys.ysm.network;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.model.service.ServerModelService;
import com.elfmcys.ysm.network.NetworkTrace.Frame;
import com.elfmcys.ysm.network.forge.ClientNetworkIngress;
import com.elfmcys.ysm.network.forge.ClientConnectionProtocol;
import com.elfmcys.ysm.network.forge.ForgeUniBufferIO;
import com.elfmcys.ysm.network.frame.FrameCodec;
import com.elfmcys.ysm.network.frame.OutboundFrame;
import com.elfmcys.ysm.network.protocol.MessageDirection;
import com.elfmcys.ysm.network.protocol.ProtocolMessageSpec;
import com.elfmcys.ysm.network.protocol.ProtocolMessages;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import io.netty.buffer.Unpooled;
import io.netty.util.AttributeKey;
import java.util.UUID;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.event.EventNetworkChannel;
import org.apache.commons.lang3.tuple.Pair;
import org.jetbrains.annotations.Nullable;
import us.hebi.quickbuf.ProtoMessage;

/** The sole Forge adapter for the current YSM frame protocol. */
public final class NetworkHandler {
    public static final String VERSION = ProtocolVersion.TRANSPORT_VERSION;
    public static final ResourceLocation CHANNEL_NAME =
        new ResourceLocation(YesSteveModel.MOD_ID, ProtocolVersion.CHANNEL_PATH);
    public static final EventNetworkChannel CHANNEL =
        NetworkRegistry.newEventChannel(CHANNEL_NAME, () -> VERSION, ignored -> true, ignored -> true);
    private static final AttributeKey<ServerTrace> SERVER_TRACE = AttributeKey.valueOf("ysm:server_trace");

    private NetworkHandler() {}

    public static void init() {
        CHANNEL.addListener(
            (NetworkEvent.ServerCustomPayloadEvent event) -> receive(event, MessageDirection.SERVER_TO_CLIENT));
        CHANNEL.addListener(
            (NetworkEvent.ClientCustomPayloadEvent event) -> receive(event, MessageDirection.CLIENT_TO_SERVER));
    }

    @SuppressWarnings("ConstantValue")
    public static boolean isPlayerChannelPresent(ServerPlayer player) {
        return player.connection != null && isChannelPresent(player.connection.connection);
    }

    public static boolean isRemoteChannelPresent() {
        ClientPacketListener listener = Minecraft.getInstance().getConnection();
        return listener != null && isChannelPresent(listener.getConnection());
    }

    public static boolean isChannelPresent(@Nullable Connection connection) {
        return connection != null && connection.channel() != null && CHANNEL.isRemotePresent(connection);
    }

    public static int sendToServer(Connection connection, NetworkPayload<?> payload) {
        return sendToServer(connection, payload, RuntimeTrace.client().context());
    }

    public static int sendToServer(Connection connection, NetworkPayload<?> payload, @Nullable TraceContext trace) {
        try (payload; var protobuf = ProtocolBuffer.serialize(payload.protobuf());
            var empty = ArrayBuffer.allocate(0)) {
            var spec = messageSpec(payload.protobuf(), NetworkDirection.PLAY_TO_SERVER);
            var raw = payload.raw().<UniBuffer>map(value -> value).orElse(empty);
            spec.attachmentPolicy().validate(raw.size());
            try (var frame = FrameCodec.encode(spec.id(), protobuf, raw)) {
                sendFrame(NetworkDirection.PLAY_TO_SERVER, connection::send, frame, trace, spec.id(), null);
                return frame.size();
            }
        }
    }

    public static void sendToServer(Connection connection, ProtoMessage<?> message) {
        sendToServer(connection, payload(message));
    }

    public static void sendToServer(Connection connection, ProtoMessage<?> message, @Nullable TraceContext trace) {
        sendToServer(connection, payload(message), trace);
    }

    public static void sendToServer(ProtoMessage<?> message) {
        sendToServer(payload(message));
    }

    public static void sendToServer(NetworkPayload<?> payload) {
        var listener = Minecraft.getInstance().getConnection();
        var connection = listener == null ? null : listener.getConnection();
        var trace = RuntimeTrace.client().context();
        if (!isChannelPresent(connection)) {
            try (payload) {
                NetworkTrace.dropped(trace, MessageDirection.CLIENT_TO_SERVER, payload.protobuf(),
                    "channel-unavailable");
            }
            return;
        }
        send(PacketDistributor.SERVER.noArg(), payload, trace, null);
    }

    public static void sendToClientPlayer(ProtoMessage<?> message, Player player) {
        sendToClientPlayer(payload(message), player);
    }

    public static void sendToClientPlayer(NetworkPayload<?> payload, Player player) {
        var trace = player instanceof ServerPlayer serverPlayer && serverPlayer.connection != null
            ? serverTrace(serverPlayer.connection.connection, serverPlayer) : null;
        send(PacketDistributor.PLAYER.with(() -> (ServerPlayer)player), payload, trace, player.getUUID());
    }

    public static void broadcastToVisiblePlayers(ProtoMessage<?> message, Entity centerEntity) {
        send(PacketDistributor.TRACKING_ENTITY.with(() -> centerEntity), payload(message),
            ServerModelService.networkTrace(centerEntity.level().getServer()), null);
    }

    public static void broadcastToVisiblePlayersAndSelf(ProtoMessage<?> message, Entity centerEntity) {
        send(PacketDistributor.TRACKING_ENTITY_AND_SELF.with(() -> centerEntity), payload(message),
            ServerModelService.networkTrace(centerEntity.level().getServer()), null);
    }

    public static void sendFrameToClient(Connection connection, OutboundFrame frame) {
        sendFrame(NetworkDirection.PLAY_TO_CLIENT, connection::send, frame, null, NetworkTrace.UNKNOWN, null);
    }

    private static void sendFrame(NetworkDirection direction,
        java.util.function.Consumer<net.minecraft.network.protocol.Packet<?>> sender, OutboundFrame frame,
        @Nullable TraceContext trace, int messageId, @Nullable UUID peer) {
        var diagnosticDirection = direction == NetworkDirection.PLAY_TO_SERVER ? MessageDirection.CLIENT_TO_SERVER
            : MessageDirection.SERVER_TO_CLIENT;
        NetworkTrace.frame(trace, diagnosticDirection, messageId, Frame.ATTEMPT, peer);
        FriendlyByteBuf buffer = new FriendlyByteBuf(Unpooled.buffer(frame.size(), frame.size()));
        var submitted = false;
        try {
            ForgeUniBufferIO.write(buffer, frame.borrow());
            var packet = direction.buildPacket(Pair.of(buffer, 0), CHANNEL_NAME).getThis();
            sender.accept(packet);
            submitted = true;
            NetworkTrace.submitted(trace, diagnosticDirection, messageId, frame.size(), peer);
        } finally {
            if (!submitted) {
                buffer.release();
                NetworkTrace.frame(trace, diagnosticDirection, messageId, Frame.SEND_FAILED, peer);
            }
        }
    }

    private static void send(PacketDistributor.PacketTarget target, NetworkPayload<?> payload,
        @Nullable TraceContext trace, @Nullable UUID peer) {
        try (payload; var protobuf = ProtocolBuffer.serialize(payload.protobuf())) {
            var attachment =
                payload.raw().<UniBuffer>map(value -> value).orElseGet(() -> ArrayBuffer.borrow(new byte[0]));
            var spec = messageSpec(payload.protobuf(), target.getDirection());
            spec.attachmentPolicy().validate(attachment.size());
            try (var frame = FrameCodec.encode(spec.id(), protobuf, attachment)) {
                sendFrame(target.getDirection(), target::send, frame, trace, spec.id(), peer);
            }
        }
    }

    private static ProtocolMessageSpec<?> messageSpec(ProtoMessage<?> message, NetworkDirection direction) {
        var spec = ProtocolMessages.REGISTRY.find(message.getClass()).orElseThrow(
            () -> new IllegalArgumentException("Unregistered protocol message type: " + message.getClass().getName()));
        var expected = direction == NetworkDirection.PLAY_TO_SERVER ? MessageDirection.CLIENT_TO_SERVER
            : MessageDirection.SERVER_TO_CLIENT;
        if (!spec.direction().accepts(expected)) {
            throw new IllegalArgumentException("Protocol message has the wrong network direction");
        }
        return spec;
    }

    private static void receive(NetworkEvent event, MessageDirection direction) {
        var context = event.getSource();
        var source = context.get();
        var trace = receiveTrace(source);
        var peer =
            direction == MessageDirection.CLIENT_TO_SERVER && NetworkTrace.enabled(trace) ? serverPeer(source) : null;
        var packet = event.getPayload();
        var frameBytes = packet.readableBytes();
        var start = packet.readerIndex();
        observeReceive(trace, direction, packet, start, frameBytes, Frame.RECEIVED, peer);
        try {
            var wire = com.elfmcys.ysm.buffer.SharedNativeBuffer.adopt(ForgeUniBufferIO.readNative(packet, frameBytes));
            try (var frame = FrameCodec.decode(wire, id -> ProtocolInbound.accepts(id, direction))) {
                var spec = ProtocolMessages.REGISTRY.find(frame.messageId()).orElseThrow();
                ProtocolInbound.dispatch(frame, spec, context, trace, direction, peer);
            }
        } catch (RuntimeException error) {
            observeReceive(trace, direction, packet, start, frameBytes, Frame.DROPPED, peer);
            YesSteveModel.LOGGER.warn("Rejected invalid YSM frame", error);
            if (direction == MessageDirection.SERVER_TO_CLIENT) {
                var connection = source.getNetworkManager();
                ClientNetworkIngress.submit(connection, ClientConnectionProtocol::failProtocolSession);
            }
        } finally {
            source.setPacketHandled(true);
        }
    }

    private static void observeReceive(@Nullable TraceContext trace, MessageDirection direction, FriendlyByteBuf packet,
        int start, int frameBytes, Frame stage, @Nullable UUID peer) {
        if (NetworkTrace.enabled(trace)) {
            var id = frameBytes == 0 ? NetworkTrace.UNKNOWN : packet.getUnsignedByte(start) >>> 1;
            NetworkTrace.frame(trace, direction, id, stage, peer);
        }
    }

    public static @Nullable TraceContext receiveTrace(NetworkEvent.Context source) {
        var connection = source.getNetworkManager();
        return source.getDirection() == NetworkDirection.PLAY_TO_CLIENT ? RuntimeTrace.client().context()
            : serverTrace(connection, source.getSender());
    }

    public static void bindServerTrace(Connection connection, TraceContext trace, UUID peer) {
        connection.channel().attr(SERVER_TRACE).setIfAbsent(new ServerTrace(trace, peer));
    }

    public static @Nullable UUID serverPeer(NetworkEvent.Context source) {
        var sender = source.getSender();
        if (sender != null)
            return sender.getUUID();
        var bound = boundServerTrace(source.getNetworkManager());
        return bound == null ? null : bound.peer;
    }

    private static @Nullable ServerTrace boundServerTrace(Connection connection) {
        var channel = connection.channel();
        return channel == null ? null : channel.attr(SERVER_TRACE).get();
    }

    private static @Nullable TraceContext serverTrace(Connection connection, @Nullable ServerPlayer sender) {
        var bound = boundServerTrace(connection);
        if (bound != null)
            return bound.trace;
        return sender == null ? null : ServerModelService.networkTrace(sender.level().getServer());
    }

    private record ServerTrace(TraceContext trace, UUID peer) {
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static NetworkPayload<?> payload(ProtoMessage<?> message) {
        return NetworkPayload.protobuf((ProtoMessage)message);
    }
}
