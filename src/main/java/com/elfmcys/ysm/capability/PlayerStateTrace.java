package com.elfmcys.ysm.capability;

import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.diagnostics.TraceCounter;
import com.elfmcys.ysm.diagnostics.TraceText;
import com.elfmcys.ysm.network.protocol.RoamingValues;
import dev.semaweave.RoamingPayload;
import java.util.List;
import org.jetbrains.annotations.Nullable;

final class PlayerStateTrace {
    private static final TraceCategory ANIMATION = TraceCategory.ANIMATION;
    private static final TraceCounter TEXTURE = TraceCounter.info(ANIMATION, 32, "remote-texture");
    private static final TraceCounter ACCEPTED = TraceCounter.info(ANIMATION, 34, "roam-accept");
    private static final TraceCounter ACCEPTED_FIELDS = TraceCounter.info(ANIMATION, 35, "roam-accept-cols");
    private static final TraceCounter WAITING = TraceCounter.info(ANIMATION, 36, "roam-wait");
    private static final TraceCounter WAITING_FIELDS = TraceCounter.info(ANIMATION, 37, "roam-wait-cols");
    private static final TraceCounter APPLIED = TraceCounter.info(ANIMATION, 38, "roam-apply");
    private static final TraceCounter APPLIED_FIELDS = TraceCounter.info(ANIMATION, 39, "roam-apply-cols");
    private static final TraceCounter DROPPED = TraceCounter.info(ANIMATION, 52, "roam-drop");
    private static final TraceCounter INSTALLED = TraceCounter.info(ANIMATION, 53, "roam-install");
    private static final TraceCounter INSTALLED_FIELDS = TraceCounter.info(ANIMATION, 54, "roam-init-fields");
    static final TraceCounter GAMEPLAY = TraceCounter.info(ANIMATION, 55, "gameplay-apply");
    static final TraceCounter GAMEPLAY_FIELDS = TraceCounter.info(ANIMATION, 56, "gameplay-cols");
    static final TraceCounter EFFECTS = TraceCounter.info(ANIMATION, 57, "effects-apply");
    static final TraceCounter EFFECT_ENTRIES = TraceCounter.info(ANIMATION, 58, "effects-entries");

    private PlayerStateTrace() {}

    static boolean animation(@Nullable TraceContext trace) {
        return trace != null && trace.enabled(ANIMATION);
    }

    static void texture(@Nullable TraceContext trace, int subject, CommittedSelection selection) {
        if (animation(trace))
            trace.count(TEXTURE, 1, () -> "subject=" + subject + " intent=" + selection.intentId() + " texture="
                + TraceText.field(selection.texture(), 60));
    }

    static void wheel(@Nullable TraceContext trace, int subject, CommittedSelection selection, String result) {
        if (animation(trace))
            trace.info(ANIMATION,
                "remote-wheel subject=" + subject + " intent=" + selection.intentId() + " result=" + result + " wheel="
                    + (selection.animation().isEmpty() ? "<stopped>" : TraceText.field(selection.animation(), 60)));
    }

    static void accepted(@Nullable TraceContext trace, int subject, CommittedSelection selection, RoamingValues values,
        boolean full) {
        if (animation(trace))
            trace.count(ACCEPTED, ACCEPTED_FIELDS, values.ids().length,
                () -> wireSample(subject, selection, values, full, "accepted"));
    }

    static void waiting(@Nullable TraceContext trace, RoamingValues values) {
        if (animation(trace))
            trace.count(WAITING, WAITING_FIELDS, values.ids().length);
    }

    static void installed(TraceContext trace, int subject, long intent, List<String> fields, RoamingPayload payload) {
        if (animation(trace))
            trace.count(INSTALLED, INSTALLED_FIELDS, fields.size(), () -> roamingSample(subject, intent,
                payload.fields(), payload.values(), fields::get, true, "installed"));
    }

    static void applied(@Nullable TraceContext trace, int subject, long intent, List<String> fields,
        RoamingPayload payload, boolean full, String stage) {
        if (animation(trace))
            trace.count(APPLIED, APPLIED_FIELDS, full ? fields.size() : payload.fields().length,
                () -> roamingSample(subject, intent, payload.fields(), payload.values(), fields::get, full, stage));
    }

    static void dropped(@Nullable TraceContext trace, int subject, long intent, int count, String reason) {
        if (count != 0 && animation(trace))
            trace.count(DROPPED, count, () -> "subject=" + subject + " intent=" + intent + " reason=" + reason);
    }

    private static String wireSample(int subject, CommittedSelection selection, RoamingValues values, boolean full,
        String stage) {
        return roamingSample(subject, selection.intentId(), values.ids(), values.values(),
            id -> selection.dictionary().names()[id], full, stage);
    }

    private static String roamingSample(int subject, long intent, short[] ids, float[] values,
        java.util.function.IntFunction<String> name, boolean full, String stage) {
        var text = new StringBuilder("subject=").append(subject).append(" intent=").append(intent).append(" roam=")
            .append(stage).append(full ? " full" : " delta");
        for (var index = 0; index < ids.length && text.length() < 80; index++)
            text.append(' ').append(TraceText.field(name.apply(ids[index]), 24)).append('=').append(values[index]);
        if (ids.length == 0)
            text.append(" {}");
        return text.toString();
    }
}
