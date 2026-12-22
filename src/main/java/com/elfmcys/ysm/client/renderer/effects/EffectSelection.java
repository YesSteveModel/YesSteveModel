package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.client.entity.EffectSettings.Feature;
import com.elfmcys.ysm.client.entity.EffectSnapshot.Instance;
import com.elfmcys.ysm.client.renderer.effects.EffectTargets.Output;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Body;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Draw;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Source;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Stars;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Submission;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Surface;
import com.elfmcys.ysm.format.schema.model.effects.EffectPlan;
import com.elfmcys.ysm.natives.render.NativeEffectExtractor;
import com.elfmcys.ysm.client.renderer.effects.EffectsFramePlan.Geometry;
import com.elfmcys.ysm.client.renderer.effects.EffectsFramePlan.Screen;
import com.elfmcys.ysm.client.renderer.effects.EffectsFramePlan.ScreenPass;
import com.elfmcys.ysm.client.renderer.effects.EffectsFramePlan.Texture;
import com.elfmcys.ysm.client.renderer.effects.gl.GlStateGuard;
import com.elfmcys.ysm.client.renderer.effects.EffectResources.Item;
import com.elfmcys.ysm.client.renderer.trace.RenderTrace;
import com.elfmcys.ysm.natives.NativeShaderValidator.Variant;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectBlend;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectRoute;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectTextureProto;
import com.elfmcys.ysm.util.ResourceTransaction;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.jetbrains.annotations.Nullable;

import static com.elfmcys.ysm.client.renderer.effects.EffectTargets.Output.*;

/**
 * The only admission point for either stage. Read complete target results only. Never substitute another variant for an
 * unfinished one. A failed real attachment test can invalidate earlier choices, so validate the complete geometry set
 * before any copy or draw.
 * <p>
 * Seam: [selection](docs/architecture/rendering/effects-pipeline.md#入口选择).
 */
final class EffectSelection {
    private static final Texture[] NONE = {};
    private final EffectsFrameInputs inputs;
    private final GlStateGuard guard;
    private final EffectTargets targets;
    private final ResourceTransaction a;
    private final ResourceTransaction b;
    private EffectsFramePlan plan;

    private boolean emitting;
    private boolean maskChecked, maskReady, maskProgram;
    private boolean retry;

    EffectSelection(EffectsFrameInputs inputs, GlStateGuard guard, EffectTargets targets, ResourceTransaction a,
        ResourceTransaction b) {
        this.inputs = inputs;
        this.guard = guard;
        this.targets = targets;
        this.a = a;
        this.b = b;
    }

    EffectsFramePlan select() {
        for (;;) {
            plan = new EffectsFramePlan();
            maskChecked = maskReady = maskProgram = emitting = retry = false;
            if (targets.main.depth() != null && guard.canBlend())
                geometry();
            if (prepareGeometry()) {
                local();
                if (!retry)
                    break;
            }
            // Each attachment failure removes one output in this generation. Discard only this view's draft.
            a.close();
            b.close();
        }
        if (RenderTrace.enabled())
            plan.select();
        return plan;
    }

    private boolean supports(Output out) {
        return targets.supports(guard, out);
    }

    private boolean prepare(Output out) {
        return targets.prepare(guard, out);
    }

    private enum Path {
        SINGLE(), STANDALONE(Variant.WBOIT_RESOLVE), LIGHT(Variant.BLOOM_FIRST, Variant.BLOOM_RESOLVE),
        PYRAMID(Variant.BLOOM_FIRST, Variant.BLOOM_DOWN, Variant.BLOOM_UP, Variant.BLOOM_RESOLVE),
        MASKED(Variant.PLAYER_MASK), CONTOUR(Variant.CONTOUR_COMPOSITE);

        final Variant[] other;

        Path(Variant... other) {
            this.other = other;
        }
    }

    private @Nullable Item item(Source source, int declaration, Variant variant, Path path, boolean noBase) {
        return item(source, declaration, variant, path, noBase, null);
    }

    private @Nullable Item item(Source source, int declaration, Variant variant, Path path, boolean noBase,
        @Nullable Variant companion) {
        var resources = source.resources().resources();
        var feature = switch (variant) {
            case BLOOM_BASE, BLOOM_EMISSIVE -> Feature.LIGHT;
            case DISTORTION -> Feature.FLOW;
            case FRESNEL, FRESNEL_DUAL, FRESNEL_SHELL, FRESNEL_SHELL_DUAL, MATCAP, NOISE, NOISE_DUAL, STAR, STAR_DUAL,
                CONTOUR_SOURCE -> Feature.PRESET;
            case COMPOSITE -> Feature.LOCAL;
            case UBER -> Feature.UBER;
            default -> Feature.CUSTOM;
        };
        if (!source.presentation().retains(source.admitted(), inputs.settings(), feature,
            path == Path.LIGHT || path == Path.PYRAMID, variant == Variant.WBOIT_2ATT || variant == Variant.WBOIT_3ATT))
            return null;
        var item = resources.item(declaration, variant);
        if (!item.available(variant, noBase, path.other, companion))
            return null;
        for (var out : item.temporaries)
            if (!supports(out))
                return null;
        if (RenderTrace.enabled())
            item.traceEligible(variant);
        return item;
    }

    private static Texture[] textures(Item item, ResourceTransaction uses, List<EffectTextureProto> declarations) {
        if (declarations.isEmpty())
            return NONE;
        var result = new Texture[declarations.size()];
        for (int i = 0; i < result.length; i++)
            result[i] = new Texture(declarations.get(i), item.image(uses, i));
        return result;
    }

    private record Overlay(Body body, Draw draw, int position) {
    }

    private void geometry() {
        var deferred = new ArrayList<Overlay>();
        for (var body : inputs.bodies()) {
            if (!usable(body.source()))
                continue;
            var settings = inputs.settings();
            var admitted = body.source().admitted();
            boolean light = settings.retains(admitted, Feature.LIGHT);
            boolean custom = settings.retains(admitted, Feature.CUSTOM);
            boolean flow = settings.retains(admitted, Feature.FLOW);
            int remaining = EffectPlan.MAX_STAR_POINTS;
            for (var submission : body.draws()) {
                if (submission instanceof EffectsFrameInputs.Contour contour) {
                    contour(body, contour.instance());
                    continue;
                }
                if (submission instanceof Stars stars) {
                    if (remaining > 0) {
                        var batch = stars.points().project(inputs.view().viewProj(), targets.width, targets.height,
                            stars.instance(), remaining);
                        if (batch != null && (targets.main.depth().sampleable() || supports(DEPTH))
                            && preset(body, stars, batch, light))
                            remaining -= batch.count();
                    }
                    continue;
                }
                if (submission instanceof Surface surface) {
                    preset(body, surface, null, light);
                    continue;
                }
                var draw = (Draw)submission;
                if (body.source().entry(draw.instance()).definition().hasDistortion()) {
                    if (flow)
                        distortion(body, draw);
                } else if (custom)
                    custom(body, draw, deferred, light);
            }
            if (body.bloom() != null && light)
                builtinLight(body);
        }
        // Pure overlays may depend on a standalone resolve. Decide that after the last viable emitter, without
        // changing their draw order relative to weighted emitters.
        for (var pending : deferred) {
            var overlay = pending.draw();
            var source = pending.body().source();
            var instance = overlay.instance();
            var spec = source.entry(instance).definition().geometry();
            var item = item(source, instance.index(), Variant.WBOIT_2ATT, emitting ? Path.SINGLE : Path.STANDALONE,
                !hasBase(pending.body()));
            if (item == null)
                continue;
            if (!emitting && plan.resolve == null)
                plan.resolve = item.program(a, Variant.WBOIT_RESOLVE);
            plan.weighted.set(pending.position(),
                new Geometry(pending.body(), instance, overlay.slice(), null, Variant.WBOIT_2ATT, WEIGHTED,
                    EffectBlend.WEIGHTED_OIT, spec.usesSceneColor(), spec.usesDepth(),
                    item.program(a, Variant.WBOIT_2ATT), textures(item, a, spec.textures())));
        }
        if (!deferred.isEmpty())
            plan.weighted.removeIf(Objects::isNull);
    }

    private void contour(Body body, Instance instance) {
        if (body.mask() == null || body.mask().vertexCount() == 0 || !hasBase(body)
            || plan.contours != null && plan.contours.full() || !supports(MAIN) || !supports(MASK)
            || !targets.main.depth().sampleable() && !supports(DEPTH))
            return;
        var item = item(body.source(), instance.index(), Variant.CONTOUR_SOURCE, Path.CONTOUR, false);
        if (item == null)
            return;
        if (plan.contours == null) {
            if (!Contours.matches(body, instance))
                return;
            plan.contours = new Contours(targets.contours(), item.program(a, Variant.CONTOUR_SOURCE),
                item.program(a, Variant.CONTOUR_COMPOSITE));
            plan.depthCopy |= !targets.main.depth().sampleable();
        }
        plan.contours.add(body, instance);
    }

    private boolean supportsBloom() {
        if (!supports(MAIN))
            return false;
        for (int i = 0; i < targets.levels; i++)
            if (!supports(EffectTargets.PYRAMID[i]))
                return false;
        return true;
    }

    private Path bloomPath() {
        return targets.levels == 1 ? Path.LIGHT : Path.PYRAMID;
    }

    private void bloom(Item item) {
        if (emitting)
            return;
        emitting = true;
        plan.first = item.program(a, Variant.BLOOM_FIRST);
        if (targets.levels > 1) {
            plan.down = item.program(a, Variant.BLOOM_DOWN);
            plan.up = item.program(a, Variant.BLOOM_UP);
        }
        plan.resolve = item.program(a, Variant.BLOOM_RESOLVE);
    }

    private boolean preset(Body body, Submission submission, @Nullable StarPoints.Batch stars, boolean bloomAllowed) {
        var source = body.source();
        var instance = submission.instance();
        var program = PresetProgram.STAR;
        NativeEffectExtractor slice = null, shell = null;
        if (submission instanceof Surface surface) {
            if (surface.skin() == null) {
                program = PresetProgram.SHELL;
                slice = surface.shell();
            } else {
                if (!hasBase(body))
                    return false;
                program = PresetProgram.primary(source.entry(instance).preset());
                slice = surface.skin();
                shell = surface.shell();
            }
        }
        boolean noBase = stars != null || program == PresetProgram.SHELL;
        Output single = stars == null ? OVERLAY : MAIN;
        Output pair = stars == null ? DUAL : COLOR_LIGHT;
        Item item = null;
        if (bloomAllowed && program.emits(instance) && supports(pair) && supportsBloom())
            item = item(source, instance.index(), program.dual, bloomPath(), noBase,
                shell == null ? null : Variant.FRESNEL_SHELL_DUAL);
        boolean dual = item != null;
        if (dual)
            bloom(item);
        else if (!supports(single) || (item = item(source, instance.index(), program.direct, Path.SINGLE, noBase,
            shell == null ? null : Variant.FRESNEL_SHELL)) == null)
            return false;
        var variant = dual ? program.dual : program.direct;
        var textures = switch (program) {
            case SKIN, SHELL, STAR -> NONE;
            case MATCAP, NOISE ->
                new Texture[] {new Texture(0, item.image(a, 0), true, program == PresetProgram.NOISE)};
        };
        plan.direct.add(new Geometry(body, instance, slice, stars, variant, dual ? pair : single,
            EffectBlend.PREMULTIPLIED, false, stars != null, item.program(a, variant), textures));
        if (shell != null) {
            var companion = dual ? Variant.FRESNEL_SHELL_DUAL : Variant.FRESNEL_SHELL;
            plan.direct.add(new Geometry(body, instance, shell, null, companion, dual ? pair : single,
                EffectBlend.PREMULTIPLIED, false, false, item.program(a, companion), NONE));
        }
        return true;
    }

    private void custom(Body body, Draw draw, List<Overlay> deferred, boolean bloomAllowed) {
        var source = body.source();
        var instance = draw.instance();
        var entry = source.entry(instance);
        var spec = entry.definition().geometry();
        var route = spec.routeUnsafe();
        boolean overlay = route != EffectRoute.EMISSION;
        boolean light = route != EffectRoute.OVERLAY && bloomAllowed;
        if (!overlay && !light)
            return;
        if (spec.usesSceneColor() && (!supports(MAIN) || !supports(PING)) || spec.usesDepth() && !supports(DEPTH))
            return;
        var blend = spec.blend().orElse(EffectBlend.ALPHA);
        boolean weighted = blend == EffectBlend.WEIGHTED_OIT && inputs.settings().weightedOit() && supports(MAIN)
            && supports(WEIGHTED) && (!light || supports(WEIGHTED_LIGHT));
        Output out = weighted ? light ? WEIGHTED_LIGHT : WEIGHTED : !overlay ? EMISSION : light ? DUAL : OVERLAY;
        if (!supports(out))
            return;
        Variant variant = switch (out) {
            case WEIGHTED -> Variant.WBOIT_2ATT;
            case WEIGHTED_LIGHT -> Variant.WBOIT_3ATT;
            case EMISSION -> Variant.DIRECT_EMISSION;
            case DUAL -> Variant.DIRECT_DUAL;
            case OVERLAY -> Variant.DIRECT_OVERLAY;
            default -> throw new AssertionError(out);
        };

        if (out == WEIGHTED) {
            deferred.add(new Overlay(body, draw, plan.weighted.size()));
            plan.weighted.add(null);
            return;
        }
        if (light && !supportsBloom())
            return;
        var item = item(source, instance.index(), variant, light ? bloomPath() : Path.SINGLE, !hasBase(body));
        if (item == null)
            return;
        if (!weighted && blend == EffectBlend.WEIGHTED_OIT)
            blend = EffectBlend.ALPHA;
        (weighted ? plan.weighted : plan.direct)
            .add(new Geometry(body, instance, draw.slice(), null, variant, out, blend, spec.usesSceneColor(),
                spec.usesDepth(), item.program(a, variant), textures(item, a, spec.textures())));
        if (light)
            bloom(item);
    }

    private static boolean hasBase(Body body) {
        return body.base() != null && body.base().id() != 0;
    }

    private void builtinLight(Body body) {
        var binding = body.source().resources().images().emissive();
        if (!supports(EMISSION) || binding == null && !hasBase(body) || !supportsBloom())
            return;
        var variant = binding == null ? Variant.BLOOM_BASE : Variant.BLOOM_EMISSIVE;
        var item = item(body.source(), -1, variant, bloomPath(), false);
        if (item == null)
            return;
        var textures = binding == null ? NONE : new Texture[] {new Texture(0, item.image(a, 0), false, true)};
        plan.direct.add(new Geometry(body, null, body.bloom(), null, variant, EMISSION, EffectBlend.ADDITIVE, false,
            false, item.program(a, variant), textures));
        bloom(item);
    }

    private void distortion(Body body, Draw draw) {
        if (!supports(OVERLAY) || !supports(MAIN) || !supports(PING))
            return;
        int index = draw.instance().index();
        var item = item(body.source(), index, Variant.DISTORTION, Path.SINGLE, false);
        if (item != null)
            plan.direct.add(new Geometry(body, draw.instance(), draw.slice(), null, Variant.DISTORTION, OVERLAY,
                EffectBlend.REPLACE_REFRACT, true, false, item.program(a, Variant.DISTORTION),
                new Texture[] {new Texture(0, item.image(a, 0), true, true)}));
    }

    private boolean prepareGeometry() {
        if (plan.contours != null && (!prepare(MASK) || !prepare(MAIN)))
            return false;
        if (plan.resolve != null && !prepare(MAIN))
            return false;
        if (emitting)
            for (int i = 0; i < targets.levels; i++)
                if (!prepare(EffectTargets.PYRAMID[i]))
                    return false;
        return prepareGeometry(plan.direct) && prepareGeometry(plan.weighted)
            && (!plan.sceneCopy || prepare(MAIN) && prepare(PING)) && (!plan.depthCopy || prepare(DEPTH));
    }

    private boolean prepareGeometry(List<Geometry> list) {
        for (var item : list) {
            if (!prepare(item.output()))
                return false;
            plan.sceneCopy |= item.scene();
            plan.depthCopy |= item.depth() && (item.stars() == null || !targets.main.depth().sampleable());
        }
        return true;
    }

    private static boolean usable(Source source) {
        var resources = source.resources().resources();
        return resources != null && resources.usable();
    }

    private void local() {
        var local = inputs.local();
        if (local == null || !usable(local.source()) || !targets.main.color().sampleable() || !supports(MAIN)
            || !supports(PING))
            return;
        int remaining = EffectsFramePlan.SCREEN_LIMIT;
        for (var instance : local.screens()) {
            boolean selected = screen(local.source(), instance, EffectsFramePlan.SCREEN_LIMIT - remaining + 1);
            if (retry)
                return;
            if (selected && --remaining == 0)
                break;
        }
        if (!plan.beforeHand.needsMask && !plan.afterHand.needsMask)
            plan.masks.clear();
        if (local.camera() != null) {
            for (float weight : local.camera().weights())
                if (weight > 0) {
                    var uber = item(local.source(), -1, Variant.UBER, Path.SINGLE, false);
                    if (uber != null && prepare(MAIN) && prepare(PING)) {
                        plan.afterHand.source = local.source();
                        plan.afterHand.camera = local.camera();
                        plan.afterHand.uber = uber.program(b, Variant.UBER);
                    } else if (uber != null)
                        retry = true;
                    break;
                }
        }
    }

    private boolean screen(Source source, Instance instance, int order) {
        var spec = source.entry(instance).definition().screen();
        var depth = targets.main.depth();
        boolean snapshot = spec.usesDepth() && (depth == null || !depth.sampleable());
        if (snapshot && !supports(DEPTH))
            return false;
        if (spec.usesPlayerMask() && !mask())
            return false;
        boolean masked = spec.usesPlayerMask() && maskProgram;
        var item = item(source, instance.index(), Variant.COMPOSITE, masked ? Path.MASKED : Path.SINGLE, false);
        if (item == null)
            return false;
        if (!prepare(MAIN) || !prepare(PING) || snapshot && !prepare(DEPTH)
            || spec.usesPlayerMask() && !(plan.zeroMask ? targets.prepareZero(guard) : prepare(MASK))) {
            retry = true;
            return false;
        }
        for (var out : item.temporaries)
            if (!prepare(out)) {
                retry = true;
                return false;
            }
        var uses = spec.usesDepth() ? a : b;
        var passes = new ScreenPass[item.temporaries.length + 1];
        for (int i = 0; i < passes.length; i++)
            passes[i] = new ScreenPass(item.program(uses, i), i < item.temporaries.length ? item.temporaries[i] : null);
        var textures = textures(item, uses, spec.textures());
        if (masked && plan.mask == null)
            plan.mask = item.program(a, Variant.PLAYER_MASK);
        plan.depthCopy |= snapshot;
        var chain = spec.usesDepth() ? plan.beforeHand : plan.afterHand;
        chain.source = source;
        chain.screens.add(new Screen(instance, passes, textures, spec.usesPlayerMask(), order));
        chain.needsMask |= spec.usesPlayerMask();
        return true;
    }

    private boolean mask() {
        if (maskChecked)
            return maskReady;
        maskChecked = true;
        if (!supports(MASK))
            return false;
        boolean nonempty = false;
        for (var body : inputs.bodies()) {
            if (!body.source().local())
                continue;
            if (body.maskFailed())
                return false;
            if (body.mask() != null) {
                if (!hasBase(body))
                    return false;
                plan.masks.add(body);
                nonempty |= body.mask().vertexCount() != 0;
            }
        }
        plan.zeroMask = plan.masks.isEmpty();
        maskProgram = nonempty;
        return maskReady = !plan.zeroMask || targets.supportsZero();
    }
}
