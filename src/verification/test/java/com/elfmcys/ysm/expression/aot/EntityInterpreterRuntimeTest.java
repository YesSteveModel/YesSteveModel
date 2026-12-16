package com.elfmcys.ysm.expression.aot;

import static com.elfmcys.ysm.expression.TestRoamingPayloads.named;
import static com.elfmcys.ysm.testutil.DerivedStorageTestScope.track;
import static org.junit.jupiter.api.Assertions.*;

import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.client.entity.GuiExpressionTestEntity;
import com.elfmcys.ysm.client.sound.instance.AudioPlaybackFactory;
import com.elfmcys.ysm.client.sound.instance.ICanStopSound;
import com.elfmcys.ysm.client.sound.instance.PreviewSoundPlayback;
import com.elfmcys.ysm.client.sound.instance.SoundInstanceManager;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.host.EventArguments;
import com.elfmcys.ysm.expression.host.ComponentScope;
import com.elfmcys.ysm.expression.host.ExecutionFailure;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.HostAvailability;
import com.elfmcys.ysm.expression.host.InvocationInputs;
import com.elfmcys.ysm.expression.host.ModelSoundId;
import com.elfmcys.ysm.expression.host.TestComponentHolders;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.expression.inventory.ModelProgramInventory;
import com.elfmcys.ysm.expression.inventory.ProgramRole;
import com.elfmcys.ysm.format.parser.AnimationControllerBuilder;
import com.elfmcys.ysm.format.parser.pojo.controller.AnimationControllerFile;
import com.elfmcys.ysm.geckolib3.core.builder.Animation;
import com.elfmcys.ysm.geckolib3.core.controller.BedrockAnimationController;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import com.elfmcys.ysm.geckolib3.model.provider.data.EntityModelData;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.render.AnimationInputStore;
import com.elfmcys.ysm.model.resource.client.render.AnimationProtoMapper;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.StateProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.TransitionProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.data.UserFunctionProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;
import com.google.gson.Gson;
import dev.semaweave.RoamingRole;
import dev.semaweave.compilation.CompilerOptions;
import dev.semaweave.interpreter.InterpreterPreparationException;
import dev.semaweave.interpreter.InterpreterTypeException;
import dev.semaweave.program.PortableProgramCodecs;
import dev.semaweave.program.PortablePrograms;
import dev.semaweave.program.ProgramNode;
import dev.semaweave.program.ProgramStructuralException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ArmorStand;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;

final class EntityInterpreterRuntimeTest {
    private static final String FUNCTION_ACQUISITION_HANDLER = """
        ysm.play_sound(0,'before',2);
        r.before=11;
        r.result=args[0] ?
            {fn.selected((1)[r.argument=23])+(1)[r.tail=37];} :
            {fn.good()+fn.good();};
        r.after=41;
        ysm.play_sound(1,'after',2);
        """;

    @BeforeAll
    static void initializeMinecraftSubject() throws ReflectiveOperationException {
        net.minecraft.SharedConstants.tryDetectVersion();
        var gate = net.minecraft.server.Bootstrap.class.getDeclaredField("isBootstrapped");
        gate.setAccessible(true);
        boolean previous = gate.getBoolean(null);
        gate.setBoolean(null, true);
        try {
            net.minecraft.core.registries.BuiltInRegistries.REGISTRY.size();
            Class.forName(ArmorStand.class.getName(), true, EntityInterpreterRuntimeTest.class.getClassLoader());
        } finally {
            gate.setBoolean(null, previous);
        }
    }

    @Test
    void preparationCountsOnlyTheThreeNewProgramsAmongTwentyDirectHits(@TempDir Path root) throws Exception {
        var functions = StringDataProto.newBuilder().addUserFunctions(function("alpha", "return 1;"))
            .addUserFunctions(function("beta", "return 2;")).build();
        try (
            var fixture =
                new Fixture(root, "v.count=(v.count??0)+1;return v.count==1?fn.alpha()+fn.beta():3;", functions);
            var runtime = fixture.runtime(Map.of()); var trace = new TraceTestScope()) {
            var client = trace.client();
            client.set(TraceCategory.RESOURCE, true);
            var context = client.context();
            var program = fixture.module.requireFloatProgram(sample());
            try (var ignored = StorageTrace.use(context)) {
                runtime.observe(fixture.inputs(), evaluation -> {
                    assertThrows(IllegalStateException.class, () -> runtime.observe(fixture.inputs(), nested -> {
                        fail("A busy evaluation may not enter another body");
                        return null;
                    }));
                    assertEquals(3F, evaluation.evaluate(program));
                    for (int hit = 0; hit < 20; hit++)
                        assertEquals(3F, evaluation.evaluate(program));
                    return null;
                });
            }
            assertEquals(3, fixture.module.boundInterpreterProgramCount());
            trace.flush();
            assertEquals(3, trace.count(Level.INFO, "mol-gui-ready"));
            try (var another = fixture.runtime(Map.of()); var ignored = StorageTrace.use(context)) {
                assertEquals(3F, another.<Float>observe(fixture.inputs(), evaluation -> evaluation.evaluate(program)));
            }
            trace.flush();
            assertEquals(3, fixture.module.boundInterpreterProgramCount());
            assertEquals(3, trace.count(Level.INFO, "mol-gui-ready"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lazyStatementWarningUsesTheInstalledPathAndIsNotRepeatedOnEvaluation(boolean enabled, @TempDir Path root)
        throws Exception {
        var scope = RuntimeTrace.client();
        var previous = scope.setting(TraceCategory.ANIMATION);
        try (var fixture = new Fixture(root, "v.x=1; break; return 3;", StringDataProto.newBuilder().build());
            var runtime = fixture.runtime(Map.of()); var trace = new TraceTestScope()) {
            scope.set(TraceCategory.ANIMATION, enabled);
            var program = fixture.module.requireFloatProgram(sample());
            for (int i = 0; i < 2; i++)
                assertEquals(3F, runtime.<Float>observe(fixture.inputs(), evaluation -> evaluation.evaluate(program)));
            assertEquals(1, fixture.module.statementWarnings().size());
            var messages = trace.events().stream().filter(event -> event.getLevel() == Level.ERROR)
                .map(event -> event.getMessage().getFormattedMessage()).filter(text -> text.contains("preview/fox.ysm"))
                .toList();
            assertEquals(enabled ? 1 : 0, messages.size(), messages::toString);
            if (enabled)
                assertTrue(messages.get(0).contains(sample().diagnostic()) && messages.get(0).contains("loop"),
                    messages::toString);
        } finally {
            scope.set(TraceCategory.ANIMATION, previous);
        }
    }

    @Test
    void concurrentOwnersReportOnlyTheClientPreparationThatActuallyRan(@TempDir Path root) throws Exception {
        try (var fixture = new Fixture(root, "1", StringDataProto.newBuilder().build());
            var first = fixture.runtime(Map.of()); var other = fixture.runtime(Map.of());
            var trace = new TraceTestScope()) {
            trace.client().set(TraceCategory.RESOURCE, true);
            var program = fixture.module.requireFloatProgram(sample());
            var original = trace.client().context();
            var started = new CountDownLatch(1);
            var continuePreparation = new CountDownLatch(1);
            var prepared = new CountDownLatch(1);
            var otherFinished = new CountDownLatch(1);
            var workers = Executors.newFixedThreadPool(2);
            try {
                var old = workers.submit(() -> {
                    try (var ignored = StorageTrace.use(original)) {
                        return first.observe(fixture.inputs(), evaluation -> {
                            started.countDown();
                            assertTrue(continuePreparation.await(10, TimeUnit.SECONDS));
                            float result = evaluation.evaluate(program);
                            prepared.countDown();
                            assertTrue(otherFinished.await(10, TimeUnit.SECONDS));
                            return result;
                        });
                    }
                });
                assertTrue(started.await(10, TimeUnit.SECONDS));
                var server = trace.startServer();
                server.set(TraceCategory.RESOURCE, true);
                var current = workers.submit(() -> {
                    try (var ignored = StorageTrace.use(server.context())) {
                        return other.observe(fixture.inputs(), evaluation -> {
                            continuePreparation.countDown();
                            assertTrue(prepared.await(10, TimeUnit.SECONDS));
                            return evaluation.evaluate(program);
                        });
                    } finally {
                        otherFinished.countDown();
                    }
                });
                assertEquals(1F, current.get(10, TimeUnit.SECONDS));
                assertEquals(1F, old.get(10, TimeUnit.SECONDS));
            } finally {
                workers.shutdownNow();
            }
            assertEquals(1, fixture.module.boundInterpreterProgramCount());
            trace.flush();
            assertEquals(1, trace.count(Level.INFO, "mol-gui-ready"));
            assertTrue(trace.events().stream().filter(event -> event.getLevel() == Level.INFO)
                .map(event -> event.getMessage().getFormattedMessage())
                .filter(message -> message.contains("mol-gui-ready="))
                .allMatch(message -> message.contains("origin=client ")));
        }
    }

    @Test
    void nestedOwnerRestoresPreparationAttributionAfterFailure(@TempDir Path root) throws Exception {
        var strings = StringDataProto.newBuilder().build();
        var bodyFailure = new IllegalStateException("inner body failed");
        try (var outerFixture = new Fixture(root.resolve("outer"), "1", strings);
            var innerFixture = new Fixture(root.resolve("inner"), "2", strings);
            var outer = outerFixture.runtime(Map.of()); var inner = innerFixture.runtime(Map.of());
            var trace = new TraceTestScope()) {
            var client = trace.client();
            var server = trace.startServer();
            client.set(TraceCategory.RESOURCE, true);
            server.set(TraceCategory.RESOURCE, true);
            var outerProgram = outerFixture.module.requireFloatProgram(sample());
            var innerProgram = innerFixture.module.requireFloatProgram(sample());
            try (var ignored = StorageTrace.use(client.context())) {
                outer.update(outerFixture.inputs(), evaluation -> {
                    try (var nestedTrace = StorageTrace.use(server.context())) {
                        assertSame(bodyFailure, assertThrows(IllegalStateException.class,
                            () -> inner.action(innerFixture.inputs(), nested -> {
                                assertNotSame(evaluation, nested);
                                assertEquals(2f, nested.evaluate(innerProgram));
                                throw bodyFailure;
                            })));
                        assertEquals(1f, evaluation.evaluate(outerProgram));
                    }
                    return null;
                });
                assertEquals(2f, inner.<Float>observe(innerFixture.inputs(), nested -> {
                    assertTrue(nested.failure().isEmpty());
                    return nested.evaluate(innerProgram);
                }));
            }
            trace.flush();
            var reports = trace.events().stream().filter(event -> event.getLevel() == Level.INFO)
                .map(event -> event.getMessage().getFormattedMessage())
                .filter(message -> message.contains("mol-gui-ready=1")).toList();
            assertEquals(2, reports.size());
            assertEquals(1, reports.stream().filter(message -> message.contains("origin=client ")).count());
            assertEquals(1, reports.stream().filter(message -> message.contains("origin=server ")).count());
        }
    }

    @Test
    void distinctCardsUseOneLinkedHostAndKeepTheirInstancesIndependent(@TempDir Path root) throws Exception {
        var host = com.elfmcys.ysm.expression.host.ScalarCoercionIntegrationTest.host();
        var binding = host.linkInterpreterBinding(host.expressionBinding(ArmorStand.class));
        var linked = binding.interpreterBindings();
        var count = linked.getClass().getDeclaredMethod("linkedMemberCount");
        count.setAccessible(true);
        int initiallyLinked = (int)count.invoke(linked);
        assertTrue(initiallyLinked > 0);
        var strings = StringDataProto.newBuilder().build();
        try (var second = new Fixture(root.resolve("second"),
            "v.count=(v.count??0)+1;return scalar.optional()+v.count;", strings, null, host, binding);
            var other = second.runtime(Map.of())) {
            try (
                var first = new Fixture(root.resolve("first"),
                    "v.count=(v.count??0)+1;return scalar.argument()+v.count;", strings, null, host, binding);
                var own = first.runtime(Map.of())) {
                assertEquals(3f,
                    own.<Float>observe(first.inputs(), e -> e.evaluate(first.module.requireFloatProgram(sample())))
                        .floatValue());
                assertEquals(18f,
                    other.<Float>observe(second.inputs(), e -> e.evaluate(second.module.requireFloatProgram(sample())))
                        .floatValue());
            }
            assertEquals(19f,
                other.<Float>observe(second.inputs(), e -> e.evaluate(second.module.requireFloatProgram(sample())))
                    .floatValue());
            assertSame(linked, second.module.expressionBinding().interpreterBindings());
            assertEquals(initiallyLinked, count.invoke(linked));
        }
    }

    @Test
    void preparationErrorsPreserveTheirCauseWithOrWithoutInfo(@TempDir Path root) throws Exception {
        var valid = function("bad", "return 1;");
        var malformed = ProgramProto.newBuilder().setFormat(valid.body().format())
            .setBytecode(ByteBuffer.wrap(new byte[] {0})).build();
        var unlinkable = EncodedProgramMapper.toProto(PortableProgramCodecs.v1()
            .encode(PortablePrograms.ofRoots(List.of(ProgramNode.F32.of(Float.POSITIVE_INFINITY)))));
        var invalidInput = StringDataProto.newBuilder()
            .addUserFunctions(UserFunctionProto.newBuilder().setName("bad").setBody(malformed).build()).build();
        var invalidLinkage = StringDataProto.newBuilder()
            .addUserFunctions(UserFunctionProto.newBuilder().setName("bad").setBody(unlinkable).build()).build();
        try (var badInput = new Fixture(root.resolve("input"), "fn.bad()", invalidInput);
            var badLinkage = new Fixture(root.resolve("linkage"), "fn.bad()", invalidLinkage);
            var first = badInput.runtime(Map.of()); var second = badLinkage.runtime(Map.of());
            var trace = new TraceTestScope()) {
            var client = trace.client();
            var context = client.context();
            var callInvalid = badInput.module.requireFloatProgram(sample());
            var callUnlinkable = badLinkage.module.requireFloatProgram(sample());
            try (var ignored = StorageTrace.use(context)) {
                for (int i = 0; i < 9; i++) {
                    if (i == 3)
                        trace.flush();
                    client.set(TraceCategory.RESOURCE, i < 3);
                    client.set(TraceCategory.GUI, i % 2 == 0);
                    var failure = assertThrows(ExecutionFailure.class,
                        () -> first.observe(badInput.inputs(), evaluation -> evaluation.evaluate(callInvalid)));
                    assertInstanceOf(dev.semaweave.program.ProgramStructuralException.class, failure.getCause());
                }
                for (int i = 0; i < 7; i++) {
                    client.set(TraceCategory.RESOURCE, i >= 5);
                    var failure = assertThrows(ExecutionFailure.class,
                        () -> second.observe(badLinkage.inputs(), evaluation -> evaluation.evaluate(callUnlinkable)));
                    assertInstanceOf(InterpreterPreparationException.class, failure.getCause());
                }
            }
            assertEquals(1, badInput.module.boundInterpreterProgramCount());
            assertEquals(1, badLinkage.module.boundInterpreterProgramCount());
            trace.flush();
            assertEquals(5, trace.count(Level.INFO, "mol-gui-fail"));
            assertEquals(3, trace.count(Level.ERROR, "mol-gui-invalid"));
            assertEquals(2, trace.count(Level.ERROR, "mol-gui-rejected"));
        }
    }

    @Test
    void acquiringMalformedFunctionEndsOnlyTheConsumingPreview(@TempDir Path root) throws Exception {
        var valid = userFunction("selected", "r.entered=17; return 31;");
        var malformed = ProgramProto.newBuilder().setFormat(valid.body().format()).build();
        var strings = functionAcquisitionSources(valid.toBuilder().setBody(malformed).build());
        try (var fixture = new Fixture(root, "1", strings); var trace = new TraceTestScope()) {
            var program = fixture.module.requireEventProgram(event("player_update", ProgramRole.EVENT_PLAYER_UPDATE));
            var store = fixture.store(Map.of("player_update", List.of(program)));
            try (var target = GuiExpressionTestEntity.expressionTarget(store);
                var first = new RecordingSoundOwner(fixture.subject);
                var second = new RecordingSoundOwner(fixture.subject)) {
                first.preview.setInteractive(true);
                second.preview.setInteractive(true);
                var firstLease = first.installExpressionTarget(target);
                var secondLease = second.installExpressionTarget(target);
                var firstRuntime = first.getExpressionRuntime();
                var firstRoaming = firstRuntime.roamingState().orElseThrow();
                var secondRuntime = second.getExpressionRuntime();
                var secondRoaming = secondRuntime.roamingState().orElseThrow();
                assertEquals(2, store.activeUses());

                trace.client().set(TraceCategory.RESOURCE, true);
                try (var ignored = StorageTrace.use(trace.client().context())) {
                    var failure = assertThrows(ExecutionFailure.class, () -> dispatchUpdate(fixture, first, true));
                    assertEquals(ExecutionFailure.Reason.INSTANCE_EXECUTION, failure.reason());
                    assertEquals("main/function/@player_update/player_update:0",
                        failure.provenance().programLocation());
                    assertEquals(program.binding().programId(), failure.provenance().programId());
                    var cause = assertInstanceOf(ProgramStructuralException.class, failure.getCause());
                    assertEquals(ProgramStructuralException.Category.INVALID_ENVELOPE, cause.category());
                    assertNull(cause.getCause());
                    assertSame(failure, first.modelLoadFailure());
                    assertFalse(first.hasInstalledModel());
                    assertTrue(firstRuntime.roamingState().isEmpty());
                    assertInstanceOf(AcquireResult.Ended.class, firstLease.poll());
                    assertEquals(List.of("before"), first.startedSounds());
                    assertEquals(11F, named(firstRoaming).get("before"));
                    for (String skipped : List.of("argument", "tail", "entered", "result", "after")) {
                        assertEquals(0F, named(firstRoaming).getOrDefault(skipped, 0F), skipped);
                    }
                    assertEquals(1, fixture.module.boundInterpreterProgramCount());
                    assertEquals(1, store.activeUses());

                    assertSame(target, second.getModelRenderTarget());
                    assertInstanceOf(AcquireResult.Ready.class, secondLease.poll());
                    dispatchUpdate(fixture, second, false);
                    assertSame(secondRoaming, secondRuntime.roamingState().orElseThrow());
                    assertEquals(List.of("before", "after"), second.startedSounds());
                    var effects = named(secondRoaming);
                    assertEquals(2F, effects.get("good_calls"));
                    assertEquals(62F, effects.get("result"));
                    assertEquals(41F, effects.get("after"));
                    assertEquals(2, fixture.module.boundInterpreterProgramCount());
                    assertTrue(fixture.module.statementWarnings().isEmpty());
                    assertNull(second.modelLoadFailure());
                }
            }
            trace.flush();
            assertEquals(1, trace.count(Level.ERROR, "mol-gui-invalid"));
            assertTrue(trace.events().stream().anyMatch(log -> {
                var message = log.getMessage().getFormattedMessage();
                return message.contains("sample-resource.mol-gui-invalid")
                    && message.contains("preview/fox.ysm at main/player/function/selected/callable")
                    && message.contains("invalid envelope");
            }));
            assertTrue(trace.events().stream()
                .noneMatch(log -> log.getMessage().getFormattedMessage().startsWith("Molang execution failure:")));
        }
    }

    @Test
    void acquiringValidFunctionReachesArgumentFailureBeforeItsBody(@TempDir Path root) throws Exception {
        var strings = functionAcquisitionSources(userFunction("selected", "r.entered=17; return 31;"));
        try (var fixture = new Fixture(root, "1", strings); var trace = new TraceTestScope()) {
            var program = fixture.module.requireEventProgram(event("player_update", ProgramRole.EVENT_PLAYER_UPDATE));
            var store = fixture.store(Map.of("player_update", List.of(program)));
            try (var target = GuiExpressionTestEntity.expressionTarget(store);
                var owner = new RecordingSoundOwner(fixture.subject);
                var ignored = StorageTrace.use(trace.client().context())) {
                owner.preview.setInteractive(true);
                owner.installExpressionTarget(target);
                var roaming = owner.getExpressionRuntime().roamingState().orElseThrow();
                var failure = assertThrows(ExecutionFailure.class, () -> dispatchUpdate(fixture, owner, true));
                assertInstanceOf(InterpreterTypeException.class, failure.getCause());
                assertEquals(program.binding().programId(), failure.provenance().programId());
                assertSame(failure, owner.modelLoadFailure());
                assertFalse(owner.hasInstalledModel());
                assertEquals(List.of("before"), owner.startedSounds());
                var effects = named(roaming);
                assertEquals(11F, effects.get("before"));
                assertEquals(23F, effects.get("argument"));
                for (String skipped : List.of("tail", "entered", "result", "after")) {
                    assertEquals(0F, effects.getOrDefault(skipped, 0F), skipped);
                }
                assertEquals(2, fixture.module.boundInterpreterProgramCount());
                assertTrue(fixture.module.statementWarnings().isEmpty());
            }
            trace.flush();
            assertEquals(0, trace.count(Level.ERROR, "mol-gui-invalid"));
        }
    }

    @Test
    void interruptedPreparationIsCountedAsCancellation(@TempDir Path root) throws Exception {
        try (var fixture = new Fixture(root, "1", StringDataProto.newBuilder().build());
            var runtime = fixture.runtime(Map.of()); var trace = new TraceTestScope()) {
            trace.client().set(TraceCategory.RESOURCE, true);
            var program = fixture.module.requireFloatProgram(sample());
            var context = trace.client().context();
            try (var ignored = StorageTrace.use(context)) {
                Thread.currentThread().interrupt();
                try {
                    var failure = assertThrows(ExecutionFailure.class,
                        () -> runtime.observe(fixture.inputs(), evaluation -> evaluation.evaluate(program)));
                    assertInstanceOf(CancellationException.class, failure.getCause());
                } finally {
                    Thread.interrupted();
                }
            }
            trace.flush();
            assertEquals(0, fixture.module.boundInterpreterProgramCount());
            assertEquals(1, trace.count(Level.INFO, "mol-gui-abort"));
            assertEquals(0, trace.count(Level.INFO, "mol-gui-fail"));
            assertTrue(trace.events().stream().noneMatch(event -> event.getLevel() == Level.ERROR));
        }
    }

    @Test
    void repeatedExpressionsInOneRoundInitializeLocalsAndKeepInstanceState(@TempDir Path root) throws Exception {
        try (var fixture = new Fixture(root, "t.saved=1; v.count=(v.count??0)+1; r.used=v.count; return t.saved;",
            StringDataProto.newBuilder().build()); var runtime = fixture.runtime(Map.of())) {
            var program = fixture.module.requireFloatProgram(sample());
            runtime.observe(fixture.inputs(), evaluation -> {
                assertEquals(1F, evaluation.evaluate(program));
                assertEquals(1F, evaluation.evaluate(program));
                return null;
            });
            assertEquals(Map.of("used", 2F), named(runtime.roamingState().orElseThrow()));
            assertEquals(1F, runtime.<Float>observe(fixture.inputs(), evaluation -> evaluation.evaluate(program)));
            assertEquals(Map.of("used", 3F), named(runtime.roamingState().orElseThrow()));
        }
    }

    @Test
    void sharedProgramsKeepPrivateVariablesAndConsumeOnlyCalledFunctions(@TempDir Path root) throws Exception {
        var strings = StringDataProto.newBuilder()
            .addUserFunctions(function("called", "v.count=(v.count??0)+1; r.used=v.count; return v.count;"))
            .addUserFunctions(function("unused", "return 99;")).build();
        try (var fixture = new Fixture(root, "fn.called()", strings); var first = fixture.runtime(Map.of());
            var second = fixture.runtime(Map.of())) {
            var module = fixture.module;
            assertEquals(0, module.boundInterpreterProgramCount());
            assertEquals(2, fixture.store.activeUses());
            var program = module.requireFloatProgram(sample());
            assertInstanceOf(ProgramBinding.Interpreted.class, program.binding());
            assertThrows(IllegalStateException.class, program::reference);
            assertEquals(1F, first.<Float>observe(fixture.inputs(), evaluation -> evaluation.evaluate(program)));
            assertEquals(2, module.boundInterpreterProgramCount());
            assertEquals(2F, first.<Float>observe(fixture.inputs(), evaluation -> evaluation.evaluate(program)));
            assertEquals(1F, second.<Float>observe(fixture.inputs(), evaluation -> evaluation.evaluate(program)));
            assertEquals(Map.of("used", 2F), named(first.roamingState().orElseThrow()));
            assertEquals(Map.of("used", 1F), named(second.roamingState().orElseThrow()));
            assertThrows(IllegalStateException.class,
                () -> first.prepareTransient(first.generation(), "1", TransientExpressionSession.Privilege.LOCAL_WATCH,
                    TransientExpressionSession.Purpose.WATCH, "test:gui"));
        }
    }

    @Test
    void dispatchesTypedEventArgumentsInTheInterpreter(@TempDir Path root) throws Exception {
        var strings = StringDataProto.newBuilder().addUserFunctions(function("@player_init", "v.value=3;"))
            .addUserFunctions(function("@sync", "r.sync=args[0];"))
            .addUserFunctions(function("@player_update", "r.update=args[0];")).build();
        try (var fixture = new Fixture(root, "v.value", strings)) {
            var module = fixture.module;
            var handlers = Map.<String, List<EventProgram>>of("player_init",
                List.of(module.requireEventProgram(event("player_init", ProgramRole.EVENT_PLAYER_INIT))), "sync",
                List.of(module.requireEventProgram(event("sync", ProgramRole.EVENT_SYNC))), "player_update",
                List.of(module.requireEventProgram(event("player_update", ProgramRole.EVENT_PLAYER_UPDATE))));
            try (var runtime = fixture.runtime(handlers)) {
                runtime.update(fixture.inputs(), evaluation -> {
                    evaluation.dispatchPlayerInit();
                    return null;
                });
                assertEquals(3F, runtime.<Float>observe(fixture.inputs(),
                    evaluation -> evaluation.evaluate(module.requireFloatProgram(sample()))));
                runtime.action(fixture.inputs(), evaluation -> {
                    evaluation.dispatchSync(EventArguments.sync(9F));
                    evaluation.dispatchPlayerUpdate(true);
                    return null;
                });
                assertEquals(Map.of("sync", 9F, "update", 1F), named(runtime.roamingState().orElseThrow()));
            }
            assertEquals(0, fixture.store.activeUses());
        }
    }

    @Test
    void failureKeepsEarlierWritesAndStopsTheCurrentHandler(@TempDir Path root) throws Exception {
        var strings = StringDataProto.newBuilder().addUserFunctions(function("@player_init", """
            ysm.play_sound(0,'before'); r.first=7; v.text='bad'; v.text.field=1;
            ysm.play_sound(0,'after');
            """)).build();
        try (var fixture = new Fixture(root, "1", strings)) {
            var module = fixture.module;
            var handlers = Map.<String, List<EventProgram>>of("player_init",
                List.of(module.requireEventProgram(event("player_init", ProgramRole.EVENT_PLAYER_INIT))));
            var owner = new RecordingSoundOwner(fixture.subject);
            owner.preview.setInteractive(true);
            try (var runtime = fixture.runtime(handlers, owner); var other = fixture.runtime(Map.of())) {
                var failure =
                    assertThrows(ExecutionFailure.class, () -> runtime.update(fixture.inputs(), evaluation -> {
                        evaluation.setAnimationContext(new com.elfmcys.ysm.expression.host.AnimationExecutionState());
                        evaluation.dispatchPlayerInit();
                        return null;
                    }));
                assertEquals(ExecutionFailure.Reason.INSTANCE_EXECUTION, failure.reason());
                assertInstanceOf(dev.semaweave.interpreter.InterpreterTypeException.class, failure.getCause());
                assertEquals(List.of("before"), owner.startedSounds());
                assertEquals(Map.of("first", 7F), named(runtime.roamingState().orElseThrow()));
                assertEquals(1, module.boundInterpreterProgramCount());
                assertEquals(1F, other.<Float>observe(fixture.inputs(),
                    evaluation -> evaluation.evaluate(module.requireFloatProgram(sample()))));
            }
        }
    }

    @Test
    void calledFunctionFailureKeepsOnlyTopAttributionAndOriginalCause(@TempDir Path root) throws Exception {
        var strings = StringDataProto.newBuilder()
            .addUserFunctions(function("bad", "v.text='bad'; v.text.field=1; return 0;")).build();
        var reports = new ArrayList<org.apache.logging.log4j.core.LogEvent>();
        var capture =
            new org.apache.logging.log4j.core.appender.AbstractAppender("interpreter-failure", null, null, true) {
                @Override
                public void append(org.apache.logging.log4j.core.LogEvent event) {
                    if (event.getMessage().getFormattedMessage().startsWith("Molang execution failure:"))
                        reports.add(event.toImmutable());
                }
            };
        var logger = (org.apache.logging.log4j.core.Logger)com.elfmcys.ysm.YesSteveModel.LOGGER;
        capture.start();
        logger.addAppender(capture);
        try (var fixture = new Fixture(root, "fn.bad()", strings); var runtime = fixture.runtime(Map.of())) {
            var program = fixture.module.requireFloatProgram(sample());
            var failure = assertThrows(ExecutionFailure.class,
                () -> runtime.observe(fixture.inputs(), evaluation -> evaluation.evaluate(program)));
            assertEquals("main/animation/main/idle/blend-weight", failure.provenance().programLocation());
            assertEquals(program.binding().programId(), failure.provenance().programId());
            assertInstanceOf(dev.semaweave.interpreter.InterpreterTypeException.class, failure.getCause());
            assertNull(failure.getCause().getCause());
            assertEquals(1, reports.size());
            assertSame(failure.getCause(), reports.get(0).getThrown());
            assertTrue(
                reports.get(0).getMessage().getFormattedMessage().contains(failure.provenance().programLocation()));
        } finally {
            logger.removeAppender(capture);
            capture.stop();
        }
    }

    @Test
    void nonReferenceArrowUsesTheInstanceFailureExitAndKeepsOnlyEarlierEffects(@TempDir Path root) throws Exception {
        try (var fixture =
            new Fixture(root, "r.first=7;v.reference=1;v.reference->query.position(0);r.after=9;return 0;",
                StringDataProto.newBuilder().build());
            var runtime = fixture.runtime(Map.of())) {
            var program = fixture.module.requireFloatProgram(sample());
            var failure = assertThrows(ExecutionFailure.class,
                () -> runtime.observe(fixture.inputs(), evaluation -> evaluation.evaluate(program)));
            assertEquals(ExecutionFailure.Reason.INSTANCE_EXECUTION, failure.reason());
            assertInstanceOf(dev.semaweave.interpreter.InterpreterTypeException.class, failure.getCause());
            assertEquals("main/animation/main/idle/blend-weight", failure.provenance().programLocation());
            assertEquals(Map.of("first", 7F, "after", 0F), named(runtime.roamingState().orElseThrow()));
        }
    }

    @Test
    void rejectedInstallationReturnsItsUseAndKeepsInstalledInstances(@TempDir Path root) throws Exception {
        var strings = StringDataProto.newBuilder().addUserFunctions(function("@sync", "r.used=1;")).build();
        try (var fixture = new Fixture(root, "2", strings); var runtime = fixture.runtime(Map.of());
            var other = fixture.runtime(Map.of())) {
            var module = fixture.module;
            var generation = runtime.generation();
            var wrongHandlers = Map.<String, List<EventProgram>>of("player_init",
                List.of(module.requireEventProgram(event("sync", ProgramRole.EVENT_SYNC))));
            try (var invalid = new Fixture(root.resolve("invalid"), "2", strings)) {
                var rejected = TestExpressionModules.store(invalid.module, wrongHandlers);
                assertThrows(IllegalArgumentException.class,
                    () -> runtime.prepare(rejected, TestComponentHolders.linkageScope(), RoamingRole.PRODUCER));
                rejected.close();
                assertEquals(0, rejected.activeUses());
            }
            assertEquals(2, fixture.store.activeUses());
            assertEquals(generation, runtime.generation());
            assertEquals(0, module.boundInterpreterProgramCount());

            var program = module.requireFloatProgram(sample());
            assertEquals(2F, runtime.<Float>observe(fixture.inputs(), evaluation -> evaluation.evaluate(program)));
            assertEquals(2F, other.<Float>observe(fixture.inputs(), evaluation -> evaluation.evaluate(program)));
        }
    }

    @Test
    void functionDepthEndsOnlyTheCurrentExpressionAndRestoresTheSourceFrame(@TempDir Path root) throws Exception {
        var strings = StringDataProto.newBuilder().addUserFunctions(userFunction("recur", """
            r.depth=r.depth+1;
            r.depth<32 ? {return fn.recur(0);} : {r.reached=fn.recur((1)[r.argument=23])+(1)[r.tail=37];};
            r.after_body=47;
            return 31;
            """)).addUserFunctions(userFunction("read_before", "return v.before;"))
            .addUserFunctions(function("@player_update", "r.after=fn.read_before()+args[0];")).build();
        try (var fixture = new Fixture(root, "v.before=11; fn.recur(0); r.after_call=41; return 43;", strings)) {
            var module = fixture.module;
            var handlers = Map.<String, List<EventProgram>>of("player_update",
                List.of(module.requireEventProgram(event("player_update", ProgramRole.EVENT_PLAYER_UPDATE))));
            try (var runtime = fixture.runtime(handlers)) {
                var roaming = runtime.roamingState().orElseThrow();
                runtime.update(fixture.inputs(), evaluation -> {
                    assertEquals(0F, evaluation.evaluate(module.requireFloatProgram(sample())));
                    assertTrue(evaluation.failure().isEmpty());
                    evaluation.dispatchPlayerUpdate(true);
                    return null;
                });
                assertSame(roaming, runtime.roamingState().orElseThrow());
                var effects = named(roaming);
                assertEquals(32F, effects.get("depth"));
                assertEquals(12F, effects.get("after"));
                for (String skipped : List.of("argument", "tail", "reached", "after_body", "after_call")) {
                    assertEquals(0F, effects.getOrDefault(skipped, 0F), skipped);
                }
                assertTrue(module.statementWarnings().isEmpty());
            }
        }
    }

    @Test
    void booleanControllerEntryReturnsTrueAndFalseFromPrivateDynamicState(@TempDir Path root) throws Exception {
        var condition =
            EncodedProgramMapper.toProto(new MolangFrontend().compile("v.toggle=!(v.toggle??false); return v.toggle;",
                MolangFrontend.SourceMode.EXPRESSION, new MolangFrontend.SourceLocation("test/transition")).program());
        var controllers = AnimationControllerFileProto.newBuilder().addControllers(AnimationControllerProto.newBuilder()
            .setName("main").setDefaultState("default")
            .addStates(StateProto.newBuilder().setName("default")
                .addTransitions(TransitionProto.newBuilder().setDst("next").setCondition(condition).build()).build())
            .addStates(StateProto.newBuilder().setName("next").build()).build()).build();
        try (var fixture = new Fixture(root, "0", StringDataProto.newBuilder().build(), controllers);
            var runtime = fixture.runtime(Map.of())) {
            var location = new ModelProgramInventory.SemanticLocation("player", ExpressionSet.MAIN,
                "controller/main/main/state/default/transition", ProgramRole.CONTROLLER_TRANSITION, "next:0");
            var program = fixture.module.requireBooleanProgram(location, condition);
            assertTrue(runtime.<Boolean>observe(fixture.inputs(), evaluation -> evaluation.evaluate(program)));
            assertFalse(runtime.<Boolean>observe(fixture.inputs(), evaluation -> evaluation.evaluate(program)));
            assertTrue(runtime.<Boolean>observe(fixture.inputs(), evaluation -> evaluation.evaluate(program)));
            assertEquals(1, fixture.module.boundInterpreterProgramCount());
        }
    }

    @Test
    void submitsStateAndEntryScriptSoundsOnlyDuringCurrentPreviewInteraction(@TempDir Path root) throws Exception {
        var raw = new Gson().fromJson("""
            {"animation_controllers":{"main":{"states":{
              "default":{
                "on_entry":["r.entries=r.entries+1; ysm.play_sound(0,'entry');"],
                "sound_effects":[{"effect":"second"},{"effect":" "},{"effect":"missing"},{"effect":"first"}],
                "transitions":[{"middle":"(v.step??0)==1"}]
              },
              "middle":{
                "sound_effects":[{"effect":"middle"}],
                "transitions":[{"default":"(v.step??0)==2"}]
              }
            }}}}
            """, AnimationControllerFile.class);
        var source = AnimationControllerBuilder.build(raw);
        try (var fixture =
            new Fixture(root, "return v.step=(v.step??0)+1;", StringDataProto.newBuilder().build(), source)) {
            var owner = new RecordingSoundOwner(fixture.subject);
            try (var runtime = fixture.runtime(Map.of(), owner); var preparation = fixture.store.prepare()) {
                var definition = AnimationProtoMapper.controllerFile(source, "main", preparation.programBinder())
                    .animationControllers().get("main");
                var controller = new BedrockAnimationController<>(owner, "main", 0);
                controller.updateModel(List.of(), definition);
                var step = fixture.module.requireFloatProgram(sample());

                updateController(fixture, runtime, controller, owner, 0, null);
                assertEquals(Map.of("entries", 1F), named(runtime.roamingState().orElseThrow()));
                assertTrue(owner.lookups.isEmpty());

                owner.preview.setInteractive(true);
                updateController(fixture, runtime, controller, owner, 1, null);
                assertTrue(owner.lookups.isEmpty());

                updateController(fixture, runtime, controller, owner, 2, step);
                assertEquals("middle", controller.getStateName());
                updateController(fixture, runtime, controller, owner, 3, step);
                assertEquals("default", controller.getStateName());
                updateController(fixture, runtime, controller, owner, 4, null);
                assertEquals(List.of("middle", "entry", "second", "missing", "first"), owner.lookups);
                assertEquals(List.of("middle", "entry", "second", "first"), owner.startedSounds());
                assertEquals(Map.of("entries", 2F), named(runtime.roamingState().orElseThrow()));

                var global = new SoundInstanceManager();
                assertTrue(global.playSound(owner, ModelSoundId.numeric(1), "global", false,
                    control -> control.setLooping(true)));
                var otherOwner = new RecordingSoundOwner(fixture.subject);
                otherOwner.preview.setInteractive(true);
                assertTrue(
                    new SoundInstanceManager().playSound(otherOwner, ModelSoundId.numeric(1), "other", false, null));

                owner.preview.setInteractive(false);
                assertFalse(owner.canPlayModelSound());
                assertTrue(owner.playbacks.stream().allMatch(ICanStopSound::isPlaybackStopped));
                assertFalse(otherOwner.playbacks.get(0).isPlaybackStopped());
                assertFalse(global.playSound(owner, ModelSoundId.numeric(1), "muted", false, null));

                owner.preview.setInteractive(true);
                updateController(fixture, runtime, controller, owner, 5, null);
                assertEquals(List.of("middle", "entry", "second", "first", "global"), owner.startedSounds());
                assertTrue(global.playSound(owner, ModelSoundId.numeric(1), "fresh", false, null));
                assertFalse(owner.playbacks.get(owner.playbacks.size() - 1).isPlaybackStopped());
            }
        }
    }

    private static void updateController(Fixture fixture, EntityExpressionRuntime runtime,
        BedrockAnimationController<RecordingSoundOwner> controller, RecordingSoundOwner owner, int tick,
        FloatExpression step) {
        runtime.update(fixture.inputs(), evaluation -> {
            if (step != null)
                evaluation.evaluate(step);
            var event =
                new AnimationEvent<>(owner, tick, 0, 0, RenderContext.levelImmutable(), new EntityModelData(), null);
            controller.process(event, evaluation, owner.canPlayModelSound());
            evaluation.failure().ifPresent(cause -> fail("controller execution at tick " + tick, cause));
            return null;
        });
    }

    private static ModelProgramInventory.SemanticLocation sample() {
        return new ModelProgramInventory.SemanticLocation("player", ExpressionSet.MAIN,
            "animation/main/idle/blend-weight", ProgramRole.ANIMATION_SAMPLE, "");
    }

    private static ModelProgramInventory.SemanticLocation event(String name, ProgramRole role) {
        return new ModelProgramInventory.SemanticLocation("player", ExpressionSet.MAIN, "function/@" + name, role,
            name + ":0");
    }

    private static UserFunctionProto function(String name, String source) throws Exception {
        return function(name, source, MolangFrontend.SourceMode.EXPRESSION);
    }

    private static UserFunctionProto userFunction(String name, String source) throws Exception {
        return function(name, source, MolangFrontend.SourceMode.USER_FUNCTION);
    }

    private static UserFunctionProto function(String name, String source, MolangFrontend.SourceMode mode)
        throws Exception {
        var encoded = EncodedProgramMapper.toProto(
            new MolangFrontend().compile(source, mode, new MolangFrontend.SourceLocation("test/" + name)).program());
        return UserFunctionProto.newBuilder().setName(name).setBody(encoded).build();
    }

    private static StringDataProto functionAcquisitionSources(UserFunctionProto selected) throws Exception {
        return StringDataProto.newBuilder().addUserFunctions(selected)
            .addUserFunctions(userFunction("good", "r.good_calls=r.good_calls+1; return 31;"))
            .addUserFunctions(function("@player_update", FUNCTION_ACQUISITION_HANDLER)).build();
    }

    private static void dispatchUpdate(Fixture fixture, RecordingSoundOwner owner, boolean callSelected) {
        owner.updateExpressions(fixture.inputs(), evaluation -> {
            evaluation.dispatchPlayerUpdate(callSelected);
            return null;
        });
    }

    private static final class RecordingSoundOwner extends GuiExpressionTestEntity {
        private final PreviewSoundPlayback preview = new PreviewSoundPlayback();
        private final List<String> lookups = new ArrayList<>();
        private final List<RecordedPlayback> playbacks = new ArrayList<>();

        private RecordingSoundOwner(Entity subject) {
            super(subject);
        }

        private List<String> startedSounds() {
            return playbacks.stream().map(playback -> playback.name).toList();
        }

        @Override
        public boolean canPlayModelSound() {
            return preview.isInteractive();
        }

        @Override
        public void trackModelSound(ICanStopSound playback) {
            preview.track(playback);
        }

        @Override
        public Optional<AudioPlaybackFactory> getSoundPlayback(String name) {
            lookups.add(name);
            if (name.equals("missing"))
                return Optional.empty();
            return Optional.of(control -> {
                var playback = new RecordedPlayback(name);
                playbacks.add(playback);
                return playback;
            });
        }

        private static final class RecordedPlayback implements ICanStopSound {
            private final String name;
            private boolean stopped;

            private RecordedPlayback(String name) {
                this.name = name;
            }

            @Override
            public void setStopped() {
                stopped = true;
            }

            @Override
            public boolean isPlaybackStopped() {
                return stopped;
            }
        }

        @Override
        public int getFrameRateLimit() {
            return 60;
        }

        @Override
        public ResourceLocation getTextureLocation() {
            throw new UnsupportedOperationException();
        }

        @Override
        public float getWidthScale() {
            return 1;
        }

        @Override
        public float getHeightScale() {
            return 1;
        }

        @Override
        public Animation getAnimation(String name) {
            return null;
        }

    }

    private static final class Fixture implements AutoCloseable {
        private final RenderTargetExpressionModule module;
        private AnimationStore store;
        private final Entity subject;
        private final List<ComponentScope> componentScopes = new ArrayList<>();

        Fixture(Path root, String source, StringDataProto strings) throws Exception {
            this(root, source, strings, null);
        }

        Fixture(Path root, String source, StringDataProto strings, AnimationControllerFileProto controllers)
            throws Exception {
            this(root, source, strings, controllers, ExpressionHost.create(HostAvailability.none()), null);
        }

        Fixture(Path root, String source, StringDataProto strings, AnimationControllerFileProto controllers,
            ExpressionHost host, com.elfmcys.ysm.expression.host.ExpressionBinding binding) throws Exception {
            subject = (Entity)com.elfmcys.ysm.util.UnsafeUtil.getUnsafe().allocateInstance(ArmorStand.class);
            var cache = track(new AtomicSharedCache(root));
            var factory = new RenderTargetExpressionModuleFactory(track(new ExpressionArtifactStore(root, cache)),
                new AnimationInputStore(root, cache), host, new ExpressionEngineMetrics());
            var encoded = EncodedProgramMapper.toProto(new MolangFrontend()
                .compile(source, MolangFrontend.SourceMode.EXPRESSION, new MolangFrontend.SourceLocation("test/sample"))
                .program());
            var animation = AnimationProto.newBuilder().setName("idle").setLength(0)
                .setBlendWeight(ExpressionValueProto.newBuilder().setProgram(encoded).build()).build();
            var definition = ModelDataProto.newBuilder().putAnimationFiles("main",
                AnimationFileProto.newBuilder().addAnimations(animation).build());
            if (controllers != null)
                definition.putAnimationControllers("main", controllers);
            module = factory.createSet(() -> false, new Hash256(new byte[Hash256.SIZE]), "player", ExpressionSet.MAIN,
                binding == null ? factory.linkInterpreterBinding(factory.expressionBinding()) : binding,
                definition.build(), strings, SettingsProto.newBuilder().build(), new byte[0], ModelResourcePurpose.GUI,
                CompilerOptions.DEFAULT, null, null, "preview/fox.ysm");
            module.requireFloatProgram(sample(), encoded);
            assertTrue(module.interpreted());
        }

        EntityExpressionRuntime.InvocationInputs inputs() {
            return new EntityExpressionRuntime.InvocationInputs(new InvocationInputs<Entity>() {
                @Override
                public Entity entity() {
                    return subject;
                }
            });
        }

        EntityExpressionRuntime runtime(Map<String, List<EventProgram>> handlers) {
            return runtime(handlers, TestComponentHolders.owner(subject));
        }

        EntityExpressionRuntime runtime(Map<String, List<EventProgram>> handlers, AnimatableEntity<?> owner) {
            var runtime = new EntityExpressionRuntime();
            var installedStore = store(handlers);
            var components = installedStore.prepareComponents(owner, null);
            try {
                runtime.replace(installedStore, components, RoamingRole.PRODUCER);
                componentScopes.add(components);
                return runtime;
            } catch (Throwable failure) {
                components.invalidate();
                runtime.close();
                throw failure;
            }
        }

        AnimationStore store(Map<String, List<EventProgram>> handlers) {
            if (store == null)
                store = TestExpressionModules.store(module, handlers);
            return store;
        }

        @Override
        public void close() {
            componentScopes.forEach(ComponentScope::invalidate);
            if (store != null)
                store.close();
            else
                module.close();
        }
    }
}
