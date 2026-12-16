package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool;
import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.host.ExecutionFailure;
import com.elfmcys.ysm.expression.host.ExpressionBinding;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.HostAvailability;
import com.elfmcys.ysm.expression.host.InvocationInputs;
import com.elfmcys.ysm.expression.host.TestComponentHolders;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.format.schema.baked.asset.BakedAnimationSet;
import com.elfmcys.ysm.format.schema.baked.asset.BakedAssetView;
import com.elfmcys.ysm.format.schema.model.ModelOriginVersion;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.BoneKeyFrame;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailureGate;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.render.AnimationInputStore;
import com.elfmcys.ysm.model.resource.client.render.DefaultAnimationRuntime;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.ModelHashing;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneAnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.data.UserFunctionProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;
import dev.semaweave.RoamingRole;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.elfmcys.ysm.testutil.DerivedStorageTestScope.track;
import static org.junit.jupiter.api.Assertions.*;

public final class DefaultAnimationInputTest {
    private final MolangFrontend frontend = new MolangFrontend();

    @Test
    void receivingOptionsCoverBothAotSetsDefaultsPublicFunctionsAndFrozenTransient(@TempDir Path cache)
        throws Exception {
        var source = defaults("1/0+11");
        var factory = factory(cache);
        for (boolean enabled : List.of(false, true)) {
            var options = new dev.semaweave.compilation.CompilerOptions(enabled);
            for (var set : ExpressionSet.values()) {
                for (var purpose : List.of(ModelResourcePurpose.FULL)) {
                    try (
                        var cold = module(factory, source, "player", set, "1/0+5", purpose, factory.expressionBinding(),
                            options);
                        var warm = module(factory, source, "player", set, "1/0+5", purpose, factory.expressionBinding(),
                            options);
                        var runtime = runtime(warm)) {
                        assertEquals(options, cold.diagnostics().identity().expected().options());
                        assertEquals(options, warm.diagnostics().identity().expected().options());
                        assertEquals(cold.diagnostics().identity(), warm.diagnostics().identity());
                        if (enabled) {
                            assertEquals(5f, evaluate(runtime, warm, false));
                            assertEquals(11f, evaluate(runtime, warm, true));
                        } else {
                            for (boolean borrowed : List.of(false, true)) {
                                var failure =
                                    assertThrows(ExecutionFailure.class, () -> evaluate(runtime, warm, borrowed));
                                assertInstanceOf(dev.semaweave.ValueContractException.class, failure.getCause());
                            }
                        }
                        try (var transientCode = runtime.compileTransient(runtime.generation(),
                            "return 1/0+fn.common();", TransientExpressionSession.Privilege.LOCAL_WATCH,
                            TransientExpressionSession.Purpose.WATCH, "fixture:division", () -> false)) {
                            var inputs = new EntityExpressionRuntime.InvocationInputs(
                                new InvocationInputs<net.minecraft.world.entity.Entity>() {});
                            if (enabled)
                                assertEquals(5f, runtime.executeTransient(inputs, transientCode));
                            else {
                                var failure = assertThrows(ExecutionFailure.class,
                                    () -> runtime.executeTransient(inputs, transientCode));
                                assertInstanceOf(dev.semaweave.ValueContractException.class, failure.getCause());
                            }
                            runtime.install(
                                runtime.prepare(cold, TestComponentHolders.linkageScope(), RoamingRole.PRODUCER),
                                () -> {
                                });
                            assertThrows(IllegalStateException.class,
                                () -> runtime.executeTransient(new EntityExpressionRuntime.InvocationInputs(
                                    new InvocationInputs<net.minecraft.world.entity.Entity>() {}), transientCode));
                        }
                    }
                }
            }
        }
    }

    @Test
    void guiReceivingOptionsApplyToLocalAndDefaultFunctionsWithoutAot(@TempDir Path cache) throws Exception {
        var source = defaults("1/0+11");
        var factory = factory(cache);
        for (boolean enabled : List.of(false, true)) {
            var options = new dev.semaweave.compilation.CompilerOptions(enabled);
            try (var module = module(factory, source, "player", ExpressionSet.MAIN, "1/0+5", ModelResourcePurpose.GUI,
                factory.expressionBinding(), options)) {
                assertTrue(module.interpreted());
                for (boolean borrowed : List.of(false, true)) {
                    try (var runtime = runtime(module)) {
                        if (enabled)
                            assertEquals(borrowed ? 11F : 5F, evaluate(runtime, module, borrowed));
                        else {
                            var failure =
                                assertThrows(ExecutionFailure.class, () -> evaluate(runtime, module, borrowed));
                            assertInstanceOf(dev.semaweave.ValueContractException.class, failure.getCause());
                        }
                    }
                }
            }
        }
    }

    @Test
    void guiCachesLocalAndFallbackTracksWithTheSameNameUnderTheirActualSource(@TempDir Path cache) throws Exception {
        var factory = factory(cache);
        try (var store = module(factory, defaults("11"), "player", ExpressionSet.MAIN, "5", ModelResourcePurpose.GUI);
            var runtime = runtime(store)) {
            var local = store.resolve("idle");
            assertFalse(local.fallback());
            var sourceFailure = new IllegalArgumentException("failed local source");
            var fallback = store.view(name -> new ModelResourceFailureGate() {
                @Override
                public Optional<Throwable> failure() {
                    return Optional.of(sourceFailure);
                }

                @Override
                public void fail(Throwable cause) {
                    org.junit.jupiter.api.Assertions.fail("Unexpected source read", cause);
                }
            }).resolve("idle");
            assertTrue(fallback.fallback());
            assertFalse(fallback.cacheable());
            var localBone = local.animation().boneAnimations.get(0);
            var fallbackBone = fallback.animation().boneAnimations.get(0);
            var inputs = new EntityExpressionRuntime.InvocationInputs(
                new InvocationInputs<net.minecraft.world.entity.Entity>() {});
            runtime.observe(inputs, evaluation -> {
                BoneKeyFrame localFrame = localBone.positionCursor(evaluation).search(0);
                BoneKeyFrame fallbackFrame = fallbackBone.positionCursor(evaluation).search(0);
                assertNotSame(localFrame, fallbackFrame);
                assertEquals(5f, localFrame.getLerpPoint(evaluation, 0, new Vector3f()).x);
                assertEquals(11f, fallbackFrame.getLerpPoint(evaluation, 0, new Vector3f()).x);
                assertSame(localFrame, localBone.positionCursor(evaluation).search(0));
                assertSame(fallbackFrame, fallbackBone.positionCursor(evaluation).search(0));
                return null;
            });
        }
    }

    @Test
    void sourceFunctionsAndMutableStateStayIndependentAcrossModelsAndInstances(@TempDir Path cache) throws Exception {
        var source = defaults("11");
        var factory = factory(cache);
        try (var first = module(factory, source, "player", ExpressionSet.MAIN, "101", ModelResourcePurpose.FULL);
            var second = module(factory, source, "player", ExpressionSet.MAIN, "202", ModelResourcePurpose.FULL);
            var firstRuntime = runtime(first); var anotherRuntime = runtime(first);
            var secondRuntime = runtime(second)) {
            assertEquals(101F, evaluate(firstRuntime, first, false));
            assertEquals(202F, evaluate(secondRuntime, second, false));
            assertEquals(11F, evaluate(firstRuntime, first, true));
            assertEquals(22F, evaluate(firstRuntime, first, true));
            assertEquals(11F, evaluate(anotherRuntime, first, true));
            assertEquals(11F, evaluate(secondRuntime, second, true));
            assertTrue(first.statementWarnings().isEmpty());
            assertTrue(second.statementWarnings().isEmpty());
        }
    }

    @Test
    void borrowedCallableWarningNamesItsOriginalDualRoleDeclaration(@TempDir Path cache) throws Exception {
        var input = defaults("11");
        var source = new Source(input.id(), input.definition(),
            StringDataProto.newBuilder().addUserFunctions(function("common@player_update", "q.anim_time=1;return 11;"))
                .addUserFunctions(function("common@sync", "99")).build(),
            input.animations());
        for (var purpose : List.of(ModelResourcePurpose.FULL, ModelResourcePurpose.GUI)) {
            try (var store = module(factory(cache), source, "projectile/0000", ExpressionSet.MAIN, "101", purpose);
                var runtime = runtime(store)) {
                assertEquals(101F, evaluate(runtime, store, false));
                assertEquals(11F, evaluate(runtime, store, true));
                var warnings = store.statementWarnings();
                assertEquals(1, warnings.size());
                assertEquals("projectile%2F0000/default/function/fallback/" + source.id()
                    + "/projectile%2F0000/main/common%40player_update/callable", warnings.get(0).sourceLocation());
                assertEquals("r0", warnings.get(0).nodePath());
            }
        }
    }

    @Test
    void defaultVersionAndNonPlayerSetsCompileTheirOwnMeaning(@TempDir Path cache) throws Exception {
        var old = defaults("11");
        var replacement = defaults("29");
        var factory = factory(cache);
        for (var target : List.of("projectile/0000", "vehicle/0000")) {
            for (var set : ExpressionSet.values()) {
                for (var purpose : ModelResourcePurpose.values()) {
                    try (var before = module(factory, old, target, set, "101", purpose);
                        var after = module(factory, replacement, target, set, "101", purpose);
                        var beforeRuntime = runtime(before); var afterRuntime = runtime(after)) {
                        assertEquals(11F, evaluate(beforeRuntime, before, true));
                        assertEquals(29F, evaluate(afterRuntime, after, true));
                        assertEquals(101F, evaluate(afterRuntime, after, false));
                        if (purpose == ModelResourcePurpose.FULL)
                            assertNotEquals(before.diagnostics().identity().cacheKey(),
                                after.diagnostics().identity().cacheKey());
                    }
                }
            }
        }
    }

    @Test
    void defaultOriginUsesFunctionsFromTheCurrentComposition(@TempDir Path cache) throws Exception {
        var base = defaults("11");
        var source = new Source(hash("without-functions"), base.definition(), null, base.animations());
        var factory = factory(cache);
        for (var purpose : ModelResourcePurpose.values()) {
            try (var module = module(factory, source, "projectile/0000", ExpressionSet.FP_ARM, "41", purpose);
                var runtime = runtime(module)) {
                assertEquals(41F, evaluate(runtime, module, true));
                assertTrue(module.statementWarnings().isEmpty());
            }
        }
    }

    @Test
    void purposeArtifactsCoexistAcrossRepeatedPreparation(@TempDir Path cache) throws Exception {
        var source = defaults("11");
        var factory = factory(cache);
        try (var full = module(factory, source, "player", ExpressionSet.MAIN, "101", ModelResourcePurpose.FULL);
            var gui = module(factory, source, "player", ExpressionSet.MAIN, "101", ModelResourcePurpose.GUI);
            var fullWarm = module(factory, source, "player", ExpressionSet.MAIN, "101", ModelResourcePurpose.FULL);
            var guiWarm = module(factory, source, "player", ExpressionSet.MAIN, "101", ModelResourcePurpose.GUI);
            var fullRuntime = runtime(fullWarm); var guiRuntime = runtime(guiWarm)) {
            assertTrue(gui.interpreted());
            assertTrue(guiWarm.interpreted());
            assertEquals(full.diagnostics().identity().cacheKey(), fullWarm.diagnostics().identity().cacheKey());
            assertNotSame(gui.metadata().executionGeneration(), guiWarm.metadata().executionGeneration());
            assertEquals(11F, evaluate(fullRuntime, fullWarm, true));
            assertEquals(11F, evaluate(guiRuntime, guiWarm, true));
        }
    }

    @Test
    void borrowsOneReopenedDefaultInputForBothReceivingVersionsAndExecutionPurposes(@TempDir Path root)
        throws Exception {
        var localCache = track(new AtomicSharedCache(root));
        var inputs = new AnimationInputStore(root, localCache);
        var artifacts = track(new ExpressionArtifactStore(root, localCache));
        var factory = new RenderTargetExpressionModuleFactory(artifacts, inputs,
            ExpressionHost.create(HostAvailability.none()), new ExpressionEngineMetrics());
        var definition = ModelDataProto.newBuilder()
            .putAnimationFiles("main", AnimationFileProto.newBuilder()
                .addAnimations(animation("borrowed", "1/0"), animation("zero", "0/0"), animation("idle", "99")).build())
            .build();
        var defaultId = hash("independent-default");
        var request = AnimationInputStore.prepare(defaultId, "player", ExpressionSet.MAIN, definition);
        inputs.acquire(request);
        inputs.awaitPersistence();
        inputs.clearMemory();
        var input = inputs.acquire(request);
        assertEquals(AnimationInputStore.Source.DISK, input.source());
        var defaults = new Source(defaultId, definition, null, input.animations());
        for (var purpose : ModelResourcePurpose.values()) {
            for (var origin : List.of("2.7.0", "3.0.0")) {
                var legacy = ModelOriginVersion.usesDivZeroFallback(origin);
                var options = new dev.semaweave.compilation.CompilerOptions(legacy);
                try (var receiver = module(factory, defaults, "player", ExpressionSet.MAIN, "7", purpose,
                    factory.expressionBinding(), options); var runtime = runtime(receiver)) {
                    assertEquals(7F, evaluate(runtime, receiver, false));
                    assertEquals(0, Float.floatToRawIntBits(evaluate(runtime, receiver, "zero")));
                    if (legacy)
                        assertEquals(0, Float.floatToRawIntBits(evaluate(runtime, receiver, true)));
                    else
                        assertInstanceOf(dev.semaweave.ValueContractException.class,
                            assertThrows(ExecutionFailure.class, () -> evaluate(runtime, receiver, true)).getCause());
                    inputs.awaitPersistence();
                    var local = AnimationInputStore.prepare(receiver.metadata().containerId(), "player",
                        ExpressionSet.MAIN, ModelDataProto.newBuilder().build());
                    try (var channel = java.nio.channels.FileChannel.open(inputs.path(local.identity()))) {
                        assertEquals(Map.of("main", List.of("idle")),
                            new BakedAssetView(channel).animationSet(() -> channel).files());
                    }
                }
            }
        }
        try (var channel = java.nio.channels.FileChannel.open(inputs.path(request.identity()))) {
            assertEquals(Map.of("main", List.of("borrowed", "zero", "idle")),
                new BakedAssetView(channel).animationSet(() -> channel).files());
        }
        assertSame(input.animations(), inputs.acquire(request).animations());
    }

    @Test
    void subjectPartitionsCoexistInMemoryAndDiskWithoutFalsePlayerHits(@TempDir Path cache) throws Exception {
        var source = defaults("11");
        var shared = track(new AtomicSharedCache(cache));
        var store = track(new ExpressionArtifactStore(cache, shared));
        var host = ExpressionHost.create(HostAvailability.none());
        var factory = new RenderTargetExpressionModuleFactory(store, new AnimationInputStore(cache, shared), host,
            new ExpressionEngineMetrics());
        var bindings =
            List.of(factory.expressionBinding(com.elfmcys.ysm.client.gui.CustomGuiPlayerEntity.FakePlayer.class),
                factory.expressionBinding(net.minecraft.client.player.AbstractClientPlayer.class),
                factory.expressionBinding(net.minecraft.world.entity.LivingEntity.class));
        var purposes = List.of(ModelResourcePurpose.FULL, ModelResourcePurpose.FULL, ModelResourcePurpose.FULL);
        var identities = new ArrayList<ExpressionArtifactIdentity>();
        var paths = new HashSet<Path>();
        assertEquals(3, new HashSet<>(bindings).size());
        for (int index = 0; index < bindings.size(); index++) {
            var binding = bindings.get(index);
            try (var cold = module(factory, source, "player", ExpressionSet.MAIN, "101", purposes.get(index), binding);
                var warm = module(factory, source, "player", ExpressionSet.MAIN, "101", purposes.get(index), binding)) {
                assertEquals(ExpressionArtifactStore.Source.COLD, cold.source());
                assertEquals(ExpressionArtifactStore.Source.MEMORY, warm.source());
                assertEquals(cold.diagnostics().identity(), warm.diagnostics().identity());
                identities.add(cold.diagnostics().identity());
                store.awaitPersistence();
                var path = store.path(cold.diagnostics().identity());
                assertEquals(Pool.BAKE.path(cache), path.getParent());
                assertTrue(path.getFileName().toString().matches("[0-9a-f]{16}"));
                assertTrue(Files.isRegularFile(path));
                assertTrue(paths.add(path));
            }
        }
        assertEquals(3, identities.stream().map(ExpressionArtifactIdentity::cacheKey).distinct().count());
        var diskFactory = factory(cache);
        for (int index = 0; index < bindings.size(); index++) {
            var diskBinding =
                diskFactory.expressionBinding(bindings.get(index).bindingPlan().rootSubjectType().orElseThrow());
            assertEquals(bindings.get(index), diskBinding);
            try (var disk =
                module(diskFactory, source, "player", ExpressionSet.MAIN, "101", purposes.get(index), diskBinding)) {
                assertEquals(ExpressionArtifactStore.Source.DISK, disk.source());
                assertEquals(identities.get(index).cacheKey(), disk.diagnostics().identity().cacheKey());
                assertEquals(identities.get(index).expected().identity(),
                    disk.diagnostics().identity().expected().identity());
            }
        }
    }

    private Source defaults(String value) throws Exception {
        var expression = "v.counter=(v.counter??0)+fn.common();return v.counter;";
        var definition =
            ModelDataProto.newBuilder()
                .putAnimationFiles("main",
                    AnimationFileProto.newBuilder()
                        .addAnimations(animation("borrowed", expression), animation("idle", expression)).build())
                .build();
        var strings = StringDataProto.newBuilder().addUserFunctions(function("common", value)).build();
        return new Source(hash("default/" + value), definition, strings, BakedAnimationSet.resident(definition));
    }

    private AnimationStore module(RenderTargetExpressionModuleFactory factory, Source source, String target,
        ExpressionSet set, String localValue, ModelResourcePurpose purpose) throws Exception {
        return module(factory, source, target, set, localValue, purpose, factory.expressionBinding());
    }

    private AnimationStore module(RenderTargetExpressionModuleFactory factory, Source source, String target,
        ExpressionSet set, String localValue, ModelResourcePurpose purpose, ExpressionBinding binding)
        throws Exception {
        return module(factory, source, target, set, localValue, purpose, binding,
            dev.semaweave.compilation.CompilerOptions.DEFAULT);
    }

    private AnimationStore module(RenderTargetExpressionModuleFactory factory, Source source, String target,
        ExpressionSet set, String localValue, ModelResourcePurpose purpose, ExpressionBinding binding,
        dev.semaweave.compilation.CompilerOptions options) throws Exception {
        var definition =
            ModelDataProto.newBuilder().putAnimationFiles("main", file(animation("idle", "fn.common()"))).build();
        var defaults = new DefaultAnimationRuntime.Source(source.id(), target, set, source.definition(),
            source.strings(), source.animations()).borrowed();
        var localFunctions = StringDataProto.newBuilder().addUserFunctions(function("common", localValue)).build();
        if (purpose.isGui())
            binding = factory.linkInterpreterBinding(binding);
        var store = factory.createStore(() -> false, hash("receiver/" + localValue), target, set, binding, definition,
            localFunctions, SettingsProto.newBuilder().build(), new byte[0], purpose, options, null, defaults);
        try (var preparation = store.prepare()) {
            preparation.initialize(preparation.animations(List.of("main")),
                preparation.borrowedAnimations(source.animations(), defaults.namespace()), Map.of(), Map.of(),
                Map.of());
        }
        return store;
    }

    private static RenderTargetExpressionModuleFactory factory(Path cache) {
        var shared = track(new AtomicSharedCache(cache));
        return new RenderTargetExpressionModuleFactory(track(new ExpressionArtifactStore(cache, shared)),
            new AnimationInputStore(cache, shared), ExpressionHost.create(HostAvailability.none()),
            new ExpressionEngineMetrics());
    }

    private static EntityExpressionRuntime runtime(AnimationStore module) {
        var runtime = new EntityExpressionRuntime();
        runtime.install(runtime.prepare(module, TestComponentHolders.linkageScope(), RoamingRole.PRODUCER), () -> {
        });
        return runtime;
    }

    private static float evaluate(EntityExpressionRuntime runtime, AnimationStore module, boolean borrowed) {
        return evaluate(runtime, module, borrowed ? "borrowed" : "idle");
    }

    private static float evaluate(EntityExpressionRuntime runtime, AnimationStore module, String name) {
        var expression = module.get(name).blendWeight;
        return runtime.update(
            new EntityExpressionRuntime.InvocationInputs(new InvocationInputs<net.minecraft.world.entity.Entity>() {}),
            evaluation -> evaluation.evaluate(expression));
    }

    private static Hash256 hash(String input) {
        return ModelHashing.blake3(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private AnimationProto animation(String name, String source) throws Exception {
        var position = ExpressionValueProto.newBuilder().setProgram(program("fn.common()")).build();
        var bone = BoneAnimationProto.newBuilder().setBoneName("root")
            .addPosition(BoneKeyFrameProto.newBuilder().addPre(position).build()).build();
        return AnimationProto.newBuilder().setName(name)
            .setBlendWeight(ExpressionValueProto.newBuilder().setProgram(program(source)).build())
            .addBoneAnimations(bone).build();
    }

    private static AnimationFileProto file(AnimationProto animation) {
        return AnimationFileProto.newBuilder().addAnimations(animation).build();
    }

    private UserFunctionProto function(String name, String source) throws Exception {
        return UserFunctionProto.newBuilder().setName(name).setBody(program(source)).build();
    }

    private ProgramProto program(String source) throws Exception {
        return EncodedProgramMapper.toProto(frontend.compile(source, MolangFrontend.SourceMode.EXPRESSION,
            new MolangFrontend.SourceLocation("default-animation-input-test")).program());
    }

    private record Source(Hash256 id, ModelDataProto definition, StringDataProto strings,
        BakedAnimationSet animations) {
    }
}
