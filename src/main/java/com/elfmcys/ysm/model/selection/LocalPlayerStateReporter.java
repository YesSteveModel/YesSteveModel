package com.elfmcys.ysm.model.selection;

import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.diagnostics.TraceCounter;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.model.storage.NamedRoamingSnapshot;
import com.elfmcys.ysm.network.protocol.NegotiatedSessionPolicy;
import com.elfmcys.ysm.network.protocol.PlayerStateReportPlanner;
import com.elfmcys.ysm.network.protocol.RoamingDictionary;
import com.elfmcys.ysm.proto.network.SelectionStateSyncProto;
import dev.semaweave.RoamingPayload;
import java.util.Arrays;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.jetbrains.annotations.Nullable;

final class LocalPlayerStateReporter {
    private static final TraceCounter SENT = TraceCounter.info(TraceCategory.ANIMATION, 0, "local_state_sent");
    private static final TraceCounter SENT_FIELDS = TraceCounter.info(TraceCategory.ANIMATION, 1, "sent_state_vals");
    private static final TraceCounter UNSENT = TraceCounter.info(TraceCategory.ANIMATION, 2, "local_state_lost");
    private static final TraceCounter UNSENT_FIELDS = TraceCounter.info(TraceCategory.ANIMATION, 3, "lost_state_vals");
    private final SelectionTransportPort transport;
    private final Supplier<TraceContext> trace;
    private final PlayerStateReportPlanner planner = new PlayerStateReportPlanner();

    LocalPlayerStateReporter(SelectionTransportPort transport, Supplier<TraceContext> trace) {
        this.transport = transport;
        this.trace = trace;
    }

    void setAnimation(String animation) {
        planner.setAnimation(animation);
    }

    void retire() {
        planner.endSession();
    }

    void selectionCommitted(@Nullable NegotiatedSessionPolicy policy, ClientSelectionOwner.CurrentSelection selection,
        NamedRoamingSnapshot initial) {
        if (policy == null)
            return;
        planner.beginSession(policy.stateReportPolicy());
        planner.selectionCommitted(selection.intentId(), selection.dictionary(),
            initial.toPayload(Arrays.asList(selection.dictionary().names())));
    }

    void tick(int entityId, ClientSelectionOwner.CurrentSelection selected, ClientSelectionOwner.Player capability) {
        if (capability == null || !capability.installedForSelection(selected.operation())
            || !capability.matchesSelection(selected.target()))
            return;
        var sample = capability.roamingSnapshot(selected.target().identity());
        if (sample.available() && sample.operation() == selected.operation())
            submitOpportunity(planner, System.nanoTime(), entityId, sample.values(), sample.installation(),
                report -> send(report, selected.dictionary()));
    }

    private void send(SelectionStateSyncProto report, RoamingDictionary dictionary) {
        boolean sent = false;
        try {
            sent = transport.report(report);
        } finally {
            var diagnostic = trace.get();
            if (diagnostic != null && diagnostic.enabled(TraceCategory.ANIMATION)) {
                var state = report.state();
                int fields = state.hasRoaming() ? state.roamingUnsafe().ids().size() : 0;
                diagnostic.count(sent ? SENT : UNSENT, sent ? SENT_FIELDS : UNSENT_FIELDS,
                    fields + (state.hasAnimation() ? 1 : 0), () -> sample(report, dictionary));
            }
        }
    }

    private static String sample(SelectionStateSyncProto report, RoamingDictionary dictionary) {
        var state = report.state();
        var text = new StringBuilder().append("entity=").append(report.entityId()).append(" intent=")
            .append(report.intentId());
        if (state.hasRoaming()) {
            var roaming = state.roamingUnsafe();
            var names = dictionary.names();
            for (int i = 0; i < roaming.ids().size() && text.length() < 96; i++)
                text.append(' ').append(names[roaming.ids().getInt(i)]).append('=')
                    .append(roaming.values_().getFloat(i));
        }
        if (text.length() < 96 && state.hasAnimation()) {
            var animation = state.animationUnsafe();
            text.append(" animation=");
            if (animation.hasStopped())
                text.append("stopped");
            else {
                var name = animation.animationId();
                text.append(name, 0, Math.min(name.length(), 32));
            }
        }
        return text.toString();
    }

    static void submitOpportunity(PlayerStateReportPlanner planner, long now, int entityId, RoamingPayload sample,
        EntityExpressionRuntime.Installation installation, Consumer<SelectionStateSyncProto> sender) {
        Runnable submit = () -> planner.observe(now, entityId, sample).ifPresent(report -> {
            try {
                sender.accept(report);
            } catch (RuntimeException ignored) {
                // Each opportunity consumes its sample even when a best-effort send fails.
            }
        });
        if (installation == null)
            submit.run();
        else
            installation.commit(submit);
    }
}
