package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.client.entity.EffectSessionState;
import com.elfmcys.ysm.client.entity.EffectSettings;
import com.elfmcys.ysm.client.entity.EffectSnapshot;
import com.elfmcys.ysm.client.entity.TestEffectSettings;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.TestExpressionModules;
import com.elfmcys.ysm.expression.host.EventArguments;
import com.elfmcys.ysm.expression.host.ExecutionFailure;
import com.elfmcys.ysm.expression.host.TestComponentHolders;
import com.elfmcys.ysm.expression.host.builtin.EffectBuiltinsMolangBindings;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.geckolib3.core.processor.AnimationProcessor;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoBone;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.storage.TestPreviews;
import com.elfmcys.ysm.testutil.DerivedStorageTestScope;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import dev.semaweave.RoamingRole;
import dev.semaweave.ValueContractException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import net.minecraft.world.entity.Entity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.elfmcys.ysm.model.resource.client.render.EffectTargetIntegrationTest.effectsBinding;
import static com.elfmcys.ysm.model.resource.client.render.PhysicsProgramBindingTest.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
@ExtendWith({NativeLibraryExtension.class, DerivedStorageTestScope.class})
class SamplingEffectTargetIntegrationTest {
    @TempDir
    Path root;

    @BeforeAll
    static void initializeHost() {
        RenderTargetPreparationFixture.initializeHost();
    }

    static Path raw(Path root) throws Exception {
        var raw = Files.createDirectory(root.resolve("raw"));
        Files.writeString(raw.resolve("ysm.json"), """
            {"files":{"player":{"model":{"main":"geo.json","arm":"geo.json"},
                "texture":["skin.png"],"effects":"effects.json"}}}
            """);
        Files.writeString(raw.resolve("geo.json"), """
            {"minecraft:geometry":[{"bones":[{"name":"base"}]}]}
            """);
        try (var skin = TestPreviews.blank()) {
            Files.write(raw.resolve("skin.png"), skin.bytes());
        }
        return raw;
    }

    private RenderTargetPreparationFixture fixture(String active, String parameters, String sync) throws Exception {
        var raw = raw(root);
        Files.writeString(raw.resolve("effects.json"), active.isEmpty() ? "{\"effects\":[]}" : """
            {"effects":[{"name":"hit","active":"%s","geometry":{"bones":["base"],
             "route":"OVERLAY","fragment":"hit.frag","parameters":[%s]}}]}
            """.formatted(active, parameters));
        Files.writeString(raw.resolve("hit.frag"), "void ysm_fragment(out vec4 a){a=vec4(1);}");
        if (!sync.isEmpty())
            Files.writeString(Files.createDirectory(raw.resolve("functions")).resolve("@sync.molang"), sync);
        try (var dir = new Directory(raw)) {
            var path =
                ModelParser.compile(dir, root.resolve("staging"), DefaultAnimationFilter.keepAll()).stagedContainer();
            Files.copy(path, root.resolve("sample.mxc"));
        }
        return new RenderTargetPreparationFixture(root);
    }

    private static final class Session implements AutoCloseable {
        final EntityExpressionRuntime runtime = new EntityExpressionRuntime();
        final EffectSessionState state;
        final AnimationProcessor<Entity> processor = new AnimationProcessor<>(null) {
            @Override
            public void dispatchSync(EventArguments args, TraceContext trace) {
                runtime.action(INPUTS, evaluation -> {
                    evaluation.dispatchSync(args, trace);
                    return null;
                });
            }
        };

        Session(ModelRenderTarget target) {
            var owner = TestComponentHolders.owner(null);
            var bone = target.playerResources().defaultVariant().mainModel().sortedBones().get(0);
            TestComponentHolders.setNamedBone(owner,
                new AnimatedGeoBone(bone, new float[AnimatedGeoModel.BONE_ATTRIBUTE_COUNT], 0));
            var scope = TestComponentHolders.linkageScope(owner);
            runtime.replace(target.animationStore(), scope, RoamingRole.PRODUCER);
            state = new EffectSessionState(target.effects(), true, 1);
            scope.exact(EffectBuiltinsMolangBindings.class).orElseThrow().provider().bindEffects(state);
            state.configure(EffectSettings.defaults(true), true);
        }

        float read(String name) {
            var roaming = runtime.roamingState().orElseThrow();
            return roaming.read((short)roaming.fieldNames().indexOf(name));
        }

        EffectSnapshot sample(double time, int events) {
            runtime.update(INPUTS, evaluation -> {
                for (int i = 1; i <= events; i++)
                    runtime.enqueueLocalSync(EventArguments.sync(i), processor, RuntimeTrace.client().context(), null);
                state.sample(evaluation, time, time, 0, 0);
                return null;
            });
            state.commit();
            return state.snapshot();
        }

        @Override
        public void close() {
            runtime.close();
        }
    }

    private static ResourceLease acquire(RenderTargetPreparationFixture fixture) throws Exception {
        return fixture.acquire(fixture.open("sample"), "skin", ModelResourcePurpose.FULL, fixture.loader.bakeProfile(),
            false, effectsBinding(fixture));
    }

    @Test
    void elapsedSecondsAreIndependentOfSamplingFrequency() throws Exception {
        var fields = """
            {"name":"clock","type":"VEC4","dynamic":["ysm.fx_age()","ysm.fx_age()==595?1:0",
                "ysm.fx_duration()","ysm.fx_progress()"]},
            {"name":"latched","type":"FLOAT","startup":"r.starts=r.starts+1;return r.starts;"}
            """;
        try (var fixture = fixture("r.steps=r.steps+1;return r.hide==0;", fields, "")) {
            PhysicsTargetIntegrationTest.publishDefaults(fixture);
            try (var lease = acquire(fixture); var dense = new Session(fixture.ready(lease));
                var sparse = new Session(fixture.ready(lease))) {
                for (var run : new Session[] {dense, sparse}) {
                    run.state.pulse("hit", 600, .5f, 0, 0, 0);
                    assertEquals(2, run.sample(0, 0).instances().size());
                }
                for (int tick = 1; tick <= 72000; tick++) {
                    var sampled = dense.sample(tick / 20.0, 0);
                    if (tick != 11900 && tick != 12000 && tick != 72000)
                        continue;
                    var skipped = sparse.sample(tick / 20.0, 0);
                    assertEquals(tick < 12000 ? 2 : 1, skipped.instances().size());
                    assertEquals(skipped.instances().size(), sampled.instances().size());
                    for (int i = 0; i < sampled.instances().size(); i++) {
                        var continuous = sampled.instances().get(i);
                        var sparseInstance = skipped.instances().get(i);
                        assertEquals(tick / 20f, sparseInstance.age());
                        assertEquals(sparseInstance.age(), continuous.age());
                        assertEquals(tick / 20f, Float.intBitsToFloat(continuous.parameters()[0]));
                        assertEquals(tick == 11900 ? 1f : 0f, Float.intBitsToFloat(continuous.parameters()[1]));
                        assertArrayEquals(continuous.parameters(), sparseInstance.parameters());
                        assertEquals(i == 0 ? 0f : 600f, Float.intBitsToFloat(continuous.parameters()[2]));
                        assertEquals(i == 0 ? 0f : 595f / 600f, Float.intBitsToFloat(continuous.parameters()[3]));
                        assertSame(sampled, dense.state.snapshot());
                    }
                }
                assertEquals(4, sparse.read("steps"));
                assertEquals(2, sparse.read("starts"));
                var roaming = sparse.runtime.roamingState().orElseThrow();
                var hide = (short)roaming.fieldNames().indexOf("hide");
                roaming.write(hide, 1);
                assertTrue(sparse.sample(3601, 0).instances().isEmpty());
                roaming.write(hide, 0);
                var reentered = sparse.sample(3602, 0).instances().get(0);
                assertEquals(0, reentered.age());
                assertEquals(3602, reentered.startupX());
                assertEquals(3, sparse.read("starts"));
            }
        }
    }

    @Test
    void lateEventsShareOneQueueAndOnlyAdmittedPulsesExecuteParameters() throws Exception {
        var fields = """
            {"name":"latched","type":"FLOAT","startup":"r.starts=r.starts+1;return ysm.fx_arg(0);"},
            {"name":"step","type":"FLOAT","dynamic":"r.calls=r.calls+1;return r.calls;"}
            """;
        var sync = "r.events=r.events+1;ysm.fx_pulse('hit',1,args[0]);";
        try (var fixture = fixture("0", fields, sync)) {
            PhysicsTargetIntegrationTest.publishDefaults(fixture);
            try (var lease = acquire(fixture); var run = new Session(fixture.ready(lease))) {
                assertTrue(run.sample(0, 33).instances().isEmpty());
                assertEquals(33, run.read("events"));
                assertEquals(0, run.read("starts"));
                var first = run.sample(1, 0);
                assertEquals(16, first.instances().size());
                for (int i = 0; i < 16; i++) {
                    var instance = first.instances().get(i);
                    assertEquals(i + 1, Float.intBitsToFloat(instance.parameters()[0]));
                    assertEquals(i + 1, Float.intBitsToFloat(instance.parameters()[1]));
                }
                assertTrue(run.sample(2, 1).instances().isEmpty());
                assertEquals(16, run.read("starts"));
                assertEquals(16, run.read("calls"));
                assertEquals(1, run.sample(3, 0).instances().size());
                assertEquals(17, run.read("starts"));
            }
        }
    }

    @Test
    void revokingCameraBeforeDrainExposesThePendingLimitAcrossSyncEvents() throws Exception {
        var fields = """
            {"name":"latched","type":"FLOAT","startup":"r.starts=r.starts+1;return ysm.fx_arg(0);"},
            {"name":"step","type":"FLOAT","dynamic":"r.calls=r.calls+1;return r.calls;"}
            """;
        var sync = """
            r.events=r.events+1;
            args[0]<=31 ? ysm.camera_pulse('flash',1,1) : ysm.fx_pulse('hit',1,args[0]);
            """;
        try (var fixture = fixture("0", fields, sync)) {
            PhysicsTargetIntegrationTest.publishDefaults(fixture);
            try (var lease = acquire(fixture)) {
                for (boolean revoke : new boolean[] {false, true}) {
                    try (var run = new Session(fixture.ready(lease))) {
                        var initial = run.sample(0, 33);
                        assertTrue(initial.instances().isEmpty());
                        assertNull(initial.camera());
                        assertEquals(33, run.read("events"));
                        if (revoke)
                            run.state.configure(TestEffectSettings.withoutCamera(), true);
                        var first = run.sample(1, 0);
                        if (revoke) {
                            assertNull(first.camera());
                            assertEquals(1, first.instances().size());
                            var hit = first.instances().get(0);
                            assertEquals(32, hit.arg(0));
                            assertEquals(32, Float.intBitsToFloat(hit.parameters()[0]));
                        } else {
                            assertEquals(1, first.camera().weight(EffectSnapshot.Channel.FLASH));
                            assertTrue(first.instances().isEmpty());
                        }
                        var next = run.sample(2, 0);
                        assertTrue(next.instances().isEmpty());
                        assertNull(next.camera());
                        assertEquals(revoke ? 1 : 0, run.read("starts"));
                        assertEquals(revoke ? 1 : 0, run.read("calls"));
                    }
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "0", ""})
    void boneWritesFromLocalSyncWaitForTheFollowingSample(String active) throws Exception {
        var sync = "ysm.bone_bloom('base',0);ysm.bone_distortion('base',4);";
        try (var fixture = fixture(active, "", sync)) {
            PhysicsTargetIntegrationTest.publishDefaults(fixture);
            for (boolean previous : new boolean[] {false, true}) {
                try (var lease = acquire(fixture); var run = new Session(fixture.ready(lease))) {
                    if (previous) {
                        run.state.bloom(0, 2, 1, 1, 1);
                        run.state.distortion(0, 3);
                    }
                    var first = run.sample(0, 1);
                    assertEquals(active.equals("1") ? 1 : 0, first.instances().size());
                    run.state.configure(TestEffectSettings.withoutCamera(), true);
                    for (var sample : new EffectSnapshot[] {first, run.state.snapshot()}) {
                        assertArrayEquals(previous ? new float[] {1, 1, 1, 2} : null, sample.bloomRgbi());
                        assertArrayEquals(previous ? new float[] {3} : null, sample.distortionMultiplier());
                    }
                    var second = run.sample(1, 0);
                    assertEquals(0, second.bloomRgbi()[3]);
                    assertEquals(4, second.distortionMultiplier()[0]);
                    run.state.configure(EffectSettings.defaults(true), false);
                    run.state.configure(EffectSettings.defaults(true), true);
                    assertNull(run.state.snapshot());
                    var resumed = run.sample(2, 0);
                    assertNull(resumed.bloomRgbi());
                    assertNull(resumed.distortionMultiplier());
                }
            }
        }
    }

    @Test
    void returnedNonFiniteComponentsUseTheirOwnTypedDefaults() throws Exception {
        var fields = """
            {"name":"mixed","type":"VEC4","default":[10,20,30,40],"dynamic":["1","2","3","4"]},
            {"name":"integer","type":"INT","default":16777217,"dynamic":"5"}
            """;
        try (var fixture = fixture("0", fields, "")) {
            PhysicsTargetIntegrationTest.publishDefaults(fixture);
            try (var lease = acquire(fixture)) {
                var target = fixture.ready(lease);
                var module = TestExpressionModules.withFloatResults(target.animationStore(), 7, 8, 9, 10, -3.5f,
                    Float.POSITIVE_INFINITY, -8, Float.NaN, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY);
                try (var store = TestExpressionModules.store(module, Map.of());
                    var runtime = new EntityExpressionRuntime()) {
                    runtime.replace(store, TestComponentHolders.linkageScope(), RoamingRole.PRODUCER);
                    var state = new EffectSessionState(target.effects(), true, 1);
                    state.configure(EffectSettings.defaults(true), true);
                    state.pulse("hit", 2, 0, 0, 0, 0);
                    for (int i = 0; i < 2; i++) {
                        int time = i;
                        runtime.update(INPUTS, evaluation -> {
                            state.sample(evaluation, time, 0, 0, 0);
                            return null;
                        });
                        state.commit();
                        var words = state.snapshot().instances().get(0).parameters();
                        var expected = i == 0 ? new float[] {7, 8, 9, 10} : new float[] {10, -8, 30, 40};
                        for (int j = 0; j < 4; j++)
                            assertEquals(expected[j], Float.intBitsToFloat(words[j]));
                        assertEquals(i == 0 ? -3 : 16777217, words[4]);
                    }
                }
            }
        }
    }

    @Test
    void thrownOverflowAbortsTheSampleWithoutReplacingTheLastCommit() throws Exception {
        var fields = """
            {"name":"value","type":"FLOAT","default":42,
             "dynamic":"r.huge=100000000000000000000;return ysm.fx_age()>=1?r.huge*r.huge:7;"}
            """;
        try (var fixture = fixture("1", fields, "")) {
            PhysicsTargetIntegrationTest.publishDefaults(fixture);
            try (var lease = acquire(fixture); var run = new Session(fixture.ready(lease))) {
                var first = run.sample(0, 0);
                assertEquals(7, Float.intBitsToFloat(first.instances().get(0).parameters()[0]));
                var failure = assertThrows(ExecutionFailure.class, () -> run.sample(1, 0));
                assertEquals(ExecutionFailure.Reason.INSTANCE_EXECUTION, failure.reason());
                assertInstanceOf(ValueContractException.class, failure.getCause());
                assertSame(first, run.state.snapshot());
            }
        }
    }
}
