package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.client.renderer.trace.RenderTrace;
import com.elfmcys.ysm.client.entity.EffectSettings;
import com.elfmcys.ysm.client.renderer.effects.EffectTargets.Output;
import com.elfmcys.ysm.client.renderer.effects.EffectsFramePlan.Chain;
import com.elfmcys.ysm.client.renderer.effects.EffectsFramePlan.Geometry;
import com.elfmcys.ysm.client.renderer.effects.EffectsFramePlan.Screen;
import com.elfmcys.ysm.client.renderer.effects.EffectsFramePlan.Texture;
import com.elfmcys.ysm.client.renderer.effects.gl.ShaderProgramManager.Linked;
import com.elfmcys.ysm.natives.NativeShaderValidator.Variant;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectBlend;
import com.elfmcys.ysm.util.ResourceTransaction;
import com.elfmcys.ysm.client.renderer.effects.gl.ShaderProgramManager.Pin;
import java.util.List;
import org.jetbrains.annotations.Nullable;

import static com.elfmcys.ysm.client.renderer.effects.EffectTargets.Output.*;
import static com.elfmcys.ysm.client.renderer.effects.EffectTargets.PYRAMID;
import static java.lang.Float.floatToRawIntBits;
import static org.lwjgl.opengl.GL41C.*;

/**
 * One stage under the caller's guard. Only complete writes advance a screen chain. Leaving a stage with an odd number
 * of commits always copies its latest color back, including exceptional exits.
 * <p>
 * Seam: [stage order](docs/architecture/rendering/effects-pipeline.md#目标寿命).
 */
final class GlEffectsRenderer {
    private static final float[] BLACK = new float[4];
    private static final int[] ZERO = new int[4];
    private static final float SCATTER = .75f;

    static final class AfterHand implements EffectsDevice.StageB {
        private final Chain chain;
        private final EffectTargets targets;
        private final EffectStreams streams;
        private final EffectView view;
        private final boolean firstPersonNoBody;
        private final boolean zeroMask;
        private final ResourceTransaction uses;

        AfterHand(Chain chain, EffectTargets targets, EffectStreams streams, EffectView view, boolean firstPersonNoBody,
            boolean zeroMask, ResourceTransaction uses) {
            this.chain = chain;
            this.targets = targets;
            this.streams = streams;
            this.view = view;
            this.firstPersonNoBody = firstPersonNoBody;
            this.zeroMask = zeroMask;
            this.uses = uses;
        }

        @Override
        public void render(EffectMainTarget target) {
            var current = EffectSettings.current();
            chain.restrict(current);
            if (!chain.empty())
                new GlEffectsRenderer(target, targets, streams, view, firstPersonNoBody).renderB(chain, zeroMask,
                    current.cameraCap());
        }

        @Override
        public void close() {
            try {
                uses.close();
            } finally {
                targets.close();
            }
        }
    }

    private final EffectMainTarget target;
    private final EffectTargets targets;
    private final EffectStreams streams;
    private final EffectView view;
    private final boolean firstPersonNoBody;
    private final int width, height;
    private EffectCoverage coverage;
    private @Nullable EffectBounds clip;
    private EffectsFramePlan plan;
    private int[] direct, weighted, masks;
    private int resolve, uber;
    private int[] sources;
    private int contourPass;
    private Output output;
    private int program;
    private boolean cleared;
    private boolean ping;
    private int depth;
    private int groups;

    GlEffectsRenderer(EffectMainTarget target, EffectTargets targets, EffectStreams streams, EffectView view,
        boolean firstPersonNoBody) {
        this.target = target;
        this.targets = targets;
        this.streams = streams;
        this.view = view;
        this.firstPersonNoBody = firstPersonNoBody;
        width = targets.width;
        height = targets.height;
    }

    void renderA(EffectsFramePlan plan, EffectSettings settings) {
        this.plan = plan;
        try {
            try (var prepare = RenderTrace.begin("Prepare", false)) {
                streams.begin(target, view, firstPersonNoBody, targets.min, targets.max);
                if (plan.resolve != null)
                    coverage = targets.coverage();
                direct = record(plan.direct);
                weighted = record(plan.weighted);
                if (plan.first != null) {
                    coverage.bloom();
                    float weight = (float)((1 - Math.pow(SCATTER, 4)) / (1 - Math.pow(SCATTER, targets.levels)));
                    int[] params = {floatToRawIntBits(settings.bloomScale()), floatToRawIntBits(settings.bloomCap()),
                        floatToRawIntBits(weight), floatToRawIntBits(1), targets.encodeBloom ? 1 : 0, 0, 0, 0};
                    resolve = streams.screen(null, null, plan.resolve.linked(), width, height, false, params);
                } else if (plan.resolve != null) {
                    resolve = streams.screen(null, null, plan.resolve.linked(), width, height, false, null);
                }
                if (plan.contours != null)
                    record(plan.contours);
                if (plan.mask != null) {
                    masks = new int[plan.masks.size()];
                    for (int i = 0; i < masks.length; i++) {
                        var body = plan.masks.get(i);
                        if (body.mask().vertexCount() > 0)
                            masks[i] =
                                streams.geometry(body, null, body.mask(), Variant.PLAYER_MASK, plan.mask.linked());
                    }
                }
                record(plan.beforeHand, true, settings.cameraCap());
            }
            streams.upload();
            if (plan.sceneCopy)
                sceneCopy();
            if (plan.depthCopy)
                depthCopy();
            if (targets.main.depth() != null)
                depth = plan.depthCopy ? targets.image(DEPTH) : targets.main.depth().texture();
            if (!plan.direct.isEmpty() || !plan.weighted.isEmpty()) {
                if (!plan.direct.isEmpty())
                    direct();
                else
                    geometryState();
                if (!plan.weighted.isEmpty())
                    weighted();
                screenState();
            }
            if (plan.first != null)
                pyramid();
            if (plan.resolve != null)
                resolve();
            if (plan.contours != null)
                contours(plan.contours);
            if (!plan.masks.isEmpty())
                mask();
            if (!plan.beforeHand.empty())
                chain(plan.beforeHand, plan.zeroMask);
        } finally {
            streams.end();
        }
    }

    private void renderB(Chain chain, boolean zeroMask, float cameraCap) {
        try {
            try (var prepare = RenderTrace.begin("Prepare", false)) {
                streams.begin(target, view, firstPersonNoBody, targets.min, targets.max);
                record(chain, false, cameraCap);
            }
            streams.upload();
            chain(chain, zeroMask);
        } finally {
            streams.end();
        }
    }

    private int[] record(List<Geometry> items) {
        if (items.isEmpty())
            return null;
        int[] result = new int[items.size()];
        for (int i = 0; i < items.size(); i++) {
            var item = items.get(i);
            var body = item.body();
            var linked = item.program().linked();
            result[i] = item.stars() != null ? streams.stars(item.stars(), linked)
                : streams.geometry(body, item.instance(), item.slice(), item.variant(), linked);
            if (coverage != null)
                coverage.include(view, item);
        }
        return result;
    }

    private void record(Chain chain, boolean depth, float cameraCap) {
        if (chain.empty())
            return;
        for (var item : chain.screens) {
            for (var pass : item.passes()) {
                var linked = pass.program.linked();
                if (linked == null)
                    break;
                var out = pass.temporary == null ? MAIN : pass.temporary;
                pass.stream = streams.screen(chain.source, item.instance(), linked, out.size(width), out.size(height),
                    depth, null);
            }
        }
        if (chain.uber != null && chain.uber.linked() != null) {
            var camera = chain.camera;
            int[] params = new int[12];
            for (int i = 0; i < 8; i++)
                params[i] = floatToRawIntBits(camera.cappedWeight(i, cameraCap));
            params[8] = floatToRawIntBits(camera.red());
            params[9] = floatToRawIntBits(camera.green());
            params[10] = floatToRawIntBits(camera.blue());
            uber = streams.screen(chain.source, null, chain.uber.linked(), width, height, false, params);
        }
    }

    private void sceneCopy() {
        blit(targets.target(MAIN).fbo(), PING, GL_COLOR_BUFFER_BIT);
    }

    private void depthCopy() {
        blit(targets.main.depthFbo(), DEPTH, GL_DEPTH_BUFFER_BIT);
    }

    private void restoreColor() {
        blit(targets.target(PING).fbo(), MAIN, GL_COLOR_BUFFER_BIT);
    }

    private void blit(int src, Output dst, int bit) {
        // Copy stored values even for an sRGB host. No draw FBO in the local chain attaches depth.
        glDisable(GL_FRAMEBUFFER_SRGB);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, src);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, targets.target(dst).fbo());
        try (var row = RenderTrace.enabled()
            ? RenderTrace.begin(dst == MAIN ? "Restore" : dst == DEPTH ? "Depth" : "Scene", true) : null) {
            if (row != null) {
                row.draw(0, 0, 0, width, height, src, dst.ordinal(), 0);
                row.target(format(dst), targets.target(dst).fbo());
            }
            glBlitFramebuffer(0, 0, width, height, 0, 0, width, height, bit, GL_NEAREST);
        }
        output = null;
    }

    private void bind(Output out) {
        if (output == out)
            return;
        output = out;
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, targets.target(out).fbo());
        glViewportIndexedf(0, 0, 0, out.size(width), out.size(height));
        if (targets.main.color().encoding() == GL_SRGB)
            glEnable(GL_FRAMEBUFFER_SRGB);
        else
            glDisable(GL_FRAMEBUFFER_SRGB);
    }

    private void use(Linked linked) {
        if (RenderTrace.enabled()) {
            if (bindings == null)
                bindings = new int[9];
            java.util.Arrays.fill(bindings, 0);
        }
        if (program != linked.id)
            glUseProgram(program = linked.id);
    }

    private boolean texture(int slot, int id, boolean linear, boolean repeat) {
        if (id == 0 || !targets.target(output).disjoint(id))
            return false;
        if (bindings != null)
            bindings[slot] = id;
        streams.texture(slot, id, linear, repeat);
        return true;
    }

    private void sample(int slot, int id, boolean linear) {
        if (!texture(slot, id, linear, false))
            throw new IllegalStateException("Effect input aliases output " + output);
    }

    private boolean images(int first, Texture[] textures) {
        for (var image : textures)
            if (!texture(first + image.slot(), image.image().id(), image.linear(), image.repeat()))
                return false;
        return true;
    }

    private void geometryState() {
        glEnable(GL_DEPTH_TEST);
        glEnable(GL_POLYGON_OFFSET_FILL);
        glPolygonOffset(-1, -1);
    }

    private void screenState() {
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_POLYGON_OFFSET_FILL);
        glDisable(GL_CULL_FACE);
        scissor(null);
        glDisablei(GL_BLEND, 0);
    }

    private void blend(int slot, int src, int dst, int alpha) {
        if (!target.guard().blendFunc(slot, src, dst, alpha, GL_ONE))
            throw new IllegalStateException("Effect attachment lost independent blending");
        glEnablei(GL_BLEND, slot);
        if (slot != 0)
            glColorMaski(slot, true, true, true, true);
    }

    private void emission(int slot) {
        blend(slot, GL_ONE, GL_ONE, GL_ONE);
        if (!cleared) {
            // The first emitting submission can also be the first three-output draw inside a small scissor.
            clear("EmissionClear", slot);
            cleared = true;
        }
    }

    private void clear(String label, int slot) {
        scissor(null);
        try (var row = RenderTrace.begin(label, true)) {
            if (row != null) {
                row.draw(0, 0, slot, output.size(width), output.size(height), 0, output.ordinal(), 0);
                row.target(format(output), targets.target(output).fbo());
            }
            glClearBufferfv(GL_COLOR, slot, BLACK);
        }
    }

    private void direct() {
        EffectBlend last = null;
        boolean points = false;
        for (int i = 0; i < direct.length; i++) {
            var item = plan.direct.get(i);
            var out = item.output();
            var mode = item.blend();
            if (i == 0 || points != (item.stars() != null)) {
                points = item.stars() != null;
                if (points)
                    screenState();
                else
                    geometryState();
            }
            if (out != output || last != mode) {
                bind(out);
                if (out != EMISSION) {
                    int src = mode == EffectBlend.PREMULTIPLIED ? GL_ONE : GL_SRC_ALPHA;
                    int dst = mode == EffectBlend.ADDITIVE ? GL_ONE : GL_ONE_MINUS_SRC_ALPHA;
                    blend(0, src, dst, GL_ZERO);
                }
                if (item.emits())
                    emission(out == EMISSION ? 0 : 1);
                last = mode;
            }
            draw(item, direct[i]);
        }
        if (points && !plan.weighted.isEmpty())
            geometryState();
    }

    private void scissor(@Nullable EffectBounds area) {
        if (area != null && area.full())
            area = null;
        if (area == clip)
            return;
        if (area == null)
            glDisablei(GL_SCISSOR_TEST, 0);
        else {
            glScissorIndexed(0, area.x0(), area.y0(), area.x1() - area.x0(), area.y1() - area.y0());
            if (clip == null)
                glEnablei(GL_SCISSOR_TEST, 0);
        }
        clip = area;
    }

    private void weighted() {
        boolean third = false;
        for (int i = 0; i < weighted.length; i++) {
            var item = plan.weighted.get(i);
            bind(item.output());
            if (i == 0) {
                blend(0, GL_ONE, GL_ONE, GL_ONE);
                blend(1, GL_ONE_MINUS_DST_COLOR, GL_ONE, GL_ZERO);
                // Clearing the whole target can shift the cost into the first small blended draw.
                scissor(coverage.weighted);
                try (var row = RenderTrace.begin("WeightedClear", true)) {
                    if (row != null) {
                        row.draw(0, 0, 0, width, height, 0, output.ordinal(), 0);
                        row.target(format(output), targets.target(output).fbo());
                        traceClip(row);
                    }
                    glClearBufferfv(GL_COLOR, 0, BLACK);
                    glClearBufferfv(GL_COLOR, 1, BLACK);
                }
            }
            if (item.emits() && !third) {
                emission(2);
                scissor(coverage.weighted);
                third = true;
            }
            draw(item, weighted[i]);
        }
    }

    private void draw(Geometry item, int index) {
        var linked = item.program().linked();
        use(linked);
        boolean distortion = item.variant() == Variant.DISTORTION;
        if (!distortion && linked.samples(0) && !texture(0, item.body().base().id(), false, true))
            return;
        if (item.scene())
            sample(distortion ? 0 : 1, targets.image(PING), true);
        if (item.depth())
            sample(2, depth, false);
        int first = switch (item.variant()) {
            case BLOOM_BASE, BLOOM_EMISSIVE, DISTORTION -> 1;
            default -> 3;
        };
        if (images(first, item.textures())) {
            boolean oit = item.blend() == EffectBlend.WEIGHTED_OIT;
            try (var row = RenderTrace.enabled() ? batch(oit ? "Weighted" : "Direct", item.program(), index,
                item.instance() == null ? -1 : item.instance().index(), item.textures()) : null) {
                streams.draw(index);
            }
        }
    }

    private void traceClip(RenderTrace.Span row) {
        if (clip != null)
            row.range(clip.x0(), clip.y0(), clip.x1() - clip.x0(), clip.y1() - clip.y0());
    }

    private RenderTrace.Span batch(String kind, Pin pin, int pass, int reference, Texture[] textures) {
        var row = RenderTrace.begin(kind, true);
        if (row == null)
            return null;
        try {
            row.draw(program, pin.traceVariant(), pass, output.size(width), output.size(height),
                bindings == null ? 0 : bindings[0], output.ordinal(),
                kind.equals("Mask") || kind.equals("ContourSource") || kind.equals("Direct") || kind.equals("Weighted")
                    ? 0 : 1);
            row.work(pin.traceSource(), pin.traceId(), 0, 0, reference);
            row.target(format(output), targets.target(output).fbo());
            traceClip(row);
            if (bindings != null)
                for (int slot = 0; slot < bindings.length; slot++)
                    if (bindings[slot] != 0 && pin.linked().samples(slot))
                        row.texture(slot, bindings[slot]);
            pin.traceDraw();
            if (textures != null)
                for (var texture : textures)
                    texture.image().traceDraw();
            return row;
        } catch (RuntimeException | Error failure) {
            // The caller cannot close this scope until batch returns.
            row.close();
            throw failure;
        }
    }

    private int[] bindings;

    private int format(Output out) {
        return switch (out) {
            case MAIN, PING, OVERLAY, DUAL, COLOR_LIGHT -> targets.main.color().format();
            case MASK -> GL_R8UI;
            case DEPTH -> targets.main.depth().format();
            default -> GL_RGBA16F;
        };
    }

    private void fullscreen(String label, Pin pin, int pass, @Nullable Screen item) {
        glBindVertexArray(targets.fullscreenVao());
        try (var row = RenderTrace.enabled() ? batch(label, pin, pass, item == null ? -1 : item.instance().index(),
            item == null ? null : item.textures()) : null) {
            if (row != null && item != null)
                row.item(item.order());
            glDrawArrays(GL_TRIANGLES, 0, 3);
        }
    }

    private void pyramid() {
        level(0, false);
        use(plan.first.linked());
        sample(0, targets.image(EMISSION), false);
        fullscreen("BloomFirst", plan.first, 0, null);
        if (targets.levels == 1)
            return;
        for (int i = 1; i < targets.levels; i++)
            filter(i, plan.down.linked(), false);
        blend(0, GL_ONE, GL_ONE, GL_ONE);
        for (int i = targets.levels - 2; i >= 0; i--)
            filter(i, plan.up.linked(), true);
    }

    private void level(int index, boolean up) {
        bind(PYRAMID[index]);
        if (!coverage.localBloom)
            return;
        var area = up ? coverage.up[index] : coverage.down[index];
        // Linear taps can reach outside a partial write, including into a previous screen pass's temporary.
        // Upsampling adds into the current downsample and must preserve it.
        if (!up && !area.full())
            clear("BloomClear", 0);
        scissor(area);
    }

    private void filter(int index, Linked linked, boolean up) {
        var src = PYRAMID[up ? index + 1 : index - 1];
        var dst = PYRAMID[index];
        level(index, up);
        use(linked);
        sample(0, targets.image(src), true);
        glUniform2f(linked.location(0), 1f / src.size(width), 1f / src.size(height));
        glUniform2f(linked.location(1), 1f / dst.size(width), 1f / dst.size(height));
        glUniform1f(linked.location(2), 1f);
        if (up)
            glUniform1f(linked.location(3), SCATTER);
        fullscreen(up ? "BloomUp" : "BloomDown", up ? plan.up : plan.down, dst.ordinal(), null);
    }

    private void resolve() {
        bind(MAIN);
        var linked = plan.resolve.linked();
        use(linked);
        streams.bind(resolve);
        blend(0, GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ZERO);
        var rect = coverage.weighted;
        if (plan.first == null) {
            scissor(rect);
            sample(0, targets.image(FULL), false);
            sample(1, targets.opacity(), false);
        } else {
            scissor(coverage.resolve);
            int halo = targets.image(HALF);
            sample(0, targets.image(EMISSION), false);
            sample(1, halo, true);
            // Even with an empty read rectangle, repeating the full-size core here costs more than M0 on Radeon 780M.
            sample(2, weighted == null ? halo : targets.image(FULL), false);
            sample(3, weighted == null ? halo : targets.opacity(), false);
            glUniform4i(linked.location(0), rect.x0(), rect.y0(), rect.x1(), rect.y1());
        }
        fullscreen(plan.first == null ? "ResolveWeighted" : weighted == null ? "ResolveBloom" : "ResolveFused",
            plan.resolve, 0, null);
        glDisablei(GL_BLEND, 0);
        scissor(null);
    }

    private void record(Contours contours) {
        var tables = contours.tables;
        sources = new int[contours.bodies.size()];
        for (int i = 0; i < sources.length; i++) {
            var body = contours.bodies.get(i);
            sources[i] = streams.geometry(body, null, body.mask(), Variant.CONTOUR_SOURCE, contours.source.linked(),
                tables.tags.get(i));
            tables.include(view.viewProj(), body, sources.length > 1);
        }
        contourPass = streams.screen(null, null, contours.composite.linked(), width, height, true, tables.styles);
    }

    private void contours(Contours contours) {
        clearGroups("ContourClear");
        groupState();
        use(contours.source.linked());
        try {
            for (int i = 0; i < sources.length; i++) {
                var body = contours.bodies.get(i);
                if (!texture(0, body.base().id(), false, true))
                    return;
                try (var row = RenderTrace.enabled() ? batch("ContourSource", contours.source, i, -1, null) : null) {
                    streams.draw(sources[i]);
                }
            }
        } finally {
            screenState();
        }

        bind(MAIN);
        var linked = contours.composite.linked();
        use(linked);
        streams.bind(contourPass);
        sample(2, depth, false);
        sample(3, targets.mask(false), false);
        var tables = contours.tables;
        boolean grid = sources.length > 1 && tables.sparse();
        glUniform2i(linked.location(0), grid ? width : 0, grid ? height : 0);
        if (grid)
            glUniform1uiv(linked.location(1), tables.bands);
        scissor(tables.area);
        blend(0, GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ZERO);
        glBindVertexArray(targets.fullscreenVao());
        try (var row =
            RenderTrace.enabled() ? batch("ContourComposite", contours.composite, contourPass, -1, null) : null) {
            if (grid)
                glDrawArraysInstanced(GL_TRIANGLE_STRIP, 0, 4, 32 * Contours.ROWS);
            else
                glDrawArrays(GL_TRIANGLES, 0, 3);
        }
        screenState();
    }

    private void groupState() {
        // A camera-facing bias would manufacture visible groups behind a foreground occluder.
        glEnable(GL_DEPTH_TEST);
        glDisable(GL_POLYGON_OFFSET_FILL);
    }

    private void clearGroups(String label) {
        bind(MASK);
        glDisablei(GL_BLEND, 0);
        scissor(null);
        try (var row = RenderTrace.begin(label, true)) {
            if (row != null) {
                row.draw(0, 0, 0, width, height, 0, output.ordinal(), 0);
                row.target(format(output), targets.target(output).fbo());
            }
            glClearBufferuiv(GL_COLOR, 0, ZERO);
        }
    }

    private void mask() {
        // The same image may still contain private world style IDs.
        clearGroups("MaskClear");
        if (plan.mask == null)
            return;
        groupState();
        use(plan.mask.linked());
        for (int i = 0; i < masks.length; i++) {
            var body = plan.masks.get(i);
            if (body.mask().vertexCount() == 0)
                continue;
            if (!texture(0, body.base().id(), false, true))
                throw new IllegalStateException("Local body texture expired during mask production");
            try (var row = RenderTrace.enabled() ? batch("Mask", plan.mask, i, -1, null) : null) {
                streams.draw(masks[i]);
            }
        }
        screenState();
    }

    private void chain(Chain chain, boolean zeroMask) {
        groups = chain.needsMask ? targets.mask(zeroMask) : 0;
        try {
            for (var item : chain.screens) {
                if (screen(item))
                    ping = !ping;
            }
            if (chain.uber != null && chain.uber.linked() != null) {
                bind(ping ? MAIN : PING);
                use(chain.uber.linked());
                sample(0, targets.image(ping ? PING : MAIN), true);
                streams.bind(uber);
                fullscreen("Uber", chain.uber, 0, null);
                ping = !ping;
            }
        } finally {
            if (ping)
                restoreColor();
        }
    }

    private boolean screen(Screen item) {
        var passes = item.passes();
        if (passes[passes.length - 1].stream < 0)
            return false;
        int scene = targets.image(ping ? PING : MAIN);
        for (int i = 0; i < passes.length; i++) {
            var pass = passes[i];
            var linked = pass.program.linked();
            boolean temp = pass.temporary != null;
            bind(temp ? pass.temporary : ping ? MAIN : PING);
            use(linked);
            if (!images(4, item.textures()) || !texture(0, scene, true, false)
                || i >= 1 && !texture(1, targets.image(passes[0].temporary), true, false)
                || i >= 2 && !texture(linked.temp2Unit, targets.image(passes[1].temporary), true, false)
                || depth != 0 && !texture(2, depth, false, false) || item.mask() && !texture(3, groups, false, false))
                return false;
            streams.bind(pass.stream);
            fullscreen(temp ? "Temporary" : "Composite", pass.program, i, item);
        }
        return true;
    }
}
