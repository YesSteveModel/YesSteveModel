package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.config.ClientConfig.OculusBloomMode;
import com.elfmcys.ysm.expression.host.builtin.EffectBuiltins;
import com.elfmcys.ysm.format.schema.model.effects.EffectPlan;
import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import com.elfmcys.ysm.model.resource.client.render.EffectParameterPlan;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BuiltinDistortionSpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.CustomGeometrySpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.CustomScreenSpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectDefinitionProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectRoute;
import java.util.List;
import org.junit.jupiter.api.Test;

import static com.elfmcys.ysm.client.entity.EffectSettings.*;
import static com.elfmcys.ysm.client.entity.EffectSnapshot.Channel.*;
import static org.junit.jupiter.api.Assertions.*;

class EffectSessionStateTest {
    private static final int ALL = FEATURES | SELF | OTHER | VEHICLE | PROJECTILE;

    // The empty parameter blocks here need no compiler or evaluation. Bound programs run in the loader tests.
    private static EffectPlan.Entry entry(String name, EffectRoute route) {
        var builder = EffectDefinitionProto.newBuilder().setName(name);
        if (name.equals("screen"))
            builder.setScreen(CustomScreenSpecProto.newBuilder().build());
        else if (name.equals("flow"))
            builder.setDistortion(BuiltinDistortionSpecProto.newBuilder().build());
        else
            builder.setGeometry(CustomGeometrySpecProto.newBuilder().setRoute(route).build());
        return new EffectPlan.Entry(builder.build(), List.of(), List.of(), null);
    }

    private static EffectSessionState session(int subject) {
        var plan = EffectParameterPlan.bind(
            new EffectPlan(List.of(),
                List.of(entry("hit", EffectRoute.OVERLAY), entry("screen", null), entry("flow", null),
                    entry("both", EffectRoute.OVERLAY_AND_EMISSION), entry("light", EffectRoute.EMISSION)),
                List.of()),
            null);
        var state = new EffectSessionState(plan, subject, 2);
        state.configure(defaults(true), true);
        return state;
    }

    private static EffectSnapshot advance(EffectSessionState state, double time) {
        state.sample(null, time, 100000.001 + time, -4, -100000.001);
        state.commit();
        return state.snapshot();
    }

    private static EffectSettings change(EffectSettings previous, int mask) {
        return new EffectSettings(previous, mask, false, false, OculusBloomMode.ALWAYS, 1, 4, 1);
    }

    @Test
    void capturesFiniteValuesAtTheCallSiteAndNeverReordersNewerPulsesAcrossDeclarations() {
        var state = session(SELF);
        var api = new EffectBuiltins(null);
        api.bindEffects(state);
        state.actions(false);
        api.fxPulse(null, 2, "hit", 2, 5, 0, 0, 0);
        api.cameraFx(null, 2, "flash", 1, 0, 0, 0);
        state.actions(true);
        api.fxPulse(null, 6, "both", 999, .5f, Float.NaN, Float.POSITIVE_INFINITY, -8);
        api.fxPulse(null, 3, "hit", 2, 1, 0, 0, 0);
        state.sample(null, 0, 100000.001, 0, -100000.001);
        // A sync drained after the sampling point belongs to the following eligible sample.
        api.fxPulse(null, 3, "hit", .5f, 2, 0, 0, 0);
        assertNull(state.snapshot());
        state.commit();
        var first = state.snapshot();
        assertNull(first.camera());
        assertEquals(2, first.instances().size());
        var both = first.instances().get(1);
        assertEquals(600, both.duration());
        assertEquals(0, both.age());
        assertEquals(.5f, both.arg(0));
        assertEquals(0, both.arg(1));
        assertEquals(0, both.arg(2));
        assertEquals(-8, both.arg(3));
        assertEquals(0, both.arg(-1));
        assertEquals(0, both.arg(4));
        var second = advance(state, 1);
        assertEquals(3, second.instances().size());
        assertEquals(1, second.instances().get(0).arg(0));
        assertEquals(.5f, second.instances().get(0).progress());
        assertEquals(100000.001, second.instances().get(0).startupX());
        assertEquals(2, second.instances().get(1).arg(0));
        assertEquals(0, second.instances().get(1).age());
        assertEquals(100001.001, second.instances().get(1).startupX());
        assertEquals(3, second.instances().get(2).index());
        assertEquals(0, both.age());
        state.sample(null, 1.25, 0, 0, 0);
        state.discard();
        assertSame(second, state.snapshot());
        assertEquals(1, advance(state, 2).instances().size());
        assertTrue(advance(state, 800).instances().isEmpty());
        assertEquals(0, api.fxAge(null));
        assertEquals(0, api.fxDuration(null));
        assertEquals(0, api.fxArg(null, 0));
        assertEquals(0, api.fxProgress(null));
    }

    @Test
    void nonAdvancingClockCannotRejuvenateEitherPulseKind() {
        var state = session(SELF);
        state.pulse("hit", 2, 0, 0, 0, 0);
        state.cameraPulse("flash", 2, 1, 0, 0, 0);
        advance(state, 3);
        advance(state, 4);
        var previous = advance(state, 3.5);
        assertEquals(1, previous.instances().get(0).age());
        assertEquals(.25f, previous.camera().weight(FLASH));
        var expired = advance(state, 4.5);
        assertTrue(expired.instances().isEmpty());
        assertNull(expired.camera());
    }

    @Test
    void limitsAreSharedAndExcessDoesNotRollOver() {
        var state = session(SELF);
        for (int i = 0; i < 35; i++) {
            state.pulse("missing", 1, i, 0, 0, 0);
            state.pulse("hit", 0, i, 0, 0, 0);
            state.pulse("hit", Float.POSITIVE_INFINITY, i, 0, 0, 0);
            state.cameraPulse("flash", 1, 0, 0, 0, 0);
            state.cameraPulse("unknown", 1, 1, 0, 0, 0);
        }
        state.cameraPulse("flash", 1, 1, 0, 0, 0);
        for (int i = 0; i < 32; i++)
            state.pulse("hit", 1, i, 0, 0, 0);
        var first = advance(state, 0);
        assertEquals(1, first.camera().weight(FLASH));
        assertEquals(15, first.instances().size());
        assertEquals(14, first.instances().get(14).arg(0));
        state.pulse("hit", 2, 100, 0, 0, 0);
        var next = advance(state, 1);
        assertNull(next.camera());
        assertEquals(1, next.instances().size());
        assertEquals(100, next.instances().get(0).arg(0));

        // Remove 31 requests after filling the queue to distinguish a full FIFO from the live cap alone.
        for (int i = 0; i < 31; i++)
            state.cameraPulse("flash", 1, 1, 0, 0, 0);
        state.pulse("hit", 1, 32, 0, 0, 0);
        state.pulse("hit", 1, 33, 0, 0, 0);
        state.configure(change(defaults(true), ALL & ~CAMERA), true);
        var drained = advance(state, 3);
        assertEquals(1, drained.instances().size());
        assertEquals(32, drained.instances().get(0).arg(0));
    }

    @Test
    void ranksBeforeCappingAndUsesTheOriginalWriteSequenceForTies() {
        var state = session(SELF);
        state.camera("tint", .25f, 1, 0, 0);
        advance(state, 0);
        advance(state, 1);
        assertEquals(.25f, advance(state, 2).camera().weight(TINT));
        state.cameraPulse("tint", 2, 1, 0, 0, 1);
        advance(state, 3);
        var half = advance(state, 4).camera();
        assertEquals(.25f, half.weight(TINT));
        assertEquals(1, half.blue());
        assertEquals(1, advance(state, 4.5).camera().red());
        state.cameraPulse("tint", 1, .9f, 0, 1, 0);
        state.camera("tint", .8f, 1, 0, 0);
        state.camera("tint", Float.NaN, 1, 0, 1);
        state.camera("tint", -1, 1, 0, 1);
        var high = advance(state, 5);
        var cap = new EffectSettings(defaults(true), ALL, false, false, OculusBloomMode.ALWAYS, 1, 4, .5f);
        state.configure(cap, true);
        assertEquals(.9f, high.camera().weight(TINT));
        assertEquals(.5f, state.snapshot().camera().cappedWeight(TINT.ordinal(), cap.cameraCap()));
        assertEquals(1, state.snapshot().camera().green());
        state.camera("tint", 0, 1, 0, 1);
        assertEquals(1, advance(state, 5.5).camera().green());
        assertNull(advance(state, 6).camera());
        state.cameraPulse("tint", 2, 1, 0, 0, 1);
        state.camera("tint", 1, 1, 0, 0);
        assertEquals(1, advance(state, 7).camera().red());
    }

    @Test
    void allChannelsAndIndividualTintDefaults() {
        var state = session(SELF);
        var api = new EffectBuiltins(null);
        api.bindEffects(state);
        for (var name : List.of("radial_blur", "chromatic_aberration", "vignette", "focus_lines", "desaturate",
            "invert", "tint", "flash"))
            api.cameraFx(null, 2, name, .3f, 0, 0, 0);
        var camera = advance(state, 0).camera();
        for (var channel : EffectSnapshot.Channel.values())
            assertEquals(.3f, camera.weight(channel));
        assertEquals(1, camera.red());
        api.cameraFx(null, 3, "tint", 1, 0, 0, 0);
        camera = advance(state, 1).camera();
        assertEquals(0, camera.red());
        assertEquals(1, camera.green());
        assertEquals(1, camera.blue());
        api.cameraPulse(null, 5, "tint", 1, 2, -3, Float.NaN, 0);
        camera = advance(state, 2).camera();
        assertEquals(0, camera.red());
        assertEquals(1, camera.green());
        assertEquals(1, camera.blue());
    }

    @Test
    void selectiveRevocationSurvivesAnUnobservedOffOnTransition() {
        var state = session(SELF);
        var initial = defaults(true);
        state.configure(initial, true);
        state.bloom(0, 2, 1, .5f, 1);
        state.bloom(0, 1, -1, 0, 0);
        state.distortion(1, 3);
        state.distortion(1, Float.NaN);
        state.pulse("both", 5, 0, 0, 0, 0);
        state.pulse("light", 5, 0, 0, 0, 0);
        state.camera("flash", .5f, 0, 0, 0);
        var first = advance(state, 0);
        assertArrayEquals(new float[] {1, .5f, 1, 2, 0, 0, 0, -1}, first.bloomRgbi());
        assertArrayEquals(new float[] {1, 3}, first.distortionMultiplier());
        state.bloom(0, 0, 1, 1, 1);
        assertEquals(0, advance(state, 1).bloomRgbi()[3]);
        assertEquals(2, first.bloomRgbi()[3]);
        state.cameraPulse("flash", 5, 1, 0, 0, 0);
        state.pulse("light", 5, 0, 0, 0, 0);
        var off = change(initial, ALL & ~(BLOOM | CAMERA));
        var on = change(off, ALL);
        state.configure(on, true);
        assertNull(state.snapshot().camera());
        assertNull(state.snapshot().bloomRgbi());
        assertEquals(1, state.snapshot().instances().size());
        var next = advance(state, 3);
        assertEquals(1, next.instances().size());
        assertEquals(3, next.instances().get(0).age());
        assertNull(next.camera());
        assertEquals(3, next.distortionMultiplier()[1]);
        state.configure(change(on, ALL & ~GEOMETRY), true);
        assertTrue(state.snapshot().instances().isEmpty());
    }

    @Test
    void settingsRefreshCannotPublishLateBoneWrites() {
        for (boolean ordinary : new boolean[] {false, true}) {
            var state = ordinary ? new EffectSessionState(EffectParameterPlan.EMPTY, SELF, 2) : session(SELF);
            var initial = defaults(true);
            state.configure(initial, true);
            if (!ordinary)
                state.pulse("both", 10, 0, 0, 0, 0);
            state.sample(null, 0, 0, 0, 0);
            state.bloom(1, 2, 1, 1, 1);
            state.distortion(1, 4);
            state.commit();
            var refresh = change(initial, ALL & ~CAMERA);
            state.configure(refresh, true);
            assertNull(state.snapshot().bloomRgbi());
            assertNull(state.snapshot().distortionMultiplier());
            assertEquals(ordinary, state.observe(false) == null);
            var first = advance(state, 1);
            assertEquals(2, first.bloomRgbi()[7]);
            assertEquals(4, first.distortionMultiplier()[1]);
            state.sample(null, 2, 0, 0, 0);
            state.bloom(1, 0, 1, 1, 1);
            state.distortion(1, 5);
            state.commit();
            var off = change(refresh, ALL & ~BLOOM);
            state.configure(change(off, ALL), true);
            assertNull(state.snapshot().bloomRgbi());
            assertEquals(4, state.snapshot().distortionMultiplier()[1]);
            var next = advance(state, 3);
            assertNull(next.bloomRgbi());
            if (!ordinary)
                assertEquals(5, next.distortionMultiplier()[1]);
            state.configure(defaults(true), false);
            state.configure(defaults(true), true);
            assertNull(state.snapshot());
            assertNull(advance(state, 4).distortionMultiplier());
        }
    }

    @Test
    void subjectPermissionsAndShaderPackModes() {
        for (int subject : new int[] {OTHER, VEHICLE, PROJECTILE, SELF}) {
            var state = session(subject);
            state.camera("tint", 1, 1, 0, 0);
            state.cameraPulse("flash", 5, 1, 0, 0, 0);
            state.pulse("screen", 5, 0, 0, 0, 0);
            state.pulse("flow", 5, 0, 0, 0, 0);
            var first = advance(state, 0);
            assertEquals(subject == SELF, first.camera() != null);
            assertEquals(subject == SELF ? 2 : 1, first.instances().size());
            state.pulse("flow", 5, 0, 0, 0, 0);
            var hidden = change(defaults(true), ALL & ~subject);
            state.configure(change(hidden, ALL), true);
            assertNull(state.snapshot());
            assertTrue(advance(state, 1).instances().isEmpty());
            state.configure(defaults(true), false);
            state.pulse("flow", 5, 0, 0, 0, 0);
            state.configure(defaults(true), true);
            assertTrue(advance(state, 2).instances().isEmpty());
        }
        for (var mode : OculusBloomMode.values()) {
            var settings = new EffectSettings(null, ALL, true, true, mode, 1, 4, 1);
            assertEquals(switch (mode) {
                case ALWAYS -> 4f;
                case REDUCED -> 3f;
                case OFF_UNDER_SHADERS -> 0f;
            }, Math.min(settings.bloomCap(), settings.bloomScale() * 6f));
        }
    }

    @Test
    void worldSlotAloneDoesNotGrantAnEffectStep() {
        var shadow = new RenderContext(true, true, false, false, false, false, true);
        var hud = new RenderContext(true, false, false, false, true, false, false);
        var world = new PlayerPoses.Request(PlayerPoseSource.WORLD, 1, 0, null);
        var separate = new PlayerPoses.Request(PlayerPoseSource.SHADOW, 1, 0, null);
        try (var poses = new PlayerPoses(null)) {
            assertTrue(poses.begin(separate, true, true).tick);
            assertFalse(separate.carriesWorldUpdate(shadow));
            assertFalse(poses.begin(world, false, true).tick);
            assertTrue(world.carriesWorldUpdate(shadow));
            assertFalse(world.carriesWorldUpdate(hud));
            assertTrue(world.carriesWorldUpdate(RenderContext.levelImmutable()));
        }
    }
}
