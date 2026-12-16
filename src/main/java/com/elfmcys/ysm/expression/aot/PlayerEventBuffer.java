package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.client.animation.FrameEffects;
import com.elfmcys.ysm.diagnostics.SyncTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.expression.host.EventArguments;
import com.elfmcys.ysm.expression.inventory.ProgramRole;
import com.elfmcys.ysm.geckolib3.core.processor.AnimationProcessor;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jetbrains.annotations.Nullable;

/**
 * One installation's pending initialization, event bindings and local deliveries. Remote inputs stay in selection order
 * until their turn, so the first handler sees the installed baseline, never a later roaming segment.
 *
 * <p>
 * The exclusive owner borrows this buffer across successive evaluations. The source and its descendants share a single
 * admission count. A queue length limit alone would let a handler replace itself indefinitely.
 */
final class PlayerEventBuffer {
    static final int MAX_LOCAL_SYNCS = 64;

    private List<VoidProgram> pendingInit;
    final List<VoidProgram> update;
    final List<VoidProgram> sync;
    private final ArrayDeque<Delivery> deliveries = new ArrayDeque<>();
    private int accepted;
    private boolean draining;

    PlayerEventBuffer(Map<String, ? extends List<? extends EventProgram>> handlers, Object generation) {
        pendingInit = bind(handlers, "player_init", ProgramRole.EVENT_PLAYER_INIT, generation);
        update = bind(handlers, "player_update", ProgramRole.EVENT_PLAYER_UPDATE, generation);
        sync = bind(handlers, "sync", ProgramRole.EVENT_SYNC, generation);
    }

    private static List<VoidProgram> bind(Map<String, ? extends List<? extends EventProgram>> handlers, String name,
        ProgramRole role, Object generation) {
        var values = handlers.get(name);
        if (values == null)
            return List.of();
        var result = new ArrayList<VoidProgram>(values.size());
        for (var value : values) {
            if (!(value instanceof VoidProgram program) || program.location().role() != role
                || !program.binding().executionGeneration().equals(generation)) {
                throw new IllegalArgumentException("invalid " + name + " event binding");
            }
            result.add(program);
        }
        return List.copyOf(result);
    }

    boolean initialized() {
        return pendingInit.isEmpty();
    }

    void initialize(EntityExpressionRuntime.Evaluation evaluation) {
        if (initialized())
            return;
        // A failed installation must not replay already emitted init effects.
        var handlers = pendingInit;
        pendingInit = List.of();
        for (var handler : handlers)
            evaluation.execute(handler);
    }

    void enqueue(EventArguments arguments, AnimationProcessor<?> processor, TraceContext trace,
        @Nullable FrameEffects.Producer producer) {
        SyncTrace.event(trace, SyncTrace.Stage.TRIGGER, 1);
        if (accepted == MAX_LOCAL_SYNCS) {
            SyncTrace.event(trace, SyncTrace.Stage.LOCAL_DROP, 1);
            return;
        }
        deliveries.addLast(new Delivery(arguments, processor, trace, producer));
        accepted++;
    }

    void finish(EntityExpressionRuntime owner, boolean successful) {
        if (accepted == 0 || draining)
            return;
        draining = true;
        try {
            if (!successful)
                return;
            Delivery next;
            while (owner.acceptsEvents(this) && (next = deliveries.pollFirst()) != null) {
                SyncTrace.event(next.trace, SyncTrace.Stage.LOCAL_DELIVER, 1);
                next.processor.dispatchSync(next.arguments, next.trace);
                if (next.producer != null && owner.acceptsEvents(this))
                    next.producer.sync(next.arguments);
            }
        } finally {
            draining = false;
            discard();
        }
    }

    void discard() {
        accepted = 0;
        Delivery dropped;
        while ((dropped = deliveries.pollFirst()) != null)
            SyncTrace.event(dropped.trace, SyncTrace.Stage.LOCAL_DROP, 1);
    }

    private record Delivery(EventArguments arguments, AnimationProcessor<?> processor, TraceContext trace,
        @Nullable FrameEffects.Producer producer) {
    }
}
