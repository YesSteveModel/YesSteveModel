package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.entity.EffectSnapshot.Camera;
import com.elfmcys.ysm.client.entity.EffectSnapshot.Channel;
import com.elfmcys.ysm.client.entity.EffectSnapshot.Instance;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime.Evaluation;
import com.elfmcys.ysm.model.resource.client.render.EffectParameterPlan;
import com.elfmcys.ysm.model.resource.client.render.EffectParameterPlan.Entry;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jetbrains.annotations.Nullable;

import static com.elfmcys.ysm.client.entity.EffectSettings.*;

/**
 * One world animation session, including compatible skin changes. All accesses require the owner's execution right. The
 * effect component receives only values at ACTION calls, never a continuation into the script.
 */
public final class EffectSessionState {
    private static final int QUEUE_LIMIT = 32;
    private static final int LIVE_LIMIT = 16;
    private static final int CHANNELS = Channel.values().length;
    private static final Comparator<Instance> ORDER = Comparator.comparingInt(Instance::index);
    private final EffectParameterPlan plan;
    private final int subject;
    private final EffectBoneOverrides bones;
    private final List<Request> pending = new ArrayList<>();
    private EffectSettings settings;
    private EffectSettings sampledSettings;
    private int permissions;
    private long sequence;
    private boolean actions = true;
    private @Nullable Instance current;
    private @Nullable Write[] continuous;
    private @Nullable Sample completed;
    private @Nullable Sample staged;
    private @Nullable EffectSnapshot snapshot;
    private float emptyTime = -1;
    private float stagedEmptyTime = -1;

    private record Write(Channel channel, float intensity, float r, float g, float b, long sequence) {
        Write faded(float progress) {
            float factor = 1 - progress;
            return new Write(channel, intensity * factor * factor, r, g, b, sequence);
        }
    }

    private record Request(@Nullable Entry entry, @Nullable Write camera, float duration, float a, float b, float c,
        float d) {
        int requires() {
            return entry == null ? CAMERA : needs(entry);
        }
    }

    private record Pulse(Request request, double start, @Nullable Instance instance) {
    }

    private record Condition(double start, Instance instance) {
    }

    private record Sample(double time, double elapsed, Condition[] conditions, List<Pulse> pulses,
        @Nullable Write[] held, @Nullable float[] bloom, @Nullable float[] distortion) {
    }

    public EffectSessionState(EffectParameterPlan plan, boolean local, int boneCount) {
        this(plan, local ? SELF : OTHER, boneCount);
    }

    EffectSessionState(EffectParameterPlan plan, int subject, int boneCount) {
        this.plan = plan;
        this.subject = subject;
        bones = new EffectBoneOverrides(boneCount);
    }

    public void configure(EffectSettings next, boolean visible) {
        int allowed = visible ? next.permissions(subject) : 0;
        if (next == settings && permissions == allowed)
            return;
        int revoked = permissions & ~allowed;
        if (settings != null && next != settings)
            revoked |= next.revokedSince(settings);
        if ((revoked & subject) != 0)
            revoked |= FEATURES;
        settings = next;
        permissions = allowed;
        if ((revoked & FEATURES) != 0) {
            int removed = revoked;
            bones.clear(removed);
            pending.removeIf(request -> (request.requires() & removed) != 0);
            if ((removed & CAMERA) != 0)
                continuous = null;
            if ((removed & FEATURES) == FEATURES || permissions == 0) {
                completed = null;
                sampledSettings = null;
                emptyTime = -1;
            } else if (completed != null) {
                var conditions = completed.conditions;
                for (var entry : plan.entries())
                    if ((needs(entry) & removed) != 0)
                        conditions[entry.index()] = null;
                completed.pulses.removeIf(pulse -> (pulse.request.requires() & removed) != 0);
                completed = new Sample(completed.time, completed.elapsed, conditions, completed.pulses,
                    (removed & CAMERA) != 0 ? null : completed.held, (removed & BLOOM) != 0 ? null : completed.bloom,
                    (removed & DISTORTION) != 0 ? null : completed.distortion);
            }
            snapshot = completed == null ? null : freeze(completed);
        }
    }

    void actions(boolean allowed) {
        actions = allowed;
    }

    boolean enabled() {
        return permissions != 0;
    }

    public void pulse(String name, float duration, float a, float b, float c, float d) {
        if (!actions || permissions == 0 || !canQueue(duration))
            return;
        var entry = plan.find(name);
        if (entry != null && enabled(entry))
            pending.add(new Request(entry, null, Math.min(duration, 600), finite(a), finite(b), finite(c), finite(d)));
    }

    private boolean canQueue(float duration) {
        return duration > 0 && Float.isFinite(duration) && pending.size() < QUEUE_LIMIT;
    }

    private boolean enabled(Entry entry) {
        int required = needs(entry);
        return (permissions & required) == required;
    }

    private static float finite(float value) {
        return Float.isFinite(value) ? value : 0;
    }

    private static boolean valid(float value) {
        return value >= 0 && Float.isFinite(value);
    }

    public boolean acceptsBloom() {
        return actions && (permissions & BLOOM) != 0;
    }

    public boolean acceptsDistortion() {
        return actions && (permissions & DISTORTION) != 0;
    }

    public void bloom(int index, float intensity, float r, float g, float b) {
        if (acceptsBloom() && valid(intensity) && valid(r) && valid(g) && valid(b))
            bones.bloom(index, intensity, r, g, b);
    }

    public void distortion(int index, float strength) {
        if (acceptsDistortion() && valid(strength))
            bones.distortion(index, strength);
    }

    public void camera(String name, float intensity, float r, float g, float b) {
        if (!actions || (permissions & CAMERA) == 0 || !valid(intensity))
            return;
        var channel = Channel.parse(name);
        if (channel == null)
            return;
        if (continuous == null)
            continuous = new Write[CHANNELS];
        continuous[channel.ordinal()] = intensity == 0 ? null : write(channel, intensity, r, g, b);
    }

    public void cameraPulse(String name, float duration, float intensity, float r, float g, float b) {
        if (!actions || (permissions & CAMERA) == 0 || intensity == 0 || !valid(intensity) || !canQueue(duration))
            return;
        var channel = Channel.parse(name);
        if (channel != null)
            pending.add(new Request(null, write(channel, intensity, r, g, b), Math.min(duration, 600), 0, 0, 0, 0));
    }

    private Write write(Channel channel, float intensity, float r, float g, float b) {
        return new Write(channel, intensity, tint(r), tint(g), tint(b), ++sequence);
    }

    private static float tint(float value) {
        return Float.isFinite(value) ? Math.max(0, Math.min(1, value)) : 1;
    }

    public float age() {
        return current == null ? 0 : current.age();
    }

    public float duration() {
        return current == null ? 0 : current.duration();
    }

    public float progress() {
        return current == null ? 0 : current.progress();
    }

    public float arg(int index) {
        return current == null ? 0 : current.arg(index);
    }

    /** Called after physics parameters, still inside the originating main evaluation. */
    public void sample(Evaluation evaluation, double time, double x, double y, double z) {
        discard();
        if (permissions == 0)
            return;
        // A skin with a standalone emissive texture still needs the latest logical time after rebind.
        // Leave ordinary models on a scalar path even if effects are enabled globally.
        if (plan.entries().isEmpty() && pending.isEmpty() && continuous == null && !bones.hasBloom()
            && (completed == null || completed.pulses.isEmpty())) {
            stagedEmptyTime = (float)time;
            return;
        }
        double delta = completed == null ? 0 : Math.max(0, time - completed.time);
        double elapsed = completed == null ? 0 : completed.elapsed + delta;
        var next = new ArrayList<Pulse>();
        if (completed != null) {
            for (var pulse : completed.pulses)
                if ((float)(elapsed - pulse.start) < pulse.request.duration)
                    next.add(pulse);
        }
        int survivors = next.size();
        var conditions = new Condition[plan.entries().size()];
        for (var entry : plan.entries()) {
            if (!entry.hasCondition() || !enabled(entry) || !entry.active(evaluation))
                continue;
            int index = entry.index();
            var prior = completed == null ? null : completed.conditions[index];
            // The float supplied to Molang and the frame block must never feed back into the clock.
            conditions[index] =
                prior == null ? new Condition(elapsed, create(evaluation, entry, x, y, z, null)) : new Condition(
                    prior.start, advance(evaluation, entry, prior.instance, (float)(elapsed - prior.start)));
        }
        for (var request : pending) {
            if (next.size() == LIVE_LIMIT)
                break;
            var instance = request.entry == null ? null : create(evaluation, request.entry, x, y, z, request);
            next.add(new Pulse(request, elapsed, instance));
        }
        pending.clear();
        // The survivors keep their FIFO positions but their dynamic programs run after all newcomers.
        for (int i = 0; i < survivors; i++) {
            var prior = next.get(i);
            if (prior.instance != null)
                next.set(i, new Pulse(prior.request, prior.start,
                    advance(evaluation, prior.request.entry, prior.instance, (float)(elapsed - prior.start))));
        }
        // A local sync can replace any of these writes before commit or a later settings refresh.
        staged = new Sample(time, elapsed, conditions, next, continuous == null ? null : continuous.clone(),
            bones.bloom(), bones.distortion());
    }

    private Instance create(Evaluation evaluation, Entry entry, double x, double y, double z, @Nullable Request pulse) {
        return evaluate(evaluation, entry,
            new Instance(entry.index(), x, y, z, 0, pulse == null ? 0 : pulse.duration, pulse == null ? 0 : pulse.a,
                pulse == null ? 0 : pulse.b, pulse == null ? 0 : pulse.c, pulse == null ? 0 : pulse.d,
                entry.newParameters()),
            true);
    }

    private Instance advance(Evaluation evaluation, Entry entry, Instance prior, float age) {
        var instance = new Instance(entry.index(), prior.startupX(), prior.startupY(), prior.startupZ(), age,
            prior.duration(), prior.a(), prior.b(), prior.c(), prior.d(),
            entry.hasDynamic() ? prior.parameters().clone() : prior.parameters());
        return entry.hasDynamic() ? evaluate(evaluation, entry, instance, false) : instance;
    }

    private Instance evaluate(Evaluation evaluation, Entry entry, Instance instance, boolean initial) {
        var previous = current;
        current = instance;
        try {
            if (initial)
                entry.startup(evaluation, instance.parameters());
            entry.dynamic(evaluation, instance.parameters());
            return instance;
        } finally {
            current = previous;
        }
    }

    /** Commit only after the enclosing round, sync drain, read cleanup and Extract all succeeded. */
    public void commit() {
        if (staged != null) {
            sampledSettings = settings;
            snapshot = freeze(staged);
            completed = staged;
            emptyTime = -1;
            staged = null;
        } else if (stagedEmptyTime >= 0) {
            sampledSettings = settings;
            emptyTime = stagedEmptyTime;
            stagedEmptyTime = -1;
            completed = null;
            snapshot = null;
        }
    }

    void discard() {
        staged = null;
        stagedEmptyTime = -1;
    }

    public @Nullable EffectSnapshot snapshot() {
        if (snapshot == null && emptyTime >= 0)
            snapshot = new EffectSnapshot(emptyTime, List.of(), null, null, null);
        return snapshot;
    }

    /** Reusing a paused sample cannot authorize a new output. */
    @Nullable
    EffectSettings sampledSettings() {
        return sampledSettings;
    }

    @Nullable
    EffectSnapshot observe(boolean emissive) {
        if (emissive)
            return snapshot();
        if (snapshot == null
            || snapshot.instances().isEmpty() && snapshot.camera() == null && snapshot.bloomRgbi() == null)
            return null;
        return snapshot;
    }

    private EffectSnapshot freeze(Sample sample) {
        var ordered = new ArrayList<Instance>();
        for (var condition : sample.conditions)
            if (condition != null)
                ordered.add(condition.instance);
        var winners = sample.held == null ? null : sample.held.clone();
        for (var pulse : sample.pulses) {
            if (pulse.instance != null) {
                ordered.add(pulse.instance);
                continue;
            }
            if (winners == null)
                winners = new Write[CHANNELS];
            var contender = pulse.request.camera.faded((float)(sample.elapsed - pulse.start) / pulse.request.duration);
            int i = contender.channel.ordinal();
            var incumbent = winners[i];
            if (incumbent == null || contender.intensity > incumbent.intensity
                || contender.intensity == incumbent.intensity && contender.sequence > incumbent.sequence)
                winners[i] = contender;
        }
        // Stable sorting preserves condition-before-FIFO within each declaration.
        if (!sample.pulses.isEmpty())
            ordered.sort(ORDER);
        return new EffectSnapshot((float)sample.time, List.copyOf(ordered), camera(winners), sample.bloom,
            sample.distortion);
    }

    private @Nullable Camera camera(Write[] winners) {
        if (winners == null)
            return null;
        float[] weights = null;
        for (int i = 0; i < winners.length; i++) {
            if (winners[i] != null && winners[i].intensity > 0) {
                if (weights == null)
                    weights = new float[CHANNELS];
                weights[i] = winners[i].intensity;
            }
        }
        var tint = winners[Channel.TINT.ordinal()];
        return weights == null ? null
            : new Camera(weights, tint == null ? 1 : tint.r, tint == null ? 1 : tint.g, tint == null ? 1 : tint.b);
    }
}
