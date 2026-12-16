package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.ExpressionArtifactStore.Source;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.host.ExecutionFailure;
import com.elfmcys.ysm.expression.host.ExpressionBinding;
import com.elfmcys.ysm.expression.host.InvocationInputs;
import com.elfmcys.ysm.expression.host.TestComponentHolders;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoBone;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelExporter;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.storage.TestPreviews;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSourceProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.data.UserFunctionProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.PropertiesProto;
import com.elfmcys.ysm.testutil.DerivedStorageTestScope;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import dev.semaweave.RoamingRole;
import dev.semaweave.compilation.BindingPlan;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.world.entity.Entity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsObject.BODY;
import static com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
@ExtendWith({NativeLibraryExtension.class, DerivedStorageTestScope.class})
class PhysicsProgramBindingTest {
    static final EntityExpressionRuntime.InvocationInputs INPUTS =
        new EntityExpressionRuntime.InvocationInputs(new InvocationInputs<Entity>() {});
    private static final String NEXT = "r.n=r.n+1;return math.random_integer(r.n,r.n);";

    @TempDir
    Path root;

    @BeforeAll
    static void initializeHost() {
        RenderTargetPreparationFixture.initializeHost();
    }

    private static ResourceLease acquireWithBuiltins(RenderTargetPreparationFixture fixture, ManagedContainer content,
        String texture) {
        // Only these two providers are independent of the Minecraft subject in this fixture. Keep their actual
        // implementations, effects and scopes so a skipped ACTION cannot be explained by a missing subject.
        var original = fixture.host.expressionBinding();
        var plan = original.bindingPlan();
        var builder = BindingPlan.builder().subjectAccessor(plan.subjectAccessor().orElseThrow())
            .rootContextAccessor(plan.rootContextAccessor().orElseThrow())
            .rootBindingAccessor(plan.rootBindingAccessor().orElseThrow());
        for (var builtin : fixture.host.builtins()) {
            var guard = plan.guard(builtin.binding()).orElseThrow();
            var subject = switch (builtin.stableId()) {
                case "math:random_integer", "ysm:bone_glow" -> null;
                default -> guard.subject().orElseThrow();
            };
            builder.guard(builtin.binding(), guard.direct(), guard.effect(), subject, guard.scope());
        }
        var binding = new ExpressionBinding(original.environment(), builder.build());
        return fixture.acquire(content, texture, ModelResourcePurpose.FULL, fixture.loader.bakeProfile(), false,
            binding);
    }

    private static float[] sample(ModelRenderTarget target) {
        try (var runtime = new EntityExpressionRuntime()) {
            GuiSegmentResidencyTest.install(runtime, target.animationStore());
            var plan = target.physics().sample();
            var values = plan.newSample();
            boolean valid = runtime.update(INPUTS, evaluation -> plan.evaluate(evaluation, values));
            assertTrue(valid);
            return values;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void declaredCallsSurviveRawExportAndDiskBinding(boolean separateAxes) throws Exception {
        var query = "\"" + NEXT + "\"";
        var damping = separateAxes ? "[" + String.join(",", query, query, query) + "]" : query;
        var raw = compile("""
            {"joints":[{"body_a":0,"body_b":1,"anchor_position":[0,0,0],
                "rotation_limit":{"type":"CONE","cone_half_angle":30},
                "spring":{"type":"STIFFNESS","linear_damping":%s}}],
             "rigid_bodies":[{"mode":"MODE_1_PHYSICS","shape":{"type":"sphere","radius":0.05},"mass":1,
                "gravity_scale":%s,"active":%s},
                {"mode":"MODE_0_BONE","bone":"P","shape":{"type":"none"}}]}
            """.formatted(damping, query, query));
        var expected = separateAxes ? new float[] {1, 2, 3, 4, 5} : new float[] {1, 2, 3, 3, 3};
        try (var fixture = fixture("first")) {
            var compiled = copy(fixture, raw);
            try (var lease = acquireWithBuiltins(fixture, compiled, "skin")) {
                var target = fixture.ready(lease);
                assertEquals(Source.COLD, target.animationStore().source());
                assertArrayEquals(expected, sample(target));
            }
            try (var preview = TestPreviews.blank()) {
                ModelExporter.export(compiled, preview, fixture.root.resolve("export.mxc"), null);
            }
            Files.move(root.resolve("raw"), root.resolve("moved"));
            try (var lease = acquireWithBuiltins(fixture, fixture.open("export"), "skin")) {
                assertArrayEquals(expected, sample(fixture.ready(lease)));
            }
            DerivedStorageTestScope.drain();
        }
        try (var fixture = fixture("second");
            var lease = acquireWithBuiltins(fixture, copy(fixture, root.resolve("first/export.mxc")), "skin")) {
            var target = fixture.ready(lease);
            assertEquals(Source.DISK, target.animationStore().source());
            assertEquals(List.of("n"), target.animationStore().roamingFields());
            assertFalse(target.armAnimationStore().roamingFields().contains("n"));
            assertArrayEquals(expected, sample(target));
        }
    }

    @Test
    void branchSharesOneMultiplierAndClosedLinkStopsAtTheFirstBadPull() throws Exception {
        var raw = compile("""
            {"chains":[{"root_bone":"F","radius":0.05,
              "gravity":{"curve":[2,4],"multiplier":"%s"}}],
             "chain_links":[{"pairs":[["L","R"]],"active":"r.closed=r.closed+1;return 0;",
              "pull":"r.pulls=r.pulls+1;return r.pulls==1?0:0.5;",
              "spring":"r.springs=r.springs+1;return 0.4;"}]}
            """.formatted(NEXT));
        try (var fixture = fixture("first"); var lease = acquireWithBuiltins(fixture, copy(fixture, raw), "skin");
            var runtime = new EntityExpressionRuntime()) {
            var target = fixture.ready(lease);
            GuiSegmentResidencyTest.install(runtime, target.animationStore());
            var plan = target.physics().sample();
            var values = plan.newSample();
            boolean valid = runtime.update(INPUTS, evaluation -> plan.evaluate(evaluation, values));
            assertFalse(valid);
            assertEquals(1, read(runtime, "n"));
            assertEquals(1, read(runtime, "closed"));
            assertEquals(1, read(runtime, "pulls"));
            assertEquals(0, read(runtime, "springs"));
            valid = runtime.update(INPUTS, evaluation -> plan.evaluate(evaluation, values));
            assertTrue(valid);
            assertEquals(2, read(runtime, "n"));
            assertEquals(2, read(runtime, "closed"));
            assertEquals(2, read(runtime, "pulls"));
            assertEquals(1, read(runtime, "springs"));
            assertArrayEquals(new float[] {4, 8, 8, 0, 3, 0.96f}, values, 1e-5f);
        }
    }

    @Test
    void contextBlocksActionsAndTheirArgumentsAndRecoversAfterRecursion() throws Exception {
        var strings = StringDataProto.newBuilder()
            .addUserFunctions(function("@player_update", "ysm.bone_glow('child',fn.argument());"),
                function("argument", "r.calls=r.calls+1;return r.calls;"),
                function("indirect", "r.nested=1;ysm.bone_glow('child',fn.argument());return 4;"),
                function("recurse", "r.depth=r.depth+1;return r.depth<40?fn.recurse():1;"))
            .build();
        var definition = direct(body(ACTIVE, "r.direct=1;ysm.bone_glow('child',fn.argument());return null;"),
            body(GRAVITY_SCALE, "fn.indirect()"), body(IMMOBILE, "fn.recurse()"),
            body(GRAVITY_FALLOFF, "r.tail=1;return 0.25;"));
        try (var fixture = fixture("first");
            var lease = acquireWithBuiltins(fixture, fixture.write("permissions", definition,
                List.of("calls", "depth", "direct", "nested", "tail"), strings), "main");
            var runtime = new EntityExpressionRuntime()) {
            var target = fixture.ready(lease);
            var owner = TestComponentHolders.owner(null);
            var writes = new ArrayList<Integer>();
            var child = target.playerResources().defaultVariant().mainModel().sortedBones().get(1);
            TestComponentHolders.setNamedBone(owner,
                new AnimatedGeoBone(child, new float[AnimatedGeoModel.BONE_ATTRIBUTE_COUNT], 0) {
                    @Override
                    public void setGlow(int level) {
                        writes.add(level);
                        super.setGlow(level);
                    }
                });
            runtime.replace(target.animationStore(), TestComponentHolders.linkageScope(owner), RoamingRole.PRODUCER);
            var plan = target.physics().sample();
            var values = plan.newSample();
            runtime.update(INPUTS, evaluation -> {
                evaluation.dispatchPlayerUpdate(true);
                assertEquals(List.of(1), writes);
                assertTrue(plan.evaluate(evaluation, values));
                assertTrue(evaluation.failure().isEmpty());
                return null;
            });
            assertEquals(List.of(1), writes);
            assertEquals(1, read(runtime, "calls"));
            assertEquals(1, read(runtime, "direct"));
            assertEquals(1, read(runtime, "nested"));
            assertEquals(32, read(runtime, "depth"));
            assertEquals(1, read(runtime, "tail"));
            assertArrayEquals(new float[] {0, 4, 0, 0.25f}, values);
        }
    }

    @Test
    void sameModelIdRebindsCurrentProgramTargetsOrderVersionAndOptions() throws Exception {
        var scale = body(GRAVITY_SCALE, "r.calls=r.calls+1;return 2;");
        scale = scale.toBuilder().clearTargets().addTargets(scale.targets().get(0).withBase(1f)).build();
        var follow = body(IMMOBILE, "r.calls*0.25");
        var original = direct(scale, follow);
        var program = direct(scale.withProgram(program("r.calls=r.calls+1;return -7;")), follow);
        var secondBody = scale.targets().get(0).toBuilder().setIndex(1).setBase(0).build();
        var target = direct(scale.toBuilder().addTargets(secondBody).build(), follow);
        var order = direct(follow, scale);
        var division = direct(body(IMMOBILE, "1/0"));
        var current = PropertiesProto.newBuilder().setOriginVer("3.0.0").build();
        var empty = StringDataProto.newBuilder().build();
        var fields = List.of("calls");
        for (var source : List.of(Source.COLD, Source.DISK)) {
            try (var fixture = fixture(source.name())) {
                var content = fixture.write("base", original, fields, empty, current);
                try (var first = fixture.acquireUnbound(content, "main")) {
                    var initial = fixture.ready(first);
                    assertEquals(source, initial.animationStore().source());
                    assertArrayEquals(new float[] {2, 0.25f}, sample(initial));
                    PhysicsTargetIntegrationTest.cancelQueued(fixture, content);
                    DerivedStorageTestScope.drain();
                    check(fixture, fixture.write("program", program, fields, empty, current), source, false, -7, 0.25f);
                    check(fixture, fixture.write("target", target, fields, empty, current), source, false, 2, 0, 0.25f);
                    check(fixture, fixture.write("order", order, fields, empty, current), source, false, 0, 2);
                    check(fixture, fixture.write("option", original, fields, empty,
                        current.toBuilder().setIndividualExtraPlayerUpdate(true).build()), source, true, 2, 0.25f);
                    var invalid = fixture.write("declaration", original, List.of("other"), empty, current);
                    try (var lease = fixture.acquireUnbound(invalid, "main")) {
                        assertInstanceOf(AcquireResult.Failed.class, fixture.complete(lease));
                    }
                    var older = current.toBuilder().setOriginVer("2.7.0").build();
                    check(fixture, fixture.write("legacy", division, List.of(), empty, older), source, true, 0);
                    var modern = fixture.write("modern", division, List.of(), empty, current);
                    try (var lease = fixture.acquireUnbound(modern, "main")) {
                        var loaded = fixture.ready(lease);
                        assertEquals(source, loaded.animationStore().source());
                        var failure = assertThrows(ExecutionFailure.class, () -> sample(loaded));
                        assertEquals(ExecutionFailure.Reason.INSTANCE_EXECUTION, failure.reason());
                        assertEquals("main/physics/source/0", failure.provenance().programLocation());
                    }
                    assertArrayEquals(new float[] {2, 0.25f}, sample(initial));
                }
                DerivedStorageTestScope.drain();
            }
        }
    }

    private static void check(RenderTargetPreparationFixture fixture, ManagedContainer content, Source source,
        boolean individual, float... expected) throws Exception {
        assertEquals(fixture.content.modelId(), content.modelId());
        try (var lease = fixture.acquireUnbound(content, "main")) {
            var target = fixture.ready(lease);
            assertEquals(source, target.animationStore().source());
            assertEquals(individual, target.info().individualExtraPlayerUpdate());
            assertArrayEquals(expected, sample(target));
        }
        // Cache publication is optional and bounded. Finish each write before submitting the next model variant.
        DerivedStorageTestScope.drain();
    }

    private static float read(EntityExpressionRuntime runtime, String name) {
        var state = runtime.roamingState().orElseThrow();
        return state.read((short)state.fieldNames().indexOf(name));
    }

    private RenderTargetPreparationFixture fixture(String name) throws Exception {
        var fixture =
            new RenderTargetPreparationFixture(Files.createDirectory(root.resolve(name)), root.resolve("cache"));
        PhysicsTargetIntegrationTest.publishDefaults(fixture);
        return fixture;
    }

    static ManagedContainer copy(RenderTargetPreparationFixture fixture, Path path) throws Exception {
        Files.copy(path, fixture.root.resolve("input.mxc"));
        return fixture.open("input");
    }

    @Test
    void phasesShareProgramLocationsButKeepIndependentDestinationOrder() throws Exception {
        var raw = compile(root, """
            {"chains":[{"root_bones":["L","R"],"max_pull_frequency_hz":15,
              "active":"r.order=r.order*10+2;return 0;",
              "radius":{"curve":[0.04,0.02],"multiplier":"r.order=r.order*10+1;return 1.5;"},
              "pull":"r.order=r.order*10+3;return 0.75;"},
              {"root_bone":"S",
               "radius":"r.order=r.order*10+4;return 0.1;",
               "pull":"r.order=r.order*10+3;return 0.75;"}]}
            """, """
            {"name":"P"},{"name":"L","parent":"P","pivot":[1,0,0]},
            {"name":"R","parent":"P","pivot":[-1,0,0]},{"name":"S","parent":"P","pivot":[0,2,0]}
            """);
        try (var fixture = fixture("phases")) {
            var input = copy(fixture, raw);
            try (var lease = fixture.acquireUnbound(input, "skin"); var runtime = new EntityExpressionRuntime()) {
                var target = fixture.ready(lease);
                var plans = target.physics();
                GuiSegmentResidencyTest.install(runtime, target.animationStore());
                var initial = plans.initial().newSample();
                var sample = plans.sample().newSample();
                runtime.update(INPUTS, evaluation -> {
                    assertTrue(plans.initial().evaluate(evaluation, initial));
                    assertTrue(plans.sample().evaluate(evaluation, sample));
                    return null;
                });
                assertEquals(14233, read(runtime, "order"));
                assertArrayEquals(new float[] {0.06f, 0.06f, 0.1f}, initial);
                assertArrayEquals(new float[] {0, 0, 0, 0, 0, 0, 11.25f, 11.25f, 11.25f, 11.25f, 11.25f, 11.25f,
                    3.75f, 3.75f, 3.75f}, sample);
            }
        }
    }

    private Path compile(String physics) throws Exception {
        return compile(root, physics, """
            {"name":"P"},{"name":"F","parent":"P","pivot":[0,4,0]},
            {"name":"L","parent":"F","pivot":[4,8,0]},{"name":"R","parent":"F","pivot":[-4,8,0]}
            """);
    }

    static Path compile(Path root, String physics, String bones) throws Exception {
        var raw = Files.createDirectory(root.resolve("raw"));
        Files.writeString(raw.resolve("ysm.json"), """
            {"files":{"player":{"model":{"main":"geo.json","arm":"geo.json"},
                "texture":["skin.png"],"physics":"physics.json"}}}
            """);
        Files.writeString(raw.resolve("geo.json"), """
            {"minecraft:geometry":[{"bones":[%s]}]}
            """.formatted(bones));
        Files.writeString(raw.resolve("physics.json"), physics);
        try (var skin = TestPreviews.blank()) {
            Files.write(raw.resolve("skin.png"), skin.bytes());
        }
        try (var source = new Directory(raw)) {
            return ModelParser.compile(source, root.resolve("staging"), DefaultAnimationFilter.keepAll())
                .stagedContainer();
        }
    }

    private static ModelDataProto direct(PhysicsSourceProto... sources) throws Exception {
        var bodies = PhysicsSpecCompilerTest.definition().rigidBodies();
        var body = bodies.get(1).toBuilder().clearGravityScale().clearGravityFalloff().clearImmobile()
            .clearImmobileRefBone().build();
        var geometry = RenderTargetPreparationFixture.encode(PhysicsSpecCompilerTest.geometry());
        return ModelDataProto.newBuilder().putGeoModels("main", geometry).putGeoModels("arm", geometry)
            .putPhysics("main",
                PhysicsModelProto.newBuilder().addRigidBodies(body, bodies.get(2)).addSources(sources).build())
            .build();
    }

    static PhysicsSourceProto body(PhysicsQuantity field, String source) throws Exception {
        return PhysicsSourceProto.newBuilder().setQuantity(field).setProgram(program(source))
            .addTargets(PhysicsTargetProto.newBuilder().setKind(BODY).setIndex(0).setField(field).build()).build();
    }

    static UserFunctionProto function(String name, String source) throws Exception {
        return UserFunctionProto.newBuilder().setName(name).setBody(program(source)).build();
    }

    private static ProgramProto program(String source) throws Exception {
        return EncodedProgramMapper.toProto(new MolangFrontend()
            .compile(source, MolangFrontend.SourceMode.EXPRESSION, new MolangFrontend.SourceLocation("physics"))
            .program());
    }
}
