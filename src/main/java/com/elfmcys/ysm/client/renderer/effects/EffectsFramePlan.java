package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.client.entity.EffectSettings;
import com.elfmcys.ysm.client.entity.EffectSettings.Feature;
import com.elfmcys.ysm.client.entity.EffectSnapshot.Camera;
import com.elfmcys.ysm.client.entity.EffectSnapshot.Instance;
import com.elfmcys.ysm.client.renderer.effects.EffectTargets.Output;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Body;
import com.elfmcys.ysm.client.renderer.effects.EffectsFrameInputs.Source;
import com.elfmcys.ysm.client.renderer.effects.gl.GlEffectTextures;
import com.elfmcys.ysm.client.renderer.effects.gl.ShaderProgramManager.Pin;
import com.elfmcys.ysm.natives.NativeShaderValidator.Variant;
import com.elfmcys.ysm.natives.render.NativeEffectExtractor;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectBlend;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectFilter;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectTextureProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectWrap;
import java.util.ArrayList;
import java.util.List;
import org.jetbrains.annotations.Nullable;

/** One selection for both windows. Only the second chain and its independent uses may outlive A. */
final class EffectsFramePlan {
    static final int SCREEN_LIMIT = 4;

    final List<Geometry> direct = new ArrayList<>();
    final List<Geometry> weighted = new ArrayList<>();
    final List<Body> masks = new ArrayList<>();
    final Chain beforeHand = new Chain();
    final Chain afterHand = new Chain();
    boolean sceneCopy;
    boolean depthCopy;
    boolean zeroMask;
    Contours contours;
    Pin mask;
    Pin first;
    Pin down;
    Pin up;
    Pin resolve;

    record Texture(int slot, GlEffectTextures.Pin image, boolean linear, boolean repeat) {
        Texture(EffectTextureProto declaration, GlEffectTextures.Pin image) {
            this(declaration.slot().orElseThrow(), image, declaration.filterUnsafe() == EffectFilter.LINEAR,
                declaration.wrapUnsafe() == EffectWrap.REPEAT);
        }
    }

    record Geometry(Body body, @Nullable Instance instance, @Nullable NativeEffectExtractor slice,
        @Nullable StarPoints.Batch stars, Variant variant, Output output, EffectBlend blend, boolean scene,
        boolean depth, Pin program, Texture[] textures) {
        boolean emits() {
            return output == Output.EMISSION || output == Output.DUAL || output == Output.COLOR_LIGHT
                || output == Output.WEIGHTED_LIGHT;
        }
    }

    record Screen(Instance instance, ScreenPass[] passes, Texture[] textures, boolean mask, int order) {
    }

    static final class ScreenPass {
        final Pin program;
        // Only the composite depends on the last successful color exchange in its stage.
        final @Nullable Output temporary;
        int stream = -1;

        ScreenPass(Pin program, @Nullable Output temporary) {
            this.program = program;
            this.temporary = temporary;
        }
    }

    static final class Chain {
        Source source;
        final List<Screen> screens = new ArrayList<>();
        Camera camera;
        Pin uber;
        boolean needsMask;

        /** A owns selection and acquires frame pins. The hand window can only remove work from that selection. */
        void restrict(EffectSettings current) {
            var admitted = source.admitted();
            var presentation = source.presentation();
            if (!presentation.retains(admitted, current, Feature.LOCAL, false, false)) {
                screens.clear();
                needsMask = false;
            }
            if (uber != null && !presentation.retains(admitted, current, Feature.UBER, false, false))
                uber = null;
        }

        boolean empty() {
            return screens.isEmpty() && uber == null;
        }
    }

    /** Trace only the resources of the final plan, including a B that might subsequently be skipped. */
    void select() {
        select(direct);
        select(weighted);
        select(beforeHand);
        select(afterHand);
        if (contours != null) {
            contours.source.traceSelect();
            contours.composite.traceSelect();
        }
        if (mask != null)
            mask.traceSelect();
        if (first != null)
            first.traceSelect();
        if (down != null) {
            down.traceSelect();
            up.traceSelect();
        }
        if (resolve != null)
            resolve.traceSelect();
    }

    private static void select(List<Geometry> draws) {
        for (var draw : draws) {
            draw.program.traceSelect();
            for (var texture : draw.textures)
                texture.image.traceSelect();
        }
    }

    private static void select(Chain chain) {
        for (var screen : chain.screens) {
            for (var pass : screen.passes)
                pass.program.traceSelect();
            for (var texture : screen.textures)
                texture.image.traceSelect();
        }
        if (chain.uber != null)
            chain.uber.traceSelect();
    }

    boolean drawsInA() {
        return !direct.isEmpty() || !weighted.isEmpty() || contours != null || !masks.isEmpty() || !beforeHand.empty();
    }
}
