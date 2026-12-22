package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.client.entity.EffectPresentationChecks;
import com.elfmcys.ysm.client.entity.EffectSessionState;
import com.elfmcys.ysm.client.entity.EffectSettings;
import com.elfmcys.ysm.client.entity.EffectSnapshot;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.ExpressionArtifactStore.Source;
import com.elfmcys.ysm.expression.host.ExpressionBinding;
import com.elfmcys.ysm.expression.host.ExecutionFailure;
import com.elfmcys.ysm.expression.host.TestComponentHolders;
import com.elfmcys.ysm.expression.host.builtin.EffectBuiltinsMolangBindings;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelExporter;
import com.elfmcys.ysm.model.domain.PublicFailure;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.storage.TestPreviews;
import com.elfmcys.ysm.natives.NativeShaderValidator;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectParameterType;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectsModelProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.PropertiesProto;
import com.elfmcys.ysm.testutil.DerivedStorageTestScope;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import dev.semaweave.RoamingRole;
import dev.semaweave.compilation.BindingPlan;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import static com.elfmcys.ysm.model.resource.client.render.PhysicsProgramBindingTest.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
@ExtendWith({NativeLibraryExtension.class, DerivedStorageTestScope.class})
class EffectTargetIntegrationTest {
    @TempDir
    Path root;

    @BeforeAll
    static void initializeHost() {
        RenderTargetPreparationFixture.initializeHost();
    }

    private Path compile() throws Exception {
        var raw = Files.createDirectory(root.resolve("raw"));
        Files.writeString(raw.resolve("ysm.json"), """
            {"files":{"player":{"model":{"main":"geo.json","arm":"geo.json"},
                "texture":["skin.png"],"effects":"effects.json"}}}
            """);
        Files.writeString(raw.resolve("geo.json"), """
            {"minecraft:geometry":[{"bones":[{"name":"child","parent":"base"},{"name":"base"}]}]}
            """);
        Files.writeString(raw.resolve("effects.json"), """
            {"bone_groups":{"child":255},"effects":[
              {"name":"hit","active":"ysm.fx_pulse('hit',7);return 1;","geometry":{
                 "bones":["child"],"hide_base":true,"route":"OVERLAY_AND_EMISSION","blend":"WEIGHTED_OIT",
                 "fragment":"hit.frag","parameters":[
                   {"name":"start","type":"VEC3","startup":["v.power","ysm.fx_arg(0)","r.only_startup"]},
                   {"name":"exactInt","type":"INT","default":16777217},
                   {"name":"clockValues","type":"VEC4",
                    "dynamic":["ysm.fx_age()","ysm.fx_duration()","ysm.fx_progress()","v.power"]},
                   {"name":"signedValue","type":"INT","dynamic":"-2.9"},
                   {"name":"flag","type":"BOOL","default":true,"dynamic":"null"},
                   {"name":"limit","type":"INT","dynamic":"3000000000"},
                   {"name":"floorValue","type":"INT","dynamic":"-3000000000"}]}},
              {"name":"extra","geometry":{"bones":["base"],"route":"OVERLAY","blend":"WEIGHTED_OIT",
                "fragment":"other.frag"}}]}
            """);
        var functions = Files.createDirectory(raw.resolve("functions"));
        Files.writeString(functions.resolve("@player_update.molang"),
            "v.power=1;ysm.fx_pulse('hit',2,v.power*0.5);v.power=2;");
        Files.writeString(raw.resolve("hit.frag"),
            "void ysm_fragment(out vec4 a, out vec3 b){a=vec4(start,1);b=clockValues.xyz;}");
        Files.writeString(raw.resolve("other.frag"), "void ysm_fragment(out vec4 a){a=vec4(1);}");
        try (var skin = TestPreviews.blank()) {
            Files.write(raw.resolve("skin.png"), skin.bytes());
            Files.write(raw.resolve("skin_e.png"), skin.bytes());
        }
        try (var source = new Directory(raw)) {
            return ModelParser.compile(source, root.resolve("staging"), DefaultAnimationFilter.keepAll())
                .stagedContainer();
        }
    }

    private RenderTargetPreparationFixture fixture(String name) throws Exception {
        var fixture =
            new RenderTargetPreparationFixture(Files.createDirectory(root.resolve(name)), root.resolve("cache"));
        PhysicsTargetIntegrationTest.publishDefaults(fixture);
        return fixture;
    }

    @Test
    void rawExportReopenAndDiskBindUseTheSamePlan() throws Exception {
        var raw = compile();
        try (var fixture = fixture("first")) {
            var compiled = copy(fixture, raw);
            run(fixture, compiled, Source.COLD);
            try (var preview = TestPreviews.blank()) {
                ModelExporter.export(compiled, preview, fixture.root.resolve("export.mxc"), null);
            }
            Files.move(root.resolve("raw"), root.resolve("moved"));
            run(fixture, fixture.open("export"), Source.COLD);
            DerivedStorageTestScope.drain();
        }
        try (var fixture = fixture("second")) {
            run(fixture, copy(fixture, root.resolve("first/export.mxc")), Source.DISK);
        }
    }

    private static void run(RenderTargetPreparationFixture fixture, ManagedContainer input, Source source)
        throws Exception {
        var definition = input.view().getPlayer().readDefinition(() -> false, input.chunks());
        var effect = definition.effectsUnsafe().effects().get(0);
        assertEquals(1, effect.activeUnsafe().format());
        assertTrue(effect.activeUnsafe().hasBytecode());
        assertEquals(0, effect.geometry().fragment().orElseThrow());
        for (var field : effect.geometry().parameters())
            for (var program : field.programs()) {
                assertEquals(1, program.format());
                assertTrue(program.hasBytecode());
            }
        var binding = effectsBinding(fixture);
        try (
            var lease =
                fixture.acquire(input, "skin", ModelResourcePurpose.FULL, fixture.loader.bakeProfile(), false, binding);
            var runtime = new EntityExpressionRuntime()) {
            var target = fixture.ready(lease);
            assertEquals(source, target.animationStore().source());
            assertEquals(List.of("only_startup"), target.animationStore().roamingFields());
            assertFalse(target.armAnimationStore().roamingFields().contains("only_startup"));
            checkTarget(target);
            var scope = TestComponentHolders.linkageScope();
            runtime.replace(target.animationStore(), scope, RoamingRole.PRODUCER);
            var state = new EffectSessionState(target.effects(), true, 2);
            var provider = scope.exact(EffectBuiltinsMolangBindings.class).orElseThrow().provider();
            provider.bindEffects(state);
            state.configure(EffectSettings.defaults(true), true);
            runtime.update(INPUTS, evaluation -> {
                evaluation.dispatchPlayerUpdate(true);
                state.sample(evaluation, 2, 100001.125, 4, 2);
                return null;
            });
            state.commit();
            var instances = state.snapshot().instances();
            assertEquals(2, instances.size());
            assertEquals(0, instances.get(0).duration());
            assertEquals(0, instances.get(0).parameters()[1]);
            var pulse = instances.get(1);
            assertEquals(2, pulse.duration());
            assertEquals(.5f, pulse.arg(0));
            assertArrayEquals(new int[] {bits(2), bits(.5f), 0, 16777217, 0, bits(2), 0, bits(2), -2, 0,
                Integer.MAX_VALUE, Integer.MIN_VALUE}, pulse.parameters());
            runtime.update(INPUTS, evaluation -> {
                state.sample(evaluation, 3, 5, 0, 0);
                return null;
            });
            state.commit();
            var advanced = state.snapshot().instances().get(1);
            assertEquals(100001.125, advanced.startupX());
            assertEquals(bits(1), advanced.parameters()[4]);
            assertEquals(bits(.5f), advanced.parameters()[6]);
            assertEquals(0, pulse.parameters()[4]);
            assertEquals(0, state.age());
            state.configure(EffectSettings.defaults(false), true);
            assertNull(state.snapshot());
        }
    }

    static ExpressionBinding effectsBinding(RenderTargetPreparationFixture fixture) {
        // The effect session and named bones are supplied by the owner scope without a live Minecraft subject.
        var original = fixture.host.expressionBinding();
        var plan = original.bindingPlan();
        var builder = BindingPlan.builder().subjectAccessor(plan.subjectAccessor().orElseThrow())
            .rootContextAccessor(plan.rootContextAccessor().orElseThrow())
            .rootBindingAccessor(plan.rootBindingAccessor().orElseThrow());
        for (var builtin : fixture.host.builtins()) {
            var guard = plan.guard(builtin.binding()).orElseThrow();
            var id = builtin.stableId();
            var subject = id.startsWith("ysm:fx_") || id.equals("ysm:bone_bloom") || id.equals("ysm:bone_distortion")
                || id.equals("ysm:camera_pulse") ? null : guard.subject().orElseThrow();
            builder.guard(builtin.binding(), guard.direct(), guard.effect(), subject, guard.scope());
        }
        return new ExpressionBinding(original.environment(), builder.build());
    }

    private static int bits(float value) {
        return Float.floatToRawIntBits(value);
    }

    private static ProgramProto expression(String source) throws Exception {
        return function("expression", source).body();
    }

    @Test
    void remoteSamplesAdvanceOnceAcrossGapsAndUnwindNestedCallsOnFailure() throws Exception {
        var raw = compile();
        try (var fixture = fixture("sampling")) {
            var input = copy(fixture, raw);
            var data = input.view().getPlayer().readDefinition(() -> false, input.chunks());
            var model = data.effectsUnsafe();
            var hit = model.effects().get(0);
            var fields = hit.geometry().parameters();
            var start = fields.get(0).toBuilder().clearPrograms().addPrograms(expression("fn.nested()"),
                expression("r.starts=r.starts+1;return r.starts;"), expression("ysm.fx_duration()")).build();
            var clock = fields.get(2).toBuilder().clearPrograms()
                .addPrograms(expression("r.calls=r.calls+1;return r.calls;"), expression("ysm.fx_age()"),
                    expression("fn.nested()"), expression("r.steps==5 && ysm.fx_duration()>0 ? 1/0 : 1"))
                .build();
            var geometry =
                hit.geometry().toBuilder().clearParameters().addParameters(start, fields.get(1), clock).build();
            var changed = hit.toBuilder().setGeometry(geometry)
                .setActive(expression("r.steps=r.steps+1;return r.steps!=3 && ysm.fx_duration()==0;")).build();
            var definition = model.toBuilder().clearEffects().addEffects(changed, model.effects().get(1)).build();
            var strings = StringDataProto.newBuilder()
                .addUserFunctions(function("nested", "ysm.fx_pulse('hit',fn.forbidden());return ysm.fx_arg(0);"),
                    function("forbidden", "r.forbidden=r.forbidden+1;return 1;"))
                .build();
            var source =
                fixture.write("remote", data.withEffects(definition), List.of("calls", "forbidden", "starts", "steps"),
                    strings, PropertiesProto.newBuilder().setOriginVer("3.0.0").build());
            var binding = effectsBinding(fixture);
            var profile = fixture.loader.bakeProfile();
            try (var lease = fixture.acquire(source, "main", ModelResourcePurpose.FULL, profile, false, binding);
                var other = fixture.acquire(source, "blue", ModelResourcePurpose.FULL, profile, false, binding);
                var runtime = new EntityExpressionRuntime()) {
                var target = fixture.ready(lease);
                var scope = TestComponentHolders.linkageScope();
                runtime.replace(target.animationStore(), scope, RoamingRole.PRODUCER);
                var state = new EffectSessionState(target.effects(), false, 2);
                scope.exact(EffectBuiltinsMolangBindings.class).orElseThrow().provider().bindEffects(state);
                state.configure(EffectSettings.defaults(true), true);
                state.pulse("hit", 10, 9, 0, 0, 0);
                var initial = sample(runtime, state, 0);
                assertEquals(2, initial.size());
                assertEquals(bits(9), initial.get(1).parameters()[0]);
                assertEquals(bits(2), initial.get(1).parameters()[1]);
                var alternate = fixture.ready(other);
                assertTrue(target.isStateCompatible(alternate));
                EffectPresentationChecks.verify(target, alternate);
                state.pulse("hit", 1, 6, 0, 0, 0);
                var next = sample(runtime, state, 4);
                assertEquals(3, next.size());
                assertEquals(bits(3), next.get(0).parameters()[4]);
                // Draw order keeps the old pulse first even though the new pulse evaluated before it.
                assertArrayEquals(new int[] {bits(9), bits(2), bits(10), 16777217, bits(5), bits(4), bits(9), bits(1)},
                    next.get(1).parameters());
                assertEquals(bits(4), next.get(2).parameters()[4]);
                assertEquals(bits(6), next.get(2).parameters()[6]);
                assertEquals(1, sample(runtime, state, 5).size());
                var reset = sample(runtime, state, 6);
                assertEquals(0, reset.get(0).age());
                assertEquals(bits(4), reset.get(0).parameters()[1]);
                assertEquals(bits(8), reset.get(1).parameters()[4]);
                var roaming = runtime.roamingState().orElseThrow();
                assertEquals(0, roaming.read((short)roaming.fieldNames().indexOf("forbidden")));
                var previous = state.snapshot();
                var failure = assertThrows(ExecutionFailure.class, () -> sample(runtime, state, 7));
                assertEquals(ExecutionFailure.Reason.INSTANCE_EXECUTION, failure.reason());
                assertSame(previous, state.snapshot());
                assertEquals(0, state.age());
                assertEquals(0, state.arg(0));
                assertEquals(0, state.duration());
            }
        }
    }

    private static List<EffectSnapshot.Instance> sample(EntityExpressionRuntime runtime, EffectSessionState state,
        double time) {
        runtime.update(INPUTS, evaluation -> {
            state.sample(evaluation, time, time, 0, 0);
            return null;
        });
        state.commit();
        return state.snapshot().instances();
    }

    private static void checkTarget(ModelRenderTarget target) {
        assertTrue(target.hasEmissive());
        var plan = target.effects().plan();
        assertEquals(List.of(1), plan.entries().get(0).boneSlots());
        assertEquals(1, plan.bones().get(0).originalIndex());
        assertEquals(255, plan.bones().get(1).groupId());
        assertTrue(plan.bones().get(1).hideBase());
        var pass = plan.entries().get(0).passes().get(0);
        assertEquals("hit.frag", pass.fragmentPath());
        assertEquals(4, pass.prepared().programs().size());
        assertEquals(2, plan.entries().get(1).passes().get(0).prepared().programs().size());
        assertEquals(List.of(0, 12, 16, 32, 36, 40, 44), pass.prepared().offsets());
    }

    @Test
    void badContainerPassesManifestOnlyAndCannotReplaceAnExport() throws Exception {
        var raw = compile();
        try (var fixture = fixture("bad"); var preview = TestPreviews.blank()) {
            var compiled = copy(fixture, raw);
            var data = compiled.view().getPlayer().readDefinition(() -> false, compiled.chunks());
            var model = data.effectsUnsafe();
            var effect = model.effects().get(0);
            var forged = effect.withActive(ProgramProto.newBuilder().setFormat(0).setSource("1").build());
            var badSource = model.toBuilder().clearEffects().addEffects(forged, model.effects().get(1)).build();
            var source = fixture.write("source", data.withEffects(badSource), List.of("only_startup"));
            assertThrows(IOException.class,
                () -> source.view().getPlayer().readDefinition(() -> false, source.chunks()));

            var invalid = model.shaderSnippets().get(0).withPath("fx/fault.frag").withSource(ByteBuffer.wrap(
                "// 1\n// 2\nvoid ysm_fragment(out vec4 a,out vec3 b){b=missing;}".getBytes(StandardCharsets.UTF_8)));
            var bad = model.toBuilder().clearShaderSnippets().addShaderSnippets(invalid, model.shaderSnippets().get(1))
                .build();
            var input = fixture.write("broken", data.withEffects(bad), List.of("only_startup"));
            var output = Files.writeString(root.resolve("old.mxc"), "preserve");
            var error = assertThrows(IOException.class, () -> ModelExporter.export(input, preview, output, null));
            assertTrue(PublicFailure.summary(error).contains("player/hit WBOIT_3ATT FRAGMENT fx/fault.frag:3"),
                error::toString);
            assertEquals("preserve", Files.readString(output));

            var noFields = fixture.write("missing", data, List.of());
            for (var purpose : ModelResourcePurpose.values())
                try (var lease = fixture.acquire(noFields, "main", purpose, fixture.loader.bakeProfile(), false)) {
                    assertInstanceOf(AcquireResult.Failed.class, fixture.complete(lease));
                }
        }
    }
}
