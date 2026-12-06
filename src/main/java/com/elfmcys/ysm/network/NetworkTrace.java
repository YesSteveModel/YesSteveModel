package com.elfmcys.ysm.network;

import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.diagnostics.TraceCounter;
import com.elfmcys.ysm.network.frame.OutboundFrame;
import com.elfmcys.ysm.network.protocol.MessageDirection;
import com.elfmcys.ysm.network.protocol.ProtocolMessages;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;
import org.jetbrains.annotations.Nullable;
import us.hebi.quickbuf.ProtoMessage;

/** Fixed NETWORK columns. The protocol registry supplies all message identities and legal directions. */
public final class NetworkTrace {
    public enum Frame {
        ATTEMPT("try"), SUBMITTED("sub"), SEND_FAILED("fail"), RECEIVED("rx"), PARSED("ok"), DROPPED("drop"),
        ENQUEUED("enq"), QUEUE_REJECTED("erej"), DISPATCH_ATTEMPT("dtry"), DISPATCH_SUBMITTED("dsub"),
        DISPATCH_BYTES("dbytes"), DISPATCH_FAILED("dfail");

        private final String key;

        Frame(String key) {
            this.key = key;
        }
    }

    public enum Event {
        HARD_REJECT, SOFT_ENTER, SOFT_POLL, SOFT_RESUME, SOFT_END, WRITABLE_ENTER, WRITABLE_POLL, WRITABLE_RESUME,
        WRITABLE_END, WATER_ENTER, WATER_POLL, WATER_RESUME, WATER_END, RATE_ENTER, RATE_POLL, RATE_RESUME, RATE_END,
        TRANSFER_START, TRANSFER_QUEUE, TRANSFER_DONE, TRANSFER_CANCEL, TRANSFER_FAILED, TRANSFER_RELEASE,
        FRAGMENT_ACCEPT, FRAGMENT_BYTES, UPLOAD_ATTEMPT, UPLOAD_SUBMIT, UPLOAD_BYTES, UPLOAD_FAILED;

        private final String key = name().toLowerCase(Locale.ROOT);
        private final TraceCounter column = TraceCounter.info(TraceCategory.NETWORK, ordinal(), key);
    }

    public static final int UNKNOWN = -1;
    private static final int UNKNOWN_INDEX = 128;
    private static final TraceCounter[][][] FRAME_COLUMNS = frameColumns();

    private NetworkTrace() {}

    public static boolean enabled(@Nullable TraceContext trace) {
        return trace != null && trace.enabled(TraceCategory.NETWORK);
    }

    public static void frame(@Nullable TraceContext trace, MessageDirection direction, int id, Frame stage) {
        frame(trace, direction, id, stage, null);
    }

    public static void frame(@Nullable TraceContext trace, MessageDirection direction, int id, Frame stage,
        @Nullable UUID peer) {
        if (enabled(trace))
            frame(trace, direction, id, stage, peer, false, null);
    }

    public static void submitted(@Nullable TraceContext trace, MessageDirection direction, int id, int size,
        @Nullable UUID peer) {
        if (!enabled(trace))
            return;
        var detail =
            trace.isClient() && id == ProtocolMessages.PREVIEW_UPLOAD_FRAGMENT_ID ? "frame-bytes=" + size : null;
        frame(trace, direction, id, Frame.SUBMITTED, peer, false, detail);
    }

    public static void dropped(@Nullable TraceContext trace, MessageDirection direction, ProtoMessage<?> message,
        String reason) {
        dropped(trace, direction, message, reason, null);
    }

    public static void dropped(@Nullable TraceContext trace, MessageDirection direction, ProtoMessage<?> message,
        String reason, @Nullable UUID peer) {
        if (enabled(trace)) {
            var id = messageId(message);
            frame(trace, direction, id, Frame.DROPPED, peer, false, "reason=" + reason);
        }
    }

    public static void stateQueue(TraceContext trace, UUID peer, ProtoMessage<?> message, boolean broadcast,
        boolean accepted) {
        if (enabled(trace)) {
            var stage = accepted ? Frame.ENQUEUED : Frame.QUEUE_REJECTED;
            frame(trace, MessageDirection.SERVER_TO_CLIENT, messageId(message), stage, peer, broadcast, null);
        }
    }

    public static void dispatchFrame(@Nullable TraceContext trace, OutboundFrame frame, Frame stage,
        @Nullable UUID peer, boolean broadcast, long transfer) {
        if (!enabled(trace))
            return;
        var id = frame.size() == 0 ? UNKNOWN : Byte.toUnsignedInt(frame.borrow().nio().get(0)) >>> 1;
        var direction = MessageDirection.SERVER_TO_CLIENT;
        var counter = column(direction, id, stage, broadcast);
        var bytes = stage == Frame.DISPATCH_SUBMITTED ? column(direction, id, Frame.DISPATCH_BYTES, broadcast) : null;
        var size = bytes == null ? 1 : frame.size();
        if (peer != null && grouped(id))
            trace.countFor(peer, transfer, counter, bytes, size, null);
        else if (bytes != null)
            trace.count(counter, bytes, size);
        else
            trace.count(counter, 1);
    }

    public static void event(@Nullable TraceContext trace, Event event, @Nullable UUID player,
        @Nullable String reason) {
        if (enabled(trace))
            count(trace, player, event.column, reason == null ? null : () -> "reason=" + reason);
    }

    public static void transfer(@Nullable TraceContext trace, @Nullable UUID player, long id, Event phase,
        String reason) {
        if (!enabled(trace))
            return;
        if (trace.isClient())
            trace.info(TraceCategory.NETWORK,
                "transfer=" + Long.toUnsignedString(id) + " phase=" + phase.key + " reason=" + reason);
        else if (player != null)
            trace.countFor(player, id, phase.column, null, 1,
                () -> "transfer=" + Long.toUnsignedString(id) + " reason=" + reason);
        else
            trace.count(phase.column, 1, () -> "transfer=" + Long.toUnsignedString(id) + " reason=" + reason);
    }

    public static void clientProgress(@Nullable TraceContext trace, long id, Event phase, long bytes) {
        if (!enabled(trace))
            return;
        var units = switch (phase) {
            case FRAGMENT_ACCEPT -> Event.FRAGMENT_BYTES.column;
            case UPLOAD_SUBMIT -> Event.UPLOAD_BYTES.column;
            default -> null;
        };
        trace.countFor(null, id, phase.column, units, units == null ? 1 : bytes, null);
    }

    private static int messageId(ProtoMessage<?> message) {
        var spec = ProtocolMessages.REGISTRY.find(message.getClass()).orElse(null);
        return spec == null ? UNKNOWN : spec.id();
    }

    private static void frame(TraceContext trace, MessageDirection direction, int id, Frame stage, @Nullable UUID peer,
        boolean broadcast, @Nullable String detail) {
        if (trace.isClient()) {
            var key = direction == MessageDirection.CLIENT_TO_SERVER ? "c2s_" : "s2c_";
            trace.info(TraceCategory.NETWORK,
                key + (id == UNKNOWN ? "unk" : id) + '_' + stage.key + "=1" + (detail == null ? "" : " " + detail));
        } else {
            var player = grouped(id) ? peer : null;
            count(trace, player, column(direction, id, stage, broadcast), detail == null ? null : () -> detail);
        }
    }

    private static void count(TraceContext trace, @Nullable UUID player, TraceCounter counter,
        @Nullable Supplier<String> sample) {
        if (player == null)
            trace.count(counter, 1, sample);
        else
            trace.countFor(player, counter, 1, sample);
    }

    private static TraceCounter column(MessageDirection direction, int id, Frame stage, boolean broadcast) {
        var columns = FRAME_COLUMNS[broadcast && routedState(id) ? 2 : direction.ordinal()];
        var group = columns[id >= 0 && id < UNKNOWN_INDEX ? id : UNKNOWN_INDEX];
        var index = stage.ordinal();
        return group == null || group[index] == null ? FRAME_COLUMNS[direction.ordinal()][UNKNOWN_INDEX][index]
            : group[index];
    }

    private static boolean routedState(int id) {
        return switch (id) {
            case ProtocolMessages.SELECTION_CHANGE_ID, ProtocolMessages.SELECTION_STATE_SYNC_ID,
                ProtocolMessages.ENTITY_STATE_SYNC_ID, ProtocolMessages.ENTITY_TRACK_ID,
                ProtocolMessages.PLAYER_FLAGS_ID, ProtocolMessages.SELECTION_DIRECTIVE_ID,
                ProtocolMessages.SERVER_FLAGS_ID -> true;
            default -> false;
        };
    }

    private static boolean grouped(int id) {
        return routedState(id) || switch (id) {
            case ProtocolMessages.METADATA_PREFIX_REQUEST_ID, ProtocolMessages.MODEL_CHUNK_REQUEST_ID,
                ProtocolMessages.PRESENTATION_PAGE_REQUEST_ID, ProtocolMessages.RESOURCE_TRANSFER_CANCEL_ID,
                ProtocolMessages.RESOURCE_TRANSFER_FAILURE_ID, ProtocolMessages.METADATA_PREFIX_FRAGMENT_ID,
                ProtocolMessages.CHUNK_FRAGMENT_ID, ProtocolMessages.PREVIEW_FRAGMENT_ID,
                ProtocolMessages.ICON_FRAGMENT_ID, ProtocolMessages.PACK_COVER_FRAGMENT_ID,
                ProtocolMessages.PREVIEW_AVAILABLE_ID, ProtocolMessages.GEN_PREVIEW_START_ID,
                ProtocolMessages.MISSING_PREVIEW_QUERY_ID, ProtocolMessages.MISSING_PREVIEW_FRAGMENT_ID,
                ProtocolMessages.PREVIEW_UPLOAD_REQUEST_ID, ProtocolMessages.PREVIEW_UPLOAD_ADMISSION_ID,
                ProtocolMessages.PREVIEW_UPLOAD_FRAGMENT_ID, ProtocolMessages.PREVIEW_REPAIR_RESULT_ID -> true;
            default -> false;
        };
    }

    private static TraceCounter[][][] frameColumns() {
        var columns = new TraceCounter[3][UNKNOWN_INDEX + 1][];
        var next = Event.values().length;
        var stages = Frame.values();
        for (int route = 0; route < columns.length; route++) {
            var direction = route == 0 ? MessageDirection.CLIENT_TO_SERVER : MessageDirection.SERVER_TO_CLIENT;
            var byId = columns[route];
            for (var id = 0; id <= UNKNOWN_INDEX; id++) {
                if (route == 2 && !routedState(id))
                    continue;
                var spec = ProtocolMessages.REGISTRY.find(id).orElse(null);
                // A registered but wrong-direction input is kept by type in the receive and drop columns.
                if (spec == null && id != UNKNOWN_INDEX)
                    continue;
                var legal = spec == null || spec.direction().accepts(direction);
                var prefix = route == 0 ? "c2s_" : route == 2 ? "s2c_b_" : grouped(id) ? "s2c_u_" : "s2c_";
                var key = prefix + (id == UNKNOWN_INDEX ? "unk" : id) + '_';
                var group = new TraceCounter[stages.length];
                for (var stage : stages) {
                    var receive = stage == Frame.RECEIVED || stage == Frame.PARSED || stage == Frame.DROPPED;
                    if (receive != (route == 0) || route == 2 && stage.ordinal() < Frame.ENQUEUED.ordinal()
                        || !legal && stage != Frame.RECEIVED && stage != Frame.DROPPED)
                        continue;
                    group[stage.ordinal()] = TraceCounter.info(TraceCategory.NETWORK, next++, key + stage.key);
                }
                byId[id] = group;
            }
        }
        return columns;
    }
}
