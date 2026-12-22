package com.elfmcys.ysm.client.renderer.effects.gl;

import com.elfmcys.ysm.client.GlOwner;
import com.elfmcys.ysm.client.GlOwner.Kind;
import com.elfmcys.ysm.client.renderer.trace.RenderTrace;
import com.elfmcys.ysm.format.schema.model.effects.EffectPlan.Pass;
import com.elfmcys.ysm.model.storage.ShaderSourceStore;
import com.elfmcys.ysm.model.storage.ShaderSourceStore.Source;
import com.elfmcys.ysm.natives.NativeShaderValidator.Sources;
import com.elfmcys.ysm.natives.NativeShaderValidator;
import com.elfmcys.ysm.natives.NativeShaderValidator.Program;
import com.elfmcys.ysm.natives.NativeShaderValidator.Stage;
import com.elfmcys.ysm.natives.NativeShaderValidator.Variant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.regex.Pattern;
import org.jetbrains.annotations.Nullable;

/**
 * One render-thread owner across world calls, reloads and context changes. Call only on an eligible desktop context,
 * except that contextDestroyed() and releases of revoked references require no old context.
 *
 * <p>
 * A FULL candidate keeps its references through publication until target retirement. Separate frame pins defer deletion
 * across reloads. Neither drawing nor skipping a view changes the set of programs being prepared.
 *
 * <p>
 * Seam: [device programs](docs/architecture/rendering/overview.md#特效设备服务).
 */
public final class ShaderProgramManager implements AutoCloseable {
    private static final int MAX_LINKS = 4;

    public enum Status {
        PENDING, READY, FAILED, REVOKED
    }

    /** Borrowed only for the lifetime of a current pin. Zero block size means no binding required. */
    public static final class Linked {
        private final GlOwner owner;
        public final int id;
        public final int frameBytes;
        public final int parameterBytes;
        private final int sampledUnits;
        private final boolean samplesBase;
        public final int temp2Unit;
        private final int[] locations;

        Linked(GlOwner owner, int id, int frameBytes, int parameterBytes, int sampledUnits, boolean samplesBase,
            int temp2Unit, int[] locations) {
            this.owner = owner;
            this.id = id;
            this.frameBytes = frameBytes;
            this.parameterBytes = parameterBytes;
            this.sampledUnits = sampledUnits;
            this.samplesBase = samplesBase;
            this.temp2Unit = temp2Unit;
            this.locations = locations;
        }

        /** A replacement base texture is irrelevant if the linker removed that sampler. */
        public boolean samples(int unit) {
            return (sampledUnits & (1 << unit)) != 0;
        }

        /** Index in the validated program's standalone uniform list. */
        public int location(int index) {
            return locations[index];
        }
    }

    private static final class Failure {
        private static final Pattern SOURCE = Pattern.compile("(?m)^\\s*(?:ERROR:\\s*)?([12])[:(]([1-9]\\d*)[():]");
        private final Stage stage;
        private final String detail;
        private final boolean deterministic;

        Failure(Stage stage, String detail) {
            this(stage, detail, false);
        }

        Failure(Stage stage, String detail, boolean deterministic) {
            this.deterministic = deterministic;
            this.stage = stage;
            this.detail = detail;
        }

        String describe(String key, @Nullable Pass pass) {
            var log = new StringBuilder(key).append(' ').append(stage);
            if (pass != null) {
                log.append(' ').append(pass.effect()).append(' ').append(pass.role());
                if (pass.role() == Variant.TEMP)
                    log.append(pass.visibleTemps() + 1);
            }
            var match = SOURCE.matcher(detail);
            while (pass != null && match.find()) {
                int id = match.group(1).charAt(0) - '0';
                String path = id == 1 ? pass.vertexPath() : pass.fragmentPath();
                if (path != null && (stage == Stage.PROGRAM || stage.ordinal() == id)) {
                    return log.append(' ').append(path).append(':').append(match.group(2)).append(' ').append(detail)
                        .toString();
                }
            }
            if (pass != null) {
                if (stage != Stage.FRAGMENT && pass.vertexPath() != null)
                    log.append(' ').append(pass.vertexPath());
                if (stage != Stage.VERTEX)
                    log.append(' ').append(pass.fragmentPath());
            }
            return log.append(' ').append(detail).toString();
        }
    }

    public final class Reference implements AutoCloseable {
        private final Slot slot;
        private @Nullable Region region;
        private Runnable settled;
        private boolean closed;

        private Reference(Slot slot, @Nullable Source source, Runnable settled) {
            this.slot = slot;
            this.settled = settled;
            if (source != null) {
                // Dispatch freezes the source list. A later user may maintain an existing right, never add one.
                region = !slot.queued || queue.awaitingDispatch(slot)
                    ? slot.regions.computeIfAbsent(source, Region::new) : slot.regions.get(source);
                if (region != null)
                    region.users++;
            }
            slot.users.add(this);
            if (slot.failure != null || slot.linked != null)
                complete();
        }

        private void complete() {
            region = null;
            var notify = settled;
            settled = null;
            notify.run();
        }

        /** A full queue delays work without revoking the reference or its source. */
        public boolean enqueue() {
            if (slot.queued)
                return true;
            if (!queue.offer(slot))
                return false;
            pending.add(slot);
            slot.queued = true;
            return true;
        }

        public EffectPreparation.TraceUse traceDemand(long source, int position) {
            long job = status() == Status.PENDING ? slot.demandJob() : slot.traceJob();
            RenderTrace.event("Demand", source, slot.traceId(), job, 0, slot.variant.ordinal(), position);
            return new EffectPreparation.TraceUse(source, position);
        }

        public Status status() {
            if (closed || slot.retired)
                return Status.REVOKED;
            if (slot.failure != null)
                return Status.FAILED;
            return slot.linked == null ? Status.PENDING : Status.READY;
        }

        /** Cold diagnostics resolve numeric source IDs through this declaration. */
        public String failure(@Nullable Pass pass) {
            if (status() != Status.FAILED)
                throw new IllegalStateException("No link failure");
            return slot.failure.describe(slot.key.identity, pass);
        }

        /** Several fullscreen programs also use unit zero, but never for a skin. */
        public boolean samplesBase() {
            return status() == Status.READY && slot.linked.samplesBase;
        }

        /** @return an independent frame use, or null if unavailable */
        public @Nullable Pin pin(@Nullable EffectPreparation.TraceUse trace) {
            return status() == Status.READY ? new Pin(slot, trace) : null;
        }

        @Override
        public void close() {
            if (closed)
                return;
            closed = true;
            settled = null;
            if (slot.retired)
                return;
            if (region != null && --region.users == 0) {
                region.withdrawn = true;
                slot.regions.remove(region.source);
            }
            slot.users.remove(this);
            if (slot.users.isEmpty())
                releaseUnused(slot);
        }
    }

    public final class Pin implements AutoCloseable {
        private final Slot slot;
        private final EffectPreparation.TraceUse trace;
        private boolean closed;

        private Pin(Slot slot, EffectPreparation.TraceUse trace) {
            this.trace = trace;
            this.slot = slot;
            slot.pins++;
        }

        public long traceId() {
            return slot.traceId();
        }

        public long traceSource() {
            return trace == null ? 0 : trace.source();
        }

        public int traceVariant() {
            return slot.variant.ordinal();
        }

        public void traceDraw() {
            if (trace != null)
                trace.draw(traceId(), slot.traceJob(), traceVariant());
        }

        public void traceSelect() {
            if (RenderTrace.enabled() && trace != null)
                trace.select(traceId(), slot.traceJob(), traceVariant());
        }

        /** @return null after release or device revocation, including reload between stages */
        public @Nullable Linked linked() {
            return closed || slot.retired ? null : slot.linked;
        }

        @Override
        public void close() {
            if (closed)
                return;
            closed = true;
            if (--slot.pins == 0)
                releaseUnused(slot);
        }
    }

    private static final class Region {
        final Source source;
        int users;
        volatile boolean withdrawn;
        ShaderSourceStore.Entry missed;

        Region(Source source) {
            this.source = source;
        }
    }

    /** Only the regions present at dispatch can be read. Sharing later never confers a write right. */
    private static final class SourceJob extends EffectPreparation.Job {
        final Variant variant;
        final ShaderSourceStore store;
        final Region[] regions;
        Program program;
        Sources stages;
        boolean fromBake;
        Failure failure;

        SourceJob(Variant variant, ShaderSourceStore store, Program program, Region[] regions) {
            this.variant = variant;
            this.store = store;
            this.program = program;
            this.regions = regions;
        }

        @Override
        void prepare() {
            try {
                if (program == null && !cancelled())
                    program = NativeShaderValidator.builtin(variant);
                for (var region : regions) {
                    if (cancelled())
                        return;
                    if (region.withdrawn)
                        continue;
                    var entry = store.entry(region.source, program);
                    if (region.withdrawn)
                        continue;
                    stages = entry.read();
                    if (stages != null) {
                        fromBake = true;
                        break;
                    }
                    region.missed = entry;
                }
                if (stages == null && !cancelled())
                    stages = program.assembleVariant();
                if (stages != null)
                    shrink(program.vertexBytes + (long)program.fragmentBytes
                        + Math.max(program.vertexBytes, program.fragmentBytes));
            } catch (RuntimeException invalid) {
                failure =
                    new Failure(Stage.PROGRAM, invalid.toString(), invalid instanceof NativeShaderValidator.Rejected);
            }
        }

        @Override
        void dispose() {
            stages = null;
        }
    }

    // The admitted digest includes the template and output interface. Only author programs have a default role.
    public record Key(String identity, boolean required) {
        public static Key of(boolean required, @Nullable Pass pass, Variant variant) {
            return pass == null ? new Key(variant.name(), false)
                : new Key(pass.prepared().program(variant).digest, required);
        }
    }

    private final class Slot extends EffectPreparation.Request<SourceJob> {
        final Key key;
        final Variant variant;
        final boolean builtin;
        final LinkedHashSet<Reference> users = new LinkedHashSet<>();
        final LinkedHashMap<Source, Region> regions = new LinkedHashMap<>();
        Program program;
        GlProgramLink link;
        Linked linked;
        Failure failure;
        int pins;
        long polled = -1;
        boolean retired;
        boolean queued;

        Slot(Key key, Variant variant, @Nullable Pass pass) {
            this.key = key;
            this.variant = variant;
            builtin = pass == null;
            program = builtin ? null : pass.prepared().program(variant);
        }

        @Override
        long peakBytes() {
            return program == null ? NativeShaderValidator.BUILTIN_PREPARATION_BYTES : program.preparationBytes();
        }

        @Override
        SourceJob createJob() {
            return new SourceJob(variant, store, program, regions.values().toArray(Region[]::new));
        }

        void disposeProgram() {
            if (linked != null) {
                linked.owner.retire(Kind.PROGRAM, linked.id);
                linked = null;
            }
        }

        void complete() {
            program = null;
            if (failure != null && RenderTrace.enabled())
                event("Deferred", 7);
            users.forEach(Reference::complete);
        }
    }

    private final @Nullable ShaderSourceStore store;
    private final EffectPreparation queue;
    private final HashMap<Key, Slot> slots = new HashMap<>();
    private final LinkedHashSet<Slot> pending = new LinkedHashSet<>();
    private final LinkedHashSet<Slot> received = new LinkedHashSet<>();
    private final LinkedHashSet<Slot> ready = new LinkedHashSet<>();
    private final LinkedHashSet<Slot> polling = new LinkedHashSet<>();
    private final LinkedHashSet<Slot> completed = new LinkedHashSet<>();
    private Boolean parallel;
    private boolean launchNext;
    private boolean closed;

    public ShaderProgramManager(@Nullable ShaderSourceStore store, EffectPreparation queue) {
        this.store = store;
        this.queue = queue;
    }

    /**
     * Retain independently of admission. The completion signal can run inline and must not reenter the manager. A null
     * source grants no persistent rights for an author program.
     */
    public Reference retain(@Nullable Source source, Key key, @Nullable Pass pass, Variant output, Runnable settled) {
        if (closed)
            throw new IllegalStateException("Shader manager closed");
        Slot slot = slots.get(key);
        if (slot == null) {
            slot = new Slot(key, output, pass);
            slots.put(key, slot);
        } else if (RenderTrace.enabled()) {
            slot.event("Shared", output.ordinal());
        }
        return new Reference(slot, store == null ? null : pass == null ? store.builtin() : source, settled);
    }

    /** Consume only jobs still owned by a live slot. */
    public void harvest() {
        var iterator = pending.iterator();
        while (iterator.hasNext()) {
            var slot = iterator.next();
            var job = slot.job;
            if (job == null || !job.complete)
                continue;
            iterator.remove();
            if (RenderTrace.enabled())
                slot.harvestTrace(job.stages == null ? 1 : job.fromBake ? 2 : 3);
            if (job.stages == null) {
                slot.failure = job.failure != null ? job.failure : new Failure(Stage.PROGRAM, "Missing shader stages");
                slot.withdraw(queue);
                slot.regions.clear();
                slot.complete();
            } else {
                slot.program = job.program;
                received.add(slot);
            }
        }
    }

    public void accept() {
        for (var slot : received) {
            for (var region : slot.job.regions)
                if (!region.withdrawn && region.missed != null)
                    region.missed.write(slot.job.stages);
            slot.regions.clear();
            ready.add(slot);
        }
        received.clear();
    }

    public boolean hasPending() {
        return !ready.isEmpty() || !polling.isEmpty() || !completed.isEmpty();
    }

    /** The driver window counts live links, never regional reads. Rotate submissions against completed links. */
    public void advance() {
        if (parallel == null)
            parallel = GlProgramLink.parallelSupported();
        var budget = queue.budget;
        while (budget.available()) {
            boolean launch = !ready.isEmpty() && budget.canStart(parallel)
                && polling.size() + completed.size() < (parallel ? MAX_LINKS : 1);
            Slot poll = polling.isEmpty() ? null : polling.iterator().next();
            boolean canPoll = poll != null && poll.polled != budget.frame();
            if (launch && (launchNext || !canPoll && completed.isEmpty())) {
                launchNext = false;
                var slot = ready.iterator().next();
                ready.remove(slot);
                budget.starting(parallel);
                slot.link = new GlProgramLink();
                long start = System.nanoTime();
                try (var span = RenderTrace.enabled() ? slot.span("DriverStart", parallel ? 1 : 0) : null) {
                    slot.link.start(slot.job.stages);
                    (parallel ? polling : completed).add(slot);
                } catch (RuntimeException failure) {
                    slot.failure = new Failure(Stage.PROGRAM, failure.toString());
                    slot.link.close();
                    slot.link = null;
                } finally {
                    budget.charge(start);
                    slot.withdraw(queue);
                }
                if (slot.failure != null)
                    slot.complete();
            } else if (!completed.isEmpty()) {
                launchNext = true;
                var slot = completed.iterator().next();
                completed.remove(slot);
                long start = System.nanoTime();
                try (var span = RenderTrace.enabled() ? slot.span("DriverFinish", slot.variant.ordinal()) : null) {
                    slot.linked = slot.link.finish(slot.program);
                } catch (GlProgramLink.Rejected rejected) {
                    slot.failure = new Failure(rejected.stage, rejected.getMessage(), true);
                } catch (RuntimeException failure) {
                    slot.failure = new Failure(Stage.PROGRAM, failure.toString());
                } finally {
                    budget.charge(start);
                    slot.link.close();
                    slot.link = null;
                }
                slot.complete();
            } else if (canPoll) {
                launchNext = true;
                polling.remove(poll);
                poll.polled = budget.frame();
                long start = System.nanoTime();
                try (var span = RenderTrace.enabled() ? poll.span("DriverPoll", -1) : null) {
                    boolean done = poll.link.complete();
                    if (span != null)
                        span.work(0, poll.traceId(), poll.traceJob(), 0, done ? 1 : 0);
                    (done ? completed : polling).add(poll);
                } catch (RuntimeException failure) {
                    poll.failure = new Failure(Stage.PROGRAM, failure.toString());
                    poll.link.close();
                    poll.link = null;
                } finally {
                    budget.charge(start);
                }
                if (poll.failure != null)
                    poll.complete();
            } else {
                if (RenderTrace.enabled() && !ready.isEmpty())
                    ready.iterator().next().event("Deferred", budget.canStart(parallel) ? 4 : 3);
                return;
            }
        }
        if (RenderTrace.enabled() && hasPending())
            (!completed.isEmpty() ? completed : !ready.isEmpty() ? ready : polling).iterator().next().event("Deferred",
                5);
    }

    private void releaseUnused(Slot slot) {
        if (slot.pins != 0)
            return;
        if (slot.retired) {
            slot.disposeProgram();
        } else if (slot.users.isEmpty()) {
            if (slot.builtin && (slot.linked != null || slot.failure != null && slot.failure.deterministic)) {
                slot.endJob();
                return;
            }
            slots.remove(slot.key);
            retire(slot);
        }
    }

    private void retire(Slot slot) {
        if (RenderTrace.enabled())
            slot.event("Retire", slot.variant.ordinal());
        slot.retired = true;
        slot.users.clear();
        for (var region : slot.regions.values())
            region.withdrawn = true;
        slot.regions.clear();
        pending.remove(slot);
        received.remove(slot);
        ready.remove(slot);
        polling.remove(slot);
        completed.remove(slot);
        slot.withdraw(queue);
        if (slot.link != null)
            slot.link.close();
        if (slot.pins == 0)
            slot.disposeProgram();
        slot.program = null;
    }

    /** Revoke old users immediately. The last frame pin deletes an already handed-off name. */
    public void reload() {
        slots.values().forEach(this::retire);
        slots.clear();
    }

    /** A context switch invalidates the compiler probe even if the previous context is still alive. */
    public void contextDestroyed() {
        parallel = null;
        reload();
    }

    @Override
    public void close() {
        closed = true;
        reload();
    }
}
