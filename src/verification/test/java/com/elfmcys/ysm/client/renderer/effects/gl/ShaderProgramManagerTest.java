package com.elfmcys.ysm.client.renderer.effects.gl;

import static com.elfmcys.ysm.natives.NativeShaderValidator.*;
import static org.junit.jupiter.api.Assertions.*;

import com.elfmcys.ysm.client.renderer.effects.gl.ShaderProgramManager.Key;
import com.elfmcys.ysm.client.renderer.effects.gl.ShaderProgramManager.Status;
import com.elfmcys.ysm.format.schema.model.effects.EffectPlan.Pass;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import com.elfmcys.ysm.proto.mixel.asset.model.data.TempResolution;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class ShaderProgramManagerTest {
    private static Pass pass(int value) {
        var fields = List.of(new Parameter(Type.VEC3, "color"), new Parameter(Type.FLOAT, "alpha"));
        var inputs = new Inputs(false, false, false, 0, List.of(), fields);
        var code = "vec4 ysm_temp_pass(vec2 uv){return vec4(color,alpha)*" + value + ".0;}";
        var request = new Request("player", "layer", Variant.TEMP, inputs, null,
            new Snippet("layer.frag", code.getBytes(StandardCharsets.UTF_8)));
        return new Pass("layer", Variant.TEMP, 0, TempResolution.FULL, null, "layer.frag",
            prepare(List.of(request)).get(0));
    }

    @Test
    void onlyTheLastTargetReturnsAPendingSlotUnderPressure() {
        Runnable settled = () -> fail("Queued programs have no result before dispatch");
        var first = pass(0);
        assertEquals(List.of(new PackedField("color", 0), new PackedField("alpha", 12)),
            first.prepared().program(Variant.TEMP).packedFields());
        try (
            var manager =
                new ShaderProgramManager(null, new EffectPreparation(Runnable::run, new EffectPreparation.Budget()));
            var a = manager.retain(null, Key.of(false, first, Variant.TEMP), first, Variant.TEMP, settled)) {
            assertTrue(a.enqueue());
            for (int i = 1; i < 1024; i++) {
                var next = pass(i);
                var admitted = manager.retain(null, Key.of(false, next, Variant.TEMP), next, Variant.TEMP, settled);
                if (admitted.enqueue())
                    continue;
                var b = manager.retain(null, Key.of(false, first, Variant.TEMP), pass(0), Variant.TEMP, settled);
                a.close();
                assertEquals(Status.PENDING, b.status());
                assertNull(b.pin(null));
                var required = manager.retain(null, Key.of(true, first, Variant.TEMP), first, Variant.TEMP, settled);
                assertFalse(required.enqueue());
                assertFalse(admitted.enqueue());
                b.close();
                assertTrue(admitted.enqueue());
                assertEquals(Status.PENDING, admitted.status());
                manager.reload();
                assertEquals(Status.REVOKED, admitted.status());
                admitted.close();
                try (var builtin = manager.retain(null, Key.of(true, null, Variant.BLOOM_RESOLVE), null,
                    Variant.BLOOM_RESOLVE, settled)) {
                    manager.contextDestroyed();
                    assertEquals(Status.REVOKED, builtin.status());
                }
                return;
            }
            fail("Expected backpressure before exhausting the test corpus");
        }
    }
}
