package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.client.renderer.trace.RenderTrace;
import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.client.entity.EffectPresentation;
import com.elfmcys.ysm.client.entity.EffectSettings;
import com.elfmcys.ysm.client.entity.EffectSettings.Feature;
import com.elfmcys.ysm.client.entity.EffectSnapshot;
import com.elfmcys.ysm.client.entity.EffectSnapshot.Instance;
import com.elfmcys.ysm.client.entity.WorldEntityUpdates;
import com.elfmcys.ysm.client.entity.WorldEntityUpdates.EffectObservation;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Body;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Draw;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Local;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Source;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Surface;
import com.elfmcys.ysm.geckolib3.geo.animated.GeoModelState;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.render.EffectParameterPlan;
import com.elfmcys.ysm.natives.render.NativeEffectExtractor;
import com.elfmcys.ysm.natives.render.NativeEffectExtractor.BodyMaterial;
import com.elfmcys.ysm.natives.render.NativeEffectExtractor.CullMode;
import com.elfmcys.ysm.natives.render.NativeEffectExtractor.MaskMaterial;
import com.elfmcys.ysm.natives.render.NativeRenderer;
import com.elfmcys.ysm.natives.render.NativeModelState;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectBlend;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectCullMode;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectRoute;
import com.elfmcys.ysm.util.Closeable;
import com.mojang.blaze3d.vertex.PoseStack;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix3f;
import org.joml.Matrix4f;

import static com.elfmcys.ysm.util.CleanupFailures.attemptCleanup;
import static com.elfmcys.ysm.util.CleanupFailures.throwCleanupFailure;

/**
 * One render-thread world call. Only the qualification checks retain an entity owner. The renderer receives values and
 * pinned resources. No data is recovered by scanning entities at either render stage.
 *
 * <p>
 * Seam: [world submissions](docs/architecture/integration/overview.md#世界特效交接).
 */
public final class EffectsFrame implements Closeable {
    // FIFO on the render thread. Only reset storage returns here, never the result of a previous extraction.
    private static final ArrayDeque<NativeEffectExtractor> idle = new ArrayDeque<>();
    private static int unused;
    private final EffectView view;
    private final boolean firstPerson;
    private FrameReferences<EffectsDevice.StageB> references;
    private final List<NativeEffectExtractor> slices = new ArrayList<>();
    private final List<Candidate> candidates = new ArrayList<>();
    private Qualification player;
    private ModelRenderTarget playerTarget;
    private Local local;
    private boolean needsMask;
    private EffectsFrameInputs inputs;

    EffectsFrame(EffectView view, boolean firstPerson) {
        this.view = view;
        this.firstPerson = firstPerson;
    }

    private record Qualification(WorldEntityUpdates world, Object binding, EffectSettings settings, boolean local,
        EffectPresentation presentation) {
        Qualification(WorldEntityUpdates world, Object binding, EffectSettings settings, boolean local) {
            this(world, binding, settings, local, world.presentation());
        }

        boolean valid(EffectSettings current) {
            return presentation.retainsSubject(settings, current) && world.canConsumeEffects(binding, local);
        }
    }

    private boolean retain(ModelRenderTarget model, ResourceLease lease) {
        if (references == null)
            references = new FrameReferences<>();
        return references.retain(model, () -> lease.retainForFrame(model));
    }

    private Source source(AnimatableEntity<?> owner, EffectObservation result, ModelRenderTarget model) {
        var entity = owner.getEntity();
        double partial = view.partialTick();
        return new Source(model.effectResources(), result.sample().time(),
            Mth.lerp(partial, entity.xOld, entity.getX()), Mth.lerp(partial, entity.yOld, entity.getY()),
            Mth.lerp(partial, entity.zOld, entity.getZ()), result.local(), owner.world.presentation(),
            result.settings());
    }

    /** Called on successful handback, including the final drain when a first-person player never drew a body. */
    public void local(AnimatableEntity<?> owner, EffectObservation result, ModelRenderTarget model, ResourceLease lease,
        EffectSettings settings) {
        if (player != null && player.binding == result.binding() && player.presentation.valid())
            return;
        try (var row = RenderTrace.begin("Handback", false)) {
            var snapshot = result.sample();
            var screens = new ArrayList<EffectSnapshot.Instance>();
            boolean mask = false;
            for (var instance : snapshot.instances()) {
                var definition = model.effects().entries().get(instance.index()).definition();
                if (definition.hasScreen()) {
                    screens.add(instance);
                    mask |= definition.screen().usesPlayerMask();
                }
            }
            var camera = settings.retains(result.settings(), Feature.UBER) ? snapshot.camera() : null;
            if (screens.isEmpty() && camera == null || !retain(model, lease))
                return;
            local = new Local(source(owner, result, model), List.copyOf(screens), camera);
            player = new Qualification(owner.world, result.binding(), result.settings(), true);
            playerTarget = model;
            needsMask = mask;
        } catch (RuntimeException failure) {
            YesSteveModel.LOGGER.error("Failed to collect local model effects", failure);
        }
    }

    public static final class Candidate {
        private final Qualification qualification;
        private final @Nullable Body body;
        private boolean confirmed;

        private Candidate(Qualification qualification, @Nullable Body body) {
            this.qualification = qualification;
            this.body = body;
        }

        /** Only after the entire host callback returned successfully. */
        public void confirm() {
            confirmed = qualification.valid(EffectSettings.current());
        }
    }

    /** Retain capacity only while used by successive outer frames. No idle storage survives shutdown. */
    static void trim(boolean all) {
        int count = all ? idle.size() : unused;
        unused = idle.size() - count;
        Throwable failure = null;
        while (count-- > 0)
            failure = attemptCleanup(failure, idle.removeFirst()::close);
        throwCleanupFailure(failure);
    }

    private NativeEffectExtractor slice() {
        var result = idle.pollFirst();
        if (result == null)
            result = new NativeEffectExtractor();
        else if (unused > 0)
            unused--;
        slices.add(result);
        return result;
    }

    static MaskMaterial maskMaterial(BodyMaterial type, boolean shaders) {
        if (type == BodyMaterial.OUTLINE)
            return new MaskMaterial(type, 0, false);
        // Vanilla rejects texels below 0.1. Oculus tests the modulated output strictly above 0.1. The mask
        // fragment uses a strict less-than discard, so the next representable value also rejects equality.
        return shaders ? new MaskMaterial(type, Math.nextUp(.1f), true) : new MaskMaterial(type, .1f, false);
    }

    /** Witness an actual body without a usable mask, including first-person bodies seen by remote shaders. */
    public @Nullable Candidate localBody(WorldEntityUpdates world, Object binding) {
        if (!firstPerson && !needsMask)
            return null;
        var candidate = new Candidate(new Qualification(world, binding, EffectSettings.current(), true), null);
        candidates.add(candidate);
        return candidate;
    }

    /** Capture at native submission to preserve order even if a later layer recursively draws another body. */
    public @Nullable Candidate body(AnimatableEntity<?> owner, EffectObservation result, ModelRenderTarget model,
        ResourceLease lease, GeoModelState state, PoseStack.Pose pose, ResourceLocation texture, boolean visible,
        int argb) {
        try (var row = RenderTrace.begin("Collect", false)) {
            var snapshot = result.sample();
            var settings = EffectSettings.current();
            var admitted = result.settings();
            boolean mask = needsMask && player.binding == result.binding() && settings.retains(admitted, Feature.LOCAL);
            boolean light = settings.retains(admitted, Feature.LIGHT);
            boolean bloom = light && (result.hasEmissive() || snapshot.bloomRgbi() != null);
            if (!mask && !bloom && (snapshot.instances().isEmpty()
                || result.local() && local != null && snapshot.instances().size() == local.screens().size()))
                return null;
            var root = view.invView().mul(pose.pose(), new Matrix4f());
            var normal = root.normal(new Matrix3f());
            boolean transform = root.isFinite() && normal.isFinite();
            if (!transform && !mask || !retain(model, lease))
                return null;
            var base = model.baseTexture(texture);
            var nativeState = state.getNativeState();
            var draws = new ArrayList<EffectsFrameInputs.Submission>();
            StarPoints.Capture capture = null;
            StarPoints points = null;
            NativeEffectExtractor previous = null;
            Surface surface = null;
            var material = !visible ? BodyMaterial.OUTLINE
                : state.hasTranslucentVertices() ? BodyMaterial.TRANSLUCENT : BodyMaterial.CUTOUT;
            boolean contours = false;
            int last = -1;
            for (var instance : snapshot.instances()) {
                if (!transform)
                    break;
                var entry = model.effects().entries().get(instance.index());
                var definition = entry.definition();
                var preset = entry.preset();
                if (preset != null) {
                    if (!visible || !settings.retains(admitted, entry) || !PresetProgram.visible(preset, instance))
                        continue;
                    if (preset.contour() != null) {
                        contours = true;
                        draws.add(new EffectsFrameInputs.Contour(instance));
                        continue;
                    }
                    if (preset.star() != null) {
                        if (instance.index() != last) {
                            last = instance.index();
                            if (capture == null)
                                capture = new StarPoints.Capture(nativeState, root, argb);
                            points = capture.collect(preset.star());
                        }
                        if (points != null)
                            draws.add(new EffectsFrameInputs.Stars(instance, points));
                        continue;
                    }
                    if (instance.index() != last) {
                        last = instance.index();
                        surface = surface(instance, entry, nativeState, material, light, argb);
                    } else if (surface != null)
                        surface = new Surface(instance, surface.skin(), surface.shell());
                    if (surface != null)
                        draws.add(surface);
                    continue;
                }
                if (instance.index() != last) {
                    last = instance.index();
                    previous = null;
                    if (definition.hasScreen() || !settings.retains(admitted, entry))
                        continue;
                    if (definition.hasDistortion() && definition.distortion().effectScale().orElseThrow() == 0)
                        continue;
                    var geometry = slice();
                    boolean accepted;
                    if (definition.hasGeometry()) {
                        var spec = definition.geometry();
                        boolean weighted = settings.weightedOit()
                            && spec.blend().orElse(EffectBlend.ALPHA) == EffectBlend.WEIGHTED_OIT;
                        boolean bounds =
                            !spec.hasVertex() && (weighted || light && spec.routeUnsafe() != EffectRoute.OVERLAY);
                        accepted = geometry.custom(nativeState, entry.selected(),
                            CullMode.valueOf(spec.cullMode().orElse(EffectCullMode.AUTO).name()), bounds);
                    } else {
                        var cull = definition.distortion().cullMode().orElse(EffectCullMode.AUTO);
                        accepted = geometry.distortion(nativeState, entry.selected(), CullMode.valueOf(cull.name()),
                            snapshot.distortionMultiplier());
                    }
                    previous = accepted && geometry.vertexCount() > 0 ? geometry : null;
                }
                if (previous != null)
                    draws.add(new Draw(instance, previous));
            }
            NativeEffectExtractor emission = null;
            if (transform && bloom && (result.hasEmissive() || base != null)) {
                var geometry = slice();
                if (geometry.bloom(nativeState, snapshot.bloomRgbi()) && geometry.vertexCount() > 0)
                    emission = geometry;
            }
            NativeEffectExtractor groups = null;
            if ((mask || contours) && transform && base != null) {
                var geometry = slice();
                if (geometry.mask(nativeState, NativeRenderer.getMatBuffer(pose), argb,
                    maskMaterial(material, view.shaderPack()), contours))
                    groups = geometry;
            }
            if (draws.isEmpty() && emission == null && !mask)
                return null;
            var body = new Body(source(owner, result, model), root, normal, base, List.copyOf(draws), emission, groups,
                mask && groups == null);
            var candidate =
                new Candidate(new Qualification(owner.world, result.binding(), admitted, result.local()), body);
            candidates.add(candidate);
            return candidate;
        } catch (RuntimeException failure) {
            YesSteveModel.LOGGER.error("Failed to collect model body effects", failure);
            return null;
        }
    }

    private @Nullable Surface surface(Instance instance, EffectParameterPlan.Entry entry, NativeModelState state,
        BodyMaterial material, boolean light, int argb) {
        var preset = entry.preset();
        var mode = CullMode.valueOf(preset.cullMode().name());
        boolean bounds = light && preset.bloomReachable();
        // Only the surviving skin geometry requires a texture. A missing texture cannot stand in for shell material.
        NativeEffectExtractor skin = null, shell = null;
        if (preset.usesSkin()) {
            skin = slice();
            if (!skin.surface(state, entry.selected(), mode, bounds, argb, maskMaterial(material, view.shaderPack())))
                return null;
            if (skin.vertexCount() == 0)
                skin = null;
        }
        if (preset.usesShell()) {
            shell = slice();
            if (!shell.surface(state, entry.shell(), mode, bounds, argb, null))
                return null;
            if (shell.vertexCount() == 0)
                shell = null;
        }
        return skin == null && shell == null ? null : new Surface(instance, skin, shell);
    }

    boolean hasInputs() {
        var settings = EffectSettings.current();
        if (local != null && !player.valid(settings))
            local = null;
        if (local == null && candidates.isEmpty())
            return false;
        var bodies = new ArrayList<Body>();
        boolean firstPersonNoBody = firstPerson;
        boolean missingMask = false;
        for (var candidate : candidates)
            if (candidate.confirmed && candidate.qualification.valid(settings)) {
                var body = candidate.body;
                if (candidate.qualification.local) {
                    firstPersonNoBody = false;
                    missingMask |= body == null || body.mask() == null;
                }
                if (body != null)
                    bodies.add(body);
            }
        if (local != null) {
            var screens = local.screens();
            var camera = local.camera();
            if (!settings.retains(player.settings, Feature.LOCAL))
                screens = List.of();
            else if (needsMask && missingMask) {
                // The body was submitted but its mask could not be captured. A zero mask would assert absence.
                var source = local.source();
                screens =
                    screens.stream().filter(i -> !source.entry(i).definition().screen().usesPlayerMask()).toList();
            }
            if (!settings.retains(player.settings, Feature.UBER))
                camera = null;
            if (screens.isEmpty() && camera == null)
                local = null;
            else if (screens != local.screens() || camera != local.camera())
                local = new Local(local.source(), screens, camera);
        }
        if (bodies.isEmpty() && local == null)
            return false;
        inputs = new EffectsFrameInputs(view, settings, List.copyOf(bodies), local, firstPersonNoBody);
        return true;
    }

    boolean stageA(EffectMainTarget target) {
        var generation = EffectsDevice.generation();
        var plan = EffectsDevice.stageA(inputs, target);
        if (plan == null)
            return false;
        if (local == null) {
            plan.close();
            throw new IllegalStateException("Stage B requires a local submission");
        }
        references.throughHand(playerTarget, generation, plan);
        releaseBodies();
        return true;
    }

    void stageB(EffectMainTarget target) {
        var plan = references.claim(EffectsDevice.generation());
        if (plan != null && player.world.canConsumeEffects(player.binding, true))
            plan.render(target);
    }

    private void releaseBodies() {
        inputs = null;
        local = null;
        candidates.clear();
        Throwable failure = null;
        for (var slice : slices)
            failure = attemptCleanup(failure, () -> {
                slice.recycle();
                idle.addLast(slice);
            });
        slices.clear();
        throwCleanupFailure(failure);
    }

    @Override
    public void close() {
        var failure = attemptCleanup(null, this::releaseBodies);
        if (references != null)
            failure = attemptCleanup(failure, references::close);
        throwCleanupFailure(failure);
    }
}
