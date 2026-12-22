package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.renderer.effects.EffectTargets.Output;
import com.elfmcys.ysm.client.renderer.effects.gl.EffectPreparation.TraceUse;
import com.elfmcys.ysm.client.renderer.effects.gl.GlCapabilityProbe;
import com.elfmcys.ysm.client.renderer.effects.gl.GlEffectTextures;
import com.elfmcys.ysm.client.renderer.effects.gl.ShaderProgramManager;
import com.elfmcys.ysm.client.renderer.effects.gl.ShaderProgramManager.Key;
import com.elfmcys.ysm.client.renderer.effects.gl.ShaderProgramManager.Reference;
import com.elfmcys.ysm.client.renderer.effects.gl.ShaderProgramManager.Pin;
import com.elfmcys.ysm.client.renderer.trace.RenderTrace;
import com.elfmcys.ysm.format.schema.model.effects.EffectPlan;
import com.elfmcys.ysm.format.schema.model.effects.EffectPlan.Pass;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.resource.client.ModelTextureLimit;
import com.elfmcys.ysm.model.resource.client.render.EffectImages;
import com.elfmcys.ysm.model.resource.client.render.EffectImages.Binding;
import com.elfmcys.ysm.model.storage.ShaderSourceStore;
import com.elfmcys.ysm.natives.NativeShaderValidator.Variant;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectColorSpace;
import com.elfmcys.ysm.util.Closeable;
import com.elfmcys.ysm.util.ResourceTransaction;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jetbrains.annotations.Nullable;

/**
 * One FULL candidate's static dependencies, transferred intact to its target. Build off-thread, then use only on the
 * render thread except for cancellation. The device can retain this object, so never link back to a target.
 *
 * <p>
 * Seam: [device ownership](docs/architecture/rendering/overview.md#特效设备服务).
 */
public final class EffectResources implements Closeable {
    private final Hash256 containerId;
    private final boolean required;
    private final int modelEdge;
    private ShaderSourceStore.Source source;
    private final List<Dependency> dependencies = new ArrayList<>();
    private final EnumMap<Variant, Program> builtins = new EnumMap<>(Variant.class);
    private final Item[] declarations;
    private final Item emission;
    private final Item camera;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile EffectsDevice owner;
    private Runnable continuation;
    private int cursor;
    private int remaining;
    private Object completedGeneration;
    private boolean enabled;
    private long traceSession;
    private long traceTarget;

    private interface Dependency {
        void retain(EffectsDevice device);

        boolean enqueue();

        void release();
    }

    private final class Program implements Dependency {
        final Key key;
        final Pass pass;
        final Variant variant;
        final int declaration;
        final int position;
        Program alias;
        Reference reference;
        TraceUse trace;
        long session;

        Program(@Nullable HashMap<Key, Program> shared, @Nullable Pass pass, Variant variant, int declaration,
            int position) {
            key = Key.of(required, pass, variant);
            this.pass = pass;
            this.variant = variant;
            this.declaration = declaration;
            this.position = position;
            var first = shared == null ? null : shared.putIfAbsent(key, this);
            if (first == null)
                dependencies.add(this);
            else {
                // One physical result, but each declaration keeps its own diagnostics and first-use events.
                alias = first.alias;
                first.alias = this;
            }
        }

        private boolean supported(GlCapabilityProbe caps) {
            return switch (variant) {
                case DIRECT_DUAL, FRESNEL_DUAL, FRESNEL_SHELL_DUAL, NOISE_DUAL, STAR_DUAL -> caps.outputs() >= 2;
                case WBOIT_3ATT -> caps.opacityBlend() && caps.outputs() >= 3;
                case WBOIT_2ATT, WBOIT_RESOLVE -> caps.opacityBlend();
                case PLAYER_MASK, CONTOUR_SOURCE, CONTOUR_COMPOSITE -> caps.integerMask();
                case TEMP, COMPOSITE ->
                    pass.prepared().program(variant).requiredTextureUnits <= caps.screenTextureUnits();
                default -> true;
            };
        }

        public void retain(EffectsDevice device) {
            if (!supported(device.capabilities)) {
                settled();
                return;
            }
            reference = device.programs.retain(source, key, pass, variant, EffectResources.this::settled);
            for (Program use = this; use != null; use = use.alias) {
                use.reference = reference;
                if (RenderTrace.enabled())
                    use.trace();
            }
        }

        public boolean enqueue() {
            return reference == null || reference.enqueue();
        }

        void reportFailure() {
            if (reference != null && reference.status() == ShaderProgramManager.Status.FAILED)
                for (Program use = this; use != null; use = use.alias)
                    YesSteveModel.LOGGER.error("Effect shader rejected for {}: {}", containerId,
                        reference.failure(use.pass));
        }

        void trace() {
            if (session != RenderTrace.session()) {
                session = RenderTrace.session();
                long id = RenderTrace.id();
                RenderTrace.event("Declaration", id, targetId(), 0, 0, declaration, position);
                trace = reference.traceDemand(id, position);
            }
        }

        boolean available() {
            return reference != null && reference.status() == ShaderProgramManager.Status.READY;
        }

        Pin pin(ResourceTransaction uses) {
            if (RenderTrace.enabled())
                trace();
            return uses.own(reference.pin(trace));
        }

        public void release() {
            if (reference != null)
                reference.close();
            for (Program use = this; use != null; use = use.alias) {
                use.reference = null;
                use.trace = null;
                use.session = 0;
            }
        }
    }

    private record ImageKey(GlEffectTextures.Key key, EffectColorSpace space) {
    }

    private final class Image implements Dependency, Runnable {
        final GlEffectTextures.Key key;
        final Binding binding;
        GlEffectTextures.Representation representation;
        TraceUse trace;
        long session;

        Image(ImageKey key, Binding binding) {
            this.key = key.key;
            this.binding = binding;
            dependencies.add(this);
        }

        public void run() {
            settled();
        }

        public void retain(EffectsDevice device) {
            representation = device.textures.retain(key, binding, this);
            if (RenderTrace.enabled())
                trace();
        }

        public boolean enqueue() {
            return representation.enqueue();
        }

        void trace() {
            if (session != RenderTrace.session()) {
                session = RenderTrace.session();
                trace = new TraceUse(targetId(), 0);
                representation.traceDemand(targetId(), -1 - binding.slot());
            }
        }

        public void release() {
            if (representation != null)
                representation.release(this);
            representation = null;
            trace = null;
            session = 0;
        }
    }

    private Program builtin(Variant variant) {
        return builtins.computeIfAbsent(variant, v -> new Program(null, null, v, -1, 0));
    }

    public EffectResources(EffectPlan plan, EffectImages images, Hash256 containerId, boolean required, boolean player,
        @Nullable ShaderSourceStore.Source source, int modelEdge) {
        this.containerId = containerId;
        this.required = required;
        this.modelEdge = modelEdge;
        this.source = source;
        var shared = new HashMap<ImageKey, Image>();
        var programs = new HashMap<Key, Program>();
        var emissive = images.emissive();
        emission =
            new Item(containerId, shared, programs, emissive == null ? List.of() : List.of(emissive), List.of(), -1);
        builtin(emissive == null ? Variant.BLOOM_BASE : Variant.BLOOM_EMISSIVE);
        builtin(Variant.BLOOM_FIRST);
        builtin(Variant.BLOOM_DOWN);
        builtin(Variant.BLOOM_UP);
        builtin(Variant.BLOOM_RESOLVE);
        camera = new Item(containerId, shared, programs, List.of(), List.of(), -1);
        if (player)
            builtin(Variant.UBER);
        declarations = new Item[plan.entries().size()];
        for (int i = 0; i < declarations.length; i++) {
            var entry = plan.entries().get(i);
            var definition = entry.definition();
            declarations[i] = new Item(containerId, shared, programs, images.bindings(i), entry.passes(), i);
            var preset = entry.preset();
            if (preset != null) {
                if (preset.contour() != null) {
                    builtin(Variant.CONTOUR_SOURCE);
                    builtin(Variant.CONTOUR_COMPOSITE);
                }
                if (preset.usesSkin() || preset.star() != null)
                    preparePreset(PresetProgram.primary(preset), preset.bloomReachable());
                if (preset.usesShell())
                    preparePreset(PresetProgram.SHELL, preset.bloomReachable());
            } else if (definition.hasDistortion())
                builtin(Variant.DISTORTION);
            if (definition.hasScreen() && definition.screen().usesPlayerMask())
                builtin(Variant.PLAYER_MASK);
        }
    }

    private void preparePreset(PresetProgram program, boolean bloom) {
        builtin(program.direct);
        if (bloom && program.dual != null)
            builtin(program.dual);
    }

    final class Item {
        private final EnumMap<Variant, Program> outputs = new EnumMap<>(Variant.class);
        private final Image[] textures;
        private final Program[] screen;
        final Output[] temporaries;
        private long eligibleSession;

        Item(Hash256 container, HashMap<ImageKey, Image> shared, HashMap<Key, Program> programs, List<Binding> bindings,
            List<Pass> passes, int declaration) {
            textures = new Image[bindings.size()];
            for (int i = 0; i < bindings.size(); i++) {
                var binding = bindings.get(i);
                var key = new GlEffectTextures.Key(container, required, binding.image().content);
                textures[i] = shared.computeIfAbsent(new ImageKey(key, binding.space()), k -> new Image(k, binding));
            }
            boolean local = !passes.isEmpty() && passes.get(passes.size() - 1).role() == Variant.COMPOSITE;
            screen = new Program[local ? passes.size() : 0];
            temporaries = new Output[Math.max(0, screen.length - 1)];
            Output previous = null;
            for (int i = 0; i < passes.size(); i++) {
                var pass = passes.get(i);
                if (local) {
                    screen[i] = new Program(programs, pass, pass.role(), declaration, i);
                    if (i < temporaries.length)
                        temporaries[i] = previous = Output.temporary(pass.resolution(), previous);
                } else {
                    for (var program : pass.prepared().programs()) {
                        outputs.put(program.variant, new Program(programs, pass, program.variant, declaration, 0));
                        if (program.variant == Variant.WBOIT_2ATT)
                            builtin(Variant.WBOIT_RESOLVE);
                    }
                }
            }
        }

        private Program get(Variant variant) {
            return outputs.getOrDefault(variant, builtins.get(variant));
        }

        boolean available(Variant primary, boolean noBase, Variant[] auxiliary, @Nullable Variant companion) {
            if (screen.length > 0) {
                for (var program : screen)
                    if (!program.available())
                        return false;
            } else {
                var program = get(primary);
                if (program == null || !program.available() || noBase && program.reference.samplesBase())
                    return false;
            }
            if (companion != null && !builtins.get(companion).available())
                return false;
            for (var variant : auxiliary)
                if (!builtins.get(variant).available())
                    return false;
            for (var image : textures)
                if (!image.representation.ready())
                    return false;
            return true;
        }

        void traceEligible(Variant primary) {
            if (eligibleSession != RenderTrace.session()) {
                eligibleSession = RenderTrace.session();
                RenderTrace.event("Eligible", targetId(), 0, 0, 0, primary.ordinal());
            }
        }

        Pin program(ResourceTransaction uses, Variant variant) {
            return get(variant).pin(uses);
        }

        Pin program(ResourceTransaction uses, int position) {
            return screen[position].pin(uses);
        }

        GlEffectTextures.Pin image(ResourceTransaction uses, int index) {
            var image = textures[index];
            var pin = uses.own(image.representation.pin());
            if (RenderTrace.enabled()) {
                image.trace();
                pin.trace(image.trace);
            }
            return pin;
        }
    }

    boolean usable() {
        // Stage entry has already aligned the device with the active context.
        return enabled && complete() && !closed.get() && ModelTextureLimit.allows(modelEdge);
    }

    Item item(int declaration, Variant primary) {
        return declaration >= 0 ? declarations[declaration] : primary == Variant.UBER ? camera : emission;
    }

    public void start(Runnable ready) {
        var device = EffectsDevice.current();
        owner = device;
        if (closed.get())
            return;
        continuation = ready;
        device.register(this);
    }

    void begin() {
        cursor = 0;
        completedGeneration = null;
        enabled = owner.capabilities.available() && ModelTextureLimit.allows(modelEdge);
        remaining = enabled ? dependencies.size() : 0;
        if (RenderTrace.enabled())
            RenderTrace.event("FullRequest", targetId(), 0, 0, 0, required ? 1 : 0);
        if (remaining == 0) {
            owner.completed(this);
            return;
        }
        // A later target may be the sole owner before its very first turn in the work queue.
        for (var dependency : dependencies)
            dependency.retain(owner);
        if (remaining != 0)
            owner.pending.add(this);
    }

    boolean step() {
        boolean cancelled = closed.get();
        if (!cancelled && !dependencies.get(cursor).enqueue())
            return false;
        owner.pending.remove(this);
        if (!cancelled && ++cursor < dependencies.size())
            owner.pending.add(this);
        return true;
    }

    private void settled() {
        if (--remaining == 0)
            owner.completed(this);
    }

    void finish() {
        completedGeneration = EffectsDevice.generation();
        if (closed.get())
            return;
        if (RenderTrace.enabled())
            RenderTrace.event("Prepared", targetId(), 0, 0, 0, 0);
        for (var dependency : dependencies)
            if (dependency instanceof Program program)
                program.reportFailure();
        var callback = continuation;
        continuation = null;
        if (callback != null)
            callback.run();
    }

    boolean complete() {
        return completedGeneration != null;
    }

    /** Compare again after host callbacks, even when a new generation has already finished rebuilding. */
    public @Nullable Object publicationGeneration() {
        return completedGeneration != null && eligible() && owner.currentGeneration(completedGeneration)
            ? completedGeneration : null;
    }

    public boolean eligible() {
        return !closed.get() && ModelTextureLimit.allows(modelEdge);
    }

    public boolean whenReady(Runnable callback) {
        if (!eligible())
            return false;
        if (publicationGeneration() != null)
            callback.run();
        else
            continuation = callback;
        return true;
    }

    public void published() {
        // The original region authorizes this load. A later generation can rebuild from independent inputs.
        source = null;
        if (RenderTrace.enabled())
            RenderTrace.event("Published", targetId(), 0, 0, 0, 0);
    }

    private long targetId() {
        if (traceSession != RenderTrace.session()) {
            traceSession = RenderTrace.session();
            traceTarget = RenderTrace.id();
        }
        return traceTarget;
    }

    void reset(boolean terminal) {
        completedGeneration = null;
        if (terminal) {
            closed.set(true);
            continuation = null;
        }
        if (RenderTrace.enabled())
            RenderTrace.event("Withdraw", targetId(), 0, 0, 0, 0);
        if (enabled)
            for (var dependency : dependencies)
                dependency.release();
        enabled = false;
        cursor = 0;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            var device = owner;
            if (device != null)
                device.release(this);
        }
    }
}
