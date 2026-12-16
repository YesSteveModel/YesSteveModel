package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.aot.TransientExpressionSession.Privilege;
import com.elfmcys.ysm.expression.aot.TransientExpressionSession.Purpose;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.host.ExecutionFailure;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.HostAvailability;
import com.elfmcys.ysm.expression.host.InvocationInputs;
import com.elfmcys.ysm.expression.host.InvocationProvenance;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.expression.inventory.ModelProgramInventory.SemanticLocation;
import com.elfmcys.ysm.expression.inventory.ProgramRole;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.render.AnimationInputStore;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.LoopType;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.data.UserFunctionProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;
import com.elfmcys.ysm.util.ProtoUtil;
import dev.semaweave.BuiltinType;
import dev.semaweave.ExpressionValues;
import dev.semaweave.ManagedRecord;
import dev.semaweave.ScriptStructType;
import dev.semaweave.ValueContractException;
import dev.semaweave.compilation.CompilerOptions;
import dev.semaweave.compilation.EngineMetrics;
import dev.semaweave.compilation.SemanticCompilationException;
import dev.semaweave.compilation.SemanticFailureReason;
import net.minecraft.world.entity.Entity;
import us.hebi.quickbuf.ProtoSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

/** The same FULL target and host observations run against both library and release namespaces. */
final class ScriptStructFixture {
    private static final String TARGET = "player";
    private static final ScriptStructType AB = new ScriptStructType(
        List.of(new ScriptStructType.Field("a", BuiltinType.F32), new ScriptStructType.Field("b", BuiltinType.F32)));

    private ScriptStructFixture() {}

    static void verify(Path root, ExpressionArtifactStore.Source expected, Supplier<AnimatableEntity<?>> owner)
        throws Exception {
        boolean cold = expected == ExpressionArtifactStore.Source.COLD;
        if (cold)
            writeInput(root);
        var model = ModelDataProto.parseFrom(ProtoSource.newInstance(Files.readAllBytes(root.resolve("model.pb"))));
        var strings =
            StringDataProto.parseFrom(ProtoSource.newInstance(Files.readAllBytes(root.resolve("strings.pb"))));
        var settings = SettingsProto.newBuilder().setDefaultTexture("").setPreviewAnimation("")
            .setDisablePreviewRotation(false).build();
        var metrics = new ExpressionEngineMetrics();
        var host = ExpressionHost.create(HostAvailability.none());
        var reset = host.registry().function(new dev.semaweave.SymbolKey("ysm:require_reset")).orElseThrow();
        var guard = host.expressionBinding().bindingPlan().guard(reset.methods().get(0).method()).orElseThrow();
        assertEquals(dev.semaweave.registry.DeclarationEffect.ACTION, guard.effect());
        assertEquals(dev.semaweave.compilation.InvocationScope.ROOT, guard.scope());
        try (var cache = new AtomicSharedCache(root)) {
            var artifacts = new ExpressionArtifactStore(root, cache);
            var inputs = new AnimationInputStore(root, cache);
            var factory = new RenderTargetExpressionModuleFactory(artifacts, inputs, host, metrics);
            var module = factory.createSet(() -> false, new Hash256(new byte[Hash256.SIZE]), TARGET, ExpressionSet.MAIN,
                host.expressionBinding(), model, strings, settings, ProtoUtil.serializeToArray(settings),
                ModelResourcePurpose.FULL, new CompilerOptions(false));
            try (var animations = new AnimationStore(module, ModelResourcePurpose.FULL)) {
                try (var preparation = animations.prepare()) {
                    preparation.initialize(AnimationStore.Index.eager(Map.of()), null, Map.of(), strings,
                        Set.of("forward"));
                }
                assertEquals(expected, module.source());
                assertTrue(module.localRecoveries().isEmpty());
                var warnings = module.compilationReport().statementWarnings();
                assertEquals(1, warnings.size(), warnings::toString);
                assertEquals(location("invalid").key(), warnings.get(0).programKey());
                assertEquals(SemanticFailureReason.INVALID_MEMBER, warnings.get(0).reason());
                exercise(animations, module, owner);
            }
            artifacts.awaitPersistence();
            inputs.awaitPersistence();
        }
        var counts = metrics.snapshot();
        assertEquals(cold ? 1 : 0, counts.portableProgramDecodes());
        assertEquals(cold ? 1 : 0, counts.analysisWork(EngineMetrics.CompilationKind.PERSISTENT,
            EngineMetrics.AnalysisCounter.SESSION_STARTS));
        for (var stage : List.of(EngineMetrics.Stage.SEMANTIC_ANALYSIS, EngineMetrics.Stage.SYNTAX_GENERATION,
            EngineMetrics.Stage.BACKEND_COMPILATION))
            assertEquals(cold ? 1 : 0, counts.stageCalls(stage), stage::name);
        assertEquals(1, counts.stageCalls(EngineMetrics.Stage.MODULE_LOAD));
        for (var kind : EngineMetrics.Owner.values())
            assertEquals(0, counts.active(kind), kind::name);
        System.out.println("SCRIPT_STRUCT_OK source=" + expected + " engine=" + ScriptStructType.class.getName()
            + " runtime=" + ScriptStructType.class.getProtectionDomain().getCodeSource().getLocation() + " host="
            + ExpressionHost.class.getProtectionDomain().getCodeSource().getLocation());
    }

    private static void writeInput(Path root) throws Exception {
        Files.createDirectories(root);
        var main = AnimationFileProto.newBuilder();
        for (var entry : List.of(Map.entry("present", "v.s"), Map.entry("a", "v.s.a ?? 7"),
            Map.entry("b", "v.s.b ?? 8"), Map.entry("init", "v.enabled ? (v.s.a=0) : null"),
            Map.entry("enable", "v.enabled=1"), Map.entry("second", "v.s.b=2"), Map.entry("drop_a", "v.s.a=null"),
            Map.entry("drop_b", "v.s.b=null"), Map.entry("clear", "v.s=0"),
            Map.entry("reset", "ysm.require_reset();return 9"),
            Map.entry("copy", "v.src.x=1;v.other.x=1;v.dst=fn.forward(v.src);v.dst.y=2;return v.dst.x"),
            Map.entry("bad_rhs", "v.s.a=1/0"), Map.entry("invalid", "v.text='abc';return v.text.bad"))) {
            var program = encode(entry.getValue(), MolangFrontend.SourceMode.EXPRESSION);
            main.addAnimations(
                AnimationProto.newBuilder().setName(entry.getKey()).setLength(0).setLoop(LoopType.PLAY_ONCE)
                    .setBlendWeight(ExpressionValueProto.newBuilder().setProgram(program).build()).build());
        }
        var model = ModelDataProto.newBuilder().putAnimationFiles("main", main.build()).build();
        var body = encode("t.copy=args[0];return t.copy", MolangFrontend.SourceMode.USER_FUNCTION);
        var strings = StringDataProto.newBuilder()
            .addUserFunctions(UserFunctionProto.newBuilder().setName("forward").setBody(body).build()).build();
        Files.write(root.resolve("model.pb"), ProtoUtil.serializeToArray(model));
        Files.write(root.resolve("strings.pb"), ProtoUtil.serializeToArray(strings));
    }

    private static ProgramProto encode(String source, MolangFrontend.SourceMode mode) throws Exception {
        return EncodedProgramMapper.toProto(new MolangFrontend()
            .compile(source, mode, new MolangFrontend.SourceLocation("script-struct/" + source)).program());
    }

    private static SemanticLocation location(String name) {
        return new SemanticLocation(TARGET, "animation/main/" + name + "/blend-weight", ProgramRole.ANIMATION_SAMPLE,
            "");
    }

    private static void exercise(AnimationStore store, RenderTargetExpressionModule module,
        Supplier<AnimatableEntity<?>> owners) throws Exception {
        int leases = TransientExpressionSession.liveLeaseCount();
        try (var first = new EntityExpressionRuntime(); var second = new EntityExpressionRuntime()) {
            var active = new Installation(first, module, store, owners.get());
            var peer = new Installation(second, module, store, owners.get());
            active.initialize();
            active.forward();
            active.authorize();
            peer.check(0, 7, 8);
            peer.evaluate("second");
            peer.check(1, 7, 2);
            peer.checkFailure();
            second.clear();
            active.check(1, 2, 8);
            try (var request = first.prepareTransient(first.generation(), "v.s.a=3", Privilege.LOCAL_EXECUTE,
                Purpose.ONE_SHOT, "struct/stale"); var session = request.compile(() -> false)) {
                var replacement = new Installation(first, module, store, owners.get());
                assertThrows(IllegalStateException.class, () -> first.attachTransient(request, session));
                replacement.check(0, 7, 8);
            }
        }
        assertEquals(leases, TransientExpressionSession.liveLeaseCount());
    }

    private record Installation(EntityExpressionRuntime runtime, RenderTargetExpressionModule module,
        EntityExpressionRuntime.InvocationInputs inputs) {
        Installation(EntityExpressionRuntime runtime, RenderTargetExpressionModule module, AnimationStore store,
            AnimatableEntity<?> owner) {
            this(runtime, module, new EntityExpressionRuntime.InvocationInputs(new InvocationInputs<Entity>() {
                public Entity entity() {
                    return owner.getEntity();
                }
            }));
            runtime.replace(store, store.prepareComponents(owner, null));
        }

        float evaluate(String name) {
            return runtime.observe(inputs,
                evaluation -> evaluation.evaluate(module.requireFloatProgram(location(name))));
        }

        void check(float present, float a, float b) {
            assertEquals(present, evaluate("present"), "outer presence");
            assertEquals(a, evaluate("a"), "a ?? 7");
            assertEquals(b, evaluate("b"), "b ?? 8");
        }

        TransientExpressionSession compile(String source, Privilege privilege) throws Exception {
            return runtime.compileTransient(runtime.generation(), source, privilege,
                privilege == Privilege.LOCAL_WATCH ? Purpose.WATCH : Purpose.ONE_SHOT, "struct/" + source, () -> false);
        }

        Object execute(String source) throws Exception {
            try (var session = compile(source, Privilege.LOCAL_EXECUTE)) {
                return runtime.executeTransient(inputs, session);
            }
        }

        void initialize() throws Exception {
            try (var watch = compile("v.s", Privilege.LOCAL_WATCH)) {
                assertEquals(AB, watch.resultType());
                check(0, 7, 8);
                evaluate("init");
                check(0, 7, 8);
                assertSame(ExpressionValues.UNSET, runtime.executeTransient(inputs, watch));
                evaluate("enable");
                evaluate("init");
                check(1, 0, 8);
                var zero = assertInstanceOf(ManagedRecord.class, runtime.executeTransient(inputs, watch));
                evaluate("second");
                check(1, 0, 2);
                evaluate("drop_a");
                check(1, 7, 2);
                evaluate("drop_b");
                check(1, 7, 8);
                var empty = assertInstanceOf(ManagedRecord.class, runtime.executeTransient(inputs, watch));
                evaluate("clear");
                check(0, 7, 8);
                assertSame(ExpressionValues.UNSET, runtime.executeTransient(inputs, watch));
                assertEquals(0f, zero.field(0));
                assertSame(ExpressionValues.UNSET, zero.field(1));
                assertSame(ExpressionValues.UNSET, empty.field(0));
                assertSame(ExpressionValues.UNSET, empty.field(1));
            }
        }

        void forward() throws Exception {
            assertEquals(1f, evaluate("copy"));
            assertEquals(true, execute("return v.src==v.other && (v.src.y??8)==8"));
            assertEquals(3f, execute("v.src.y=3;return v.src.y"));
            assertEquals(4f, execute("t.tmp=fn.forward(v.src);t.tmp.y=4;return t.tmp.y"));
            assertEquals(2f, execute("v.dst.y"));
            assertEquals(3f, execute("v.src.y"));
        }

        void authorize() throws Exception {
            assertEquals(9f, evaluate("reset"));
            assertEquals(1f, execute("v.s.a=1;return v.s.a"));
            check(1, 1, 8);
            String gated = "ctrl.set_beginning_transition_length(v.s.a=v.s.a+1);return v.s.a";
            try (var watch = compile(gated, Privilege.LOCAL_WATCH)) {
                Object value = runtime.action(inputs, evaluation -> evaluation.executeTransient(watch));
                assertEquals(1f, value);
            }
            assertEquals(2f, execute(gated));
            assertEquals(9f, execute("v.s.unknown??9"));
            for (var privilege : List.of(Privilege.LOCAL_WATCH, Privilege.LOCAL_EXECUTE)) {
                int leases = TransientExpressionSession.liveLeaseCount();
                for (String illegal : List.of("v.s.unknown=1", "t.tmp=v.s;t.tmp.unknown=1", "t.tmp.x=1", "v.other.y=1",
                    "v.other=v.src", "v.unbound.x")) {
                    assertThrows(SemanticCompilationException.class, () -> {
                        try (var ignored = compile("v.s.a=99;" + illegal, privilege)) {
                            fail("accepted " + illegal);
                        }
                    }, illegal);
                    assertEquals(leases, TransientExpressionSession.liveLeaseCount());
                    check(1, 2, 8);
                }
            }
            assertThrows(CancellationException.class, () -> runtime.compileTransient(runtime.generation(), "v.s.a=42",
                Privilege.LOCAL_EXECUTE, Purpose.ONE_SHOT, "struct/cancel", () -> true));
        }

        void checkFailure() {
            var source = module.requireFloatProgram(location("bad_rhs"));
            var failure = assertThrows(ExecutionFailure.class, () -> evaluate("bad_rhs"));
            assertEquals(ExecutionFailure.Reason.INSTANCE_EXECUTION, failure.reason());
            assertInstanceOf(ValueContractException.class, failure.getCause());
            assertEquals(new InvocationProvenance(TARGET, source.location().sourceInSet(), source.binding().programId(),
                module.generationId(), runtime.generation()), failure.provenance());
        }
    }
}
