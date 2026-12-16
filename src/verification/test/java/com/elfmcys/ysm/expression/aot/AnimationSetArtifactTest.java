package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool;
import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.host.*;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.format.container.AssetContainerReader;
import com.elfmcys.ysm.format.schema.baked.asset.BakedAnimationSet;
import com.elfmcys.ysm.format.schema.baked.asset.BakedAssetConstant;
import com.elfmcys.ysm.format.schema.baked.asset.BakedAssetView;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import dev.semaweave.RoamingRole;
import dev.semaweave.compilation.CompilerOptions;
import org.joml.Vector3f;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.render.AnimationInputStore;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailureGate;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneAnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.InstructionKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;
import com.elfmcys.ysm.util.ProtoUtil;
import dev.semaweave.compilation.EngineMetrics;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.elfmcys.ysm.testutil.DerivedStorageTestScope.track;

import static org.junit.jupiter.api.Assertions.*;

class AnimationSetArtifactTest {
    private final Map<ExpressionArtifactStore, AnimationInputStore> animationStores = new java.util.IdentityHashMap<>();

    @Test
    void localReadViewsSharePhysicalChannelWithoutChangingTheSharedSource(@TempDir Path root) throws Exception {
        var store = store(root);
        try (var module = create(factory(store, new ExpressionEngineMetrics()), definition(), ExpressionSet.MAIN)) {
            store.awaitPersistence();
            var file = inputPath(store, module);
            var opens = new AtomicInteger();
            var closes = new AtomicInteger();
            var set = countedSet(file, opens, closes);
            try (var backing = AnimationStore.fromIndices(set.bind(List.of("main"), module), null).shared()) {
                var first = backing.view();
                var second = backing.view();
                try (var phase = first.openReadPhase()) {
                    assertEquals(0, opens.get(), "A phase must not preload animations");
                    assertNotNull(phase.animations().get("idle"));
                    assertNotNull(phase.animations().get("other"));
                    assertEquals(1, opens.get());
                    assertEquals(0, closes.get());
                }
                assertEquals(1, closes.get());
                assertSame(first.get("idle"), second.get("idle"));
                assertEquals(1, opens.get(), "Verified shared results outlive the read phase");
            }
            try (var next = AnimationStore.fromIndices(set.bind(List.of("main"), module), null);
                var phase = next.openReadPhase()) {
                assertNotNull(phase.animations().get("idle"));
                assertNotNull(phase.animations().get("other"));
                assertEquals(2, opens.get());
            }
            assertEquals(2, closes.get());
            try (var phase = set.source().openReadPhase()) {
                assertNotNull(phase.load("main", "idle"));
                Files.write(file, new byte[] {1}, StandardOpenOption.APPEND);
                assertThrows(IOException.class, () -> phase.load("main", "other"));
                assertEquals(3, closes.get());
                assertThrows(IOException.class, () -> phase.load("main", "idle"));
                assertEquals(3, opens.get());
            }
            assertThrows(IOException.class, () -> set.source().load("main", "idle"));
            assertEquals(4, opens.get());
            assertEquals(4, closes.get());
        }
    }

    @Test
    void sixteenEntryLruEvictsOnlyTheStoreReference(@TempDir Path root) throws Exception {
        var store = store(root);
        var factory = factory(store, new ExpressionEngineMetrics());
        var definition = definition();
        var settings = SettingsProto.newBuilder().build();
        var modules = new java.util.ArrayList<RenderTargetExpressionModule>();
        try {
            for (int i = 0; i < 17; i++) {
                var hash = new byte[Hash256.SIZE];
                hash[0] = (byte)i;
                modules.add(factory.createSet(() -> false, new Hash256(hash), "player", ExpressionSet.MAIN,
                    factory.expressionBinding(), definition, null, settings, ProtoUtil.serializeToArray(settings)));
                store.awaitPersistence();
            }
            try (var active = AnimationStore.fromIndices(modules.get(0).animationIndex(List.of("main")), null)) {
                assertNotNull(active.get("idle"), "LRU must preserve the active module");
            }
            var hash = new byte[Hash256.SIZE];
            hash[0] = 16;
            try (var retained = factory.createSet(() -> false, new Hash256(hash), "player", ExpressionSet.MAIN,
                factory.expressionBinding(), definition, null, settings, ProtoUtil.serializeToArray(settings))) {
                assertEquals(ExpressionArtifactStore.Source.MEMORY, retained.source());
            }
            try (var evicted = create(factory, definition, ExpressionSet.MAIN)) {
                assertEquals(ExpressionArtifactStore.Source.DISK, evicted.source());
            }
        } finally {
            modules.forEach(RenderTargetExpressionModule::close);
        }
    }

    @Test
    void sortedPlaybackBindsTheOriginalBoneAxisAndInstructionSlotsInBothEngines(@TempDir Path root) throws Exception {
        var clip = AnimationProto.newBuilder().setName("ordered").setLength(20)
            .setBlendWeight(ExpressionValueProto.newBuilder().setProgram(program("v.order")).build());
        for (int bone = 0; bone < 2; bone++) {
            var offset = bone * 20;
            var late = BoneKeyFrameProto.newBuilder().setStartTick(10);
            var early = BoneKeyFrameProto.newBuilder().setStartTick(0);
            for (int axis = 0; axis < 3; axis++) {
                late.addPre(numberProgram(offset + 7 + axis));
                early.addPre(numberProgram(offset + 1 + axis)).addPost(numberProgram(offset + 4 + axis));
            }
            clip.addBoneAnimations(BoneAnimationProto.newBuilder().setBoneName(bone == 0 ? "z" : "a")
                .addScale(late.build()).addScale(early.build()).build());
        }
        clip.addInstructionKeyframes(InstructionKeyFrameProto.newBuilder().setStartTick(10)
            .addPrograms(program("v.order=v.order*10+3;")).addPrograms(program("v.order=v.order*10+4;")).build());
        clip.addInstructionKeyframes(InstructionKeyFrameProto.newBuilder().setStartTick(0)
            .addPrograms(program("v.order=1;")).addPrograms(program("v.order=v.order*10+2;")).build());
        var definition = ModelDataProto.newBuilder()
            .putAnimationFiles("main", AnimationFileProto.newBuilder().addAnimations(clip.build()).build()).build();
        var factory = factory(store(root), new ExpressionEngineMetrics());
        var settings = SettingsProto.newBuilder().build();
        for (var purpose : List.of(ModelResourcePurpose.FULL, ModelResourcePurpose.GUI)) {
            var binding = factory.expressionBinding();
            if (purpose.isGui())
                binding = factory.linkInterpreterBinding(binding);
            try (var store = factory.createStore(() -> false, new Hash256(new byte[Hash256.SIZE]), "player",
                ExpressionSet.MAIN, binding, definition, null, settings, ProtoUtil.serializeToArray(settings), purpose,
                CompilerOptions.DEFAULT); var runtime = new EntityExpressionRuntime()) {
                try (var preparation = store.prepare()) {
                    preparation.initialize(preparation.animations(List.of("main")), null, Map.of(), Map.of(), Map.of());
                }
                runtime.install(runtime.prepare(store, TestComponentHolders.linkageScope(), RoamingRole.PRODUCER),
                    () -> {
                    });
                var animation = store.get("ordered");
                var result = runtime.update(new EntityExpressionRuntime.InvocationInputs(
                    new InvocationInputs<net.minecraft.world.entity.Entity>() {}), evaluation -> {
                        var dest = new Vector3f();
                        for (int bone = 0; bone < 2; bone++) {
                            var offset = bone * 20;
                            var frames = animation.boneAnimations.get(bone).scaleCursor(evaluation);
                            assertEquals(new Vector3f(offset + 1, offset + 2, offset + 3),
                                frames.search(0).getLerpPoint(evaluation, 0, dest));
                            assertEquals(new Vector3f(offset + 4, offset + 5, offset + 6),
                                frames.search(5).getLerpPoint(evaluation, 0, dest));
                            assertEquals(new Vector3f(offset + 7, offset + 8, offset + 9),
                                frames.search(5).getLerpPoint(evaluation, 1, dest));
                        }
                        for (var frame : animation.customInstructionKeyframes)
                            for (var instruction : frame.getEventData())
                                evaluation.execute(instruction);
                        return evaluation.evaluate(animation.blendWeight);
                    });
                assertEquals(1234F, result);
            }
        }
    }

    private static ExpressionValueProto numberProgram(int value) throws Exception {
        return ExpressionValueProto.newBuilder().setProgram(program(Integer.toString(value))).build();
    }

    @Test
    void independentFilesContainTheArtifactAndUnboundAnimationsAndLoadWithoutCompilation(@TempDir Path root)
        throws Exception {
        var definition = definition();
        var store = store(root);
        Path file;
        try (var cold = create(factory(store, new ExpressionEngineMetrics()), definition, ExpressionSet.MAIN)) {
            store.awaitPersistence();
            file = inputPath(store, cold);
            assertNotEquals(store.path(cold.identity()), file);
            assertTrue(file.getFileName().toString().matches("[0-9a-f]{16}"));
            assertEquals(Pool.BAKE.path(root), file.getParent());
            assertEquals(2, com.elfmcys.ysm.model.storage.TestCacheFiles.bakeCount(root,
                com.elfmcys.ysm.natives.storage.CacheStorageTypes.BakeKind.ANIMATION));
            try (var channel = FileChannel.open(file)) {
                var container = AssetContainerReader.read(channel);
                assertNull(container.getChunkInfo("expression"));
                var view = new BakedAssetView(channel);
                var baked = view.readAnimation(channel, "main", "idle");
                var original = definition.animationFiles().get("main").animations().get(0);
                assertEquals(original.blendWeight(), baked.blendWeight());
                assertEquals(original.boneAnimations(), baked.boneAnimations());
                assertNotNull(view.readAnimation(channel, "main", "other"));
                assertNotNull(view.readAnimation(channel, "alternate", "idle"));
                assertTrue(container.getChunkTable().keySet().stream().noneMatch(name -> name.startsWith("program/")));
            }
        }

        var before = Files.getLastModifiedTime(file);
        var metrics = new ExpressionEngineMetrics();
        try (var warm = create(factory(store(root), metrics), definition, ExpressionSet.MAIN);
            var animations = AnimationStore.fromIndices(warm.animationIndex(List.of("main")),
                warm.animationIndex(List.of("alternate")))) {
            assertEquals(ExpressionArtifactStore.Source.DISK, warm.source());
            assertEquals(AnimationStore.State.UNLOADED, animations.state("idle"));
            var idle = animations.get("idle");
            assertNotNull(idle);
            assertEquals(AnimationStore.State.READY, animations.state("idle"));
            assertNotNull(animations.get("other"));
            assertEquals(0, metrics.snapshot().portableProgramDecodes());
            assertEquals(0, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
            try (var runtime = new EntityExpressionRuntime()) {
                TestExpressionModules.replace(runtime, warm, Map.of());
                float actual = runtime.update(new EntityExpressionRuntime.InvocationInputs(
                    new InvocationInputs<net.minecraft.world.entity.Entity>() {

                    }), evaluation -> {
                        evaluation.execute(idle.customInstructionKeyframes.get(0).getEventData()[0]);
                        var rotation = idle.boneAnimations.get(0).rotationCursor(evaluation);
                        assertEquals((float)-Math.PI / 2,
                            rotation.search(0).getLerpPoint(evaluation, 1, new Vector3f()).x, 0.00001f);
                        return evaluation.evaluate(idle.blendWeight);
                    });
                assertEquals(7, actual);
            }
        }
        assertEquals(before, Files.getLastModifiedTime(file));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
        strings = {"missing", "access", "io", "interrupted", "closed", "close", "cancelled", "oom", "defect"})
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "ysm.cacheReadProbe", matches = "true")
    void inputReadFailuresRecoverOptionalMissesAndPreserveTerminalFailures(String failure, @TempDir Path root)
        throws Exception {
        var definition = definition();
        var seed = store(root);
        Path file;
        try (var cold = create(factory(seed, new ExpressionEngineMetrics()), definition, ExpressionSet.MAIN)) {
            seed.awaitPersistence();
            file = inputPath(seed, cold);
        }
        var metrics = new ExpressionEngineMetrics();
        var reader = store(root);
        var factory = factory(reader, metrics);
        com.elfmcys.ysm.testutil.CacheReadFaults.set(file, failure);
        try {
            switch (failure) {
                case "missing", "access", "io" -> {
                    try (var recovered = create(factory, definition, ExpressionSet.MAIN);
                        var animations = AnimationStore.fromIndices(recovered.animationIndex(List.of("main")), null)) {
                        assertEquals(ExpressionArtifactStore.Source.DISK, recovered.source());
                        assertNotNull(animations.get("idle"));
                    }
                }
                case "cancelled" -> assertThrows(java.util.concurrent.CancellationException.class,
                    () -> create(factory, definition, ExpressionSet.MAIN));
                case "oom" ->
                    assertThrows(OutOfMemoryError.class, () -> create(factory, definition, ExpressionSet.MAIN));
                default -> assertThrows(IOException.class, () -> create(factory, definition, ExpressionSet.MAIN));
            }
        } finally {
            com.elfmcys.ysm.testutil.CacheReadFaults.set(file, null);
        }
        reader.awaitPersistence();
        try (var warm = create(factory(store(root), metrics), definition, ExpressionSet.MAIN)) {
            assertEquals(ExpressionArtifactStore.Source.DISK, warm.source());
        }
        assertEquals(0, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION), failure);
    }

    @Test
    void animationDamageIsLazyAndFallsBackToTheSameArtifactsDefaultAnimation(@TempDir Path root) throws Exception {
        var store = store(root);
        Path file;
        try (var module = create(factory(store, new ExpressionEngineMetrics()), definition(), ExpressionSet.MAIN)) {
            store.awaitPersistence();
            file = inputPath(store, module);
        }
        store.awaitPersistence();
        var damaged = Files.readAllBytes(file);
        try (var channel = FileChannel.open(file)) {
            var container = AssetContainerReader.read(channel);
            var manifestChunk = container.getChunkInfo(BakedAssetConstant.MANIFEST_CHUNK_NAME);
            var manifest = com.elfmcys.ysm.proto.baked.asset.BakedAssetManifestProto
                .parseFrom(com.elfmcys.ysm.format.container.InlineChunkReader.readPayloadBytes(channel, manifestChunk));
            for (var entry : manifest.animations()) {
                if (entry.sourceFile().equals("main") && entry.name().equals("idle"))
                    damaged[container.getChunkInfo(entry.chunkName()).offset()] ^= 1;
            }
        }
        Files.write(file, damaged);
        var metrics = new ExpressionEngineMetrics();
        try (var module = create(factory(store(root), metrics), definition(), ExpressionSet.MAIN);
            var animations = AnimationStore.fromIndices(module.animationIndex(List.of("main")),
                module.animationIndex(List.of("alternate")))) {
            var recovered = animations.get("idle");
            assertSame(animations.get("idle"), recovered);
            assertEquals(new FloatExpression.Literal(3), recovered.blendWeight);
            assertEquals(AnimationStore.State.FAILED, animations.state("idle"));
            assertNotNull(animations.get("other"));
            assertEquals(0, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
        }
    }

    @Test
    void failedBatchEndsItsStageBeforeSameFileFallbackWithoutPoisoningHealthyNames(@TempDir Path root)
        throws Exception {
        var store = store(root);
        Path file;
        try (var module = create(factory(store, new ExpressionEngineMetrics()), definition(), ExpressionSet.MAIN)) {
            store.awaitPersistence();
            file = inputPath(store, module);
        }
        store.awaitPersistence();
        var damaged = Files.readAllBytes(file);
        try (var channel = FileChannel.open(file)) {
            var container = AssetContainerReader.read(channel);
            var manifest = com.elfmcys.ysm.proto.baked.asset.BakedAssetManifestProto
                .parseFrom(com.elfmcys.ysm.format.container.InlineChunkReader.readPayloadBytes(channel,
                    container.getChunkInfo(BakedAssetConstant.MANIFEST_CHUNK_NAME)));
            for (var entry : manifest.animations()) {
                if (entry.sourceFile().equals("main") && entry.name().equals("idle"))
                    damaged[container.getChunkInfo(entry.chunkName()).offset()] ^= 1;
            }
        }
        Files.write(file, damaged);
        var opens = new AtomicInteger();
        var closes = new AtomicInteger();
        var failures = new HashMap<String, Throwable>();
        var set = countedSet(file, opens, closes);
        try (var module = create(factory(store(root), new ExpressionEngineMetrics()), definition(), ExpressionSet.MAIN);
            var backing = AnimationStore
                .fromIndices(set.bind(List.of("main"), module), set.bind(List.of("alternate"), module)).shared()) {
            var consumer = backing.view(name -> new ModelResourceFailureGate() {
                @Override
                public Optional<Throwable> failure() {
                    return Optional.ofNullable(failures.get(name));
                }

                @Override
                public void fail(Throwable cause) {
                    failures.putIfAbsent(name, cause);
                }
            });
            try (var batch = consumer.openReadPhase()) {
                var recovered = batch.animations().get("idle");
                assertNotNull(recovered);
                assertSame(backing.get("idle"), recovered);
                assertEquals(new FloatExpression.Literal(3), recovered.blendWeight);
                assertEquals(2, opens.get(), "Only the failed stage is replaced before fallback");
                assertEquals(1, closes.get(), "The failed channel closes before the replacement stage opens");
                assertNotNull(batch.animations().get("other"));
                assertSame(recovered, batch.animations().get("idle"));
                assertEquals(2, opens.get(), "Healthy names join the new stage; the failed name is not retried");
                assertEquals(Set.of("idle"), failures.keySet());
            }
            assertEquals(2, closes.get());
            try (var independent = consumer.openReadPhase()) {
                assertNotNull(independent.animations().get("other"));
                assertEquals(2, opens.get(), "Verified healthy results survive both stages");
            }
        }
        assertEquals(2, closes.get());
    }

    private static BakedAnimationSet countedSet(Path file, AtomicInteger opens, AtomicInteger closes) throws Exception {
        try (var channel = FileChannel.open(file)) {
            return new BakedAssetView(channel).animationSet(() -> {
                assertEquals(opens.get(), closes.get(), "The old stage must close before a new one opens");
                var physical = FileChannel.open(file);
                opens.incrementAndGet();
                return (SeekableByteChannel)Proxy.newProxyInstance(AnimationSetArtifactTest.class.getClassLoader(),
                    new Class<?>[] {SeekableByteChannel.class}, (proxy, method, args) -> {
                        try {
                            var value = method.invoke(physical, args);
                            if (method.getName().equals("close"))
                                closes.incrementAndGet();
                            return value == physical ? proxy : value;
                        } catch (InvocationTargetException failure) {
                            throw failure.getCause();
                        }
                    });
            });
        }
    }

    @Test
    void closingALazySourceDoesNotWaitForAdmissionAndTheUndeliveredChannelCloses(@TempDir Path root) throws Exception {
        var store = store(root);
        try (var module = create(factory(store, new ExpressionEngineMetrics()), definition(), ExpressionSet.MAIN)) {
            store.awaitPersistence();
            var file = inputPath(store, module);
            var entered = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            var closes = new AtomicInteger();
            final BakedAnimationSet set;
            try (var channel = FileChannel.open(file)) {
                var view = new BakedAssetView(channel);
                set = view.animationSet(() -> {
                    var physical = FileChannel.open(file);
                    entered.countDown();
                    try {
                        assertTrue(resume.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException failure) {
                        physical.close();
                        Thread.currentThread().interrupt();
                        throw new IOException(failure);
                    }
                    return (SeekableByteChannel)Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[] {SeekableByteChannel.class}, (proxy, method, args) -> {
                            try {
                                var result = method.invoke(physical, args);
                                if (method.getName().equals("close"))
                                    closes.incrementAndGet();
                                return result == physical ? proxy : result;
                            } catch (InvocationTargetException failure) {
                                throw failure.getCause();
                            }
                        });
                });
            }
            var executor = Executors.newFixedThreadPool(2);
            try (var phase = set.source().openReadPhase()) {
                try {
                    var read = executor.submit(() -> phase.load("main", "idle"));
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    executor.submit(() -> {
                        phase.close();
                        return null;
                    }).get(2, TimeUnit.SECONDS);
                    assertEquals(0, closes.get());
                    assertThrows(ClosedChannelException.class, () -> phase.load("main", "other"));
                    resume.countDown();
                    var failure = assertThrows(ExecutionException.class, () -> read.get(5, TimeUnit.SECONDS));
                    assertInstanceOf(ClosedChannelException.class, failure.getCause());
                    assertEquals(1, closes.get());
                } finally {
                    resume.countDown();
                }
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void inputIndexesHaveIndependentLocationsAndSetsUseSeparateFiles(@TempDir Path root) throws Exception {
        var store = store(root);
        var factory = factory(store, new ExpressionEngineMetrics());
        try (var main = create(factory, definition(), ExpressionSet.MAIN);
            var arm = create(factory, definition(), ExpressionSet.FP_ARM)) {
            store.awaitPersistence();
            assertNotEquals(store.path(main.identity()), store.path(arm.identity()));
            assertNotEquals(inputPath(store, main), inputPath(store, arm));
            var inputs = animationStores.get(store).acquire(inputRequest(main)).animations();
            assertNull(inputs.source().load("another-file", "idle"));
            assertNull(inputs.source().load("main", "absent"));
        }
    }

    private ExpressionArtifactStore store(Path root) {
        var cache = track(new AtomicSharedCache(root));
        var store = track(new ExpressionArtifactStore(root, cache));
        animationStores.put(store, new AnimationInputStore(root, cache));
        return store;
    }

    private RenderTargetExpressionModuleFactory factory(ExpressionArtifactStore store,
        ExpressionEngineMetrics metrics) {
        return new RenderTargetExpressionModuleFactory(store, animationStores.get(store),
            ExpressionHost.create(HostAvailability.all()), metrics);
    }

    private Path inputPath(ExpressionArtifactStore store, RenderTargetExpressionModule module) throws Exception {
        return animationStores.get(store).path(inputRequest(module).identity());
    }

    private static AnimationInputStore.Request inputRequest(RenderTargetExpressionModule module) throws Exception {
        return AnimationInputStore.prepare(module.identity().containerId(), module.identity().targetId(),
            module.identity().set(), definition());
    }

    private static RenderTargetExpressionModule create(RenderTargetExpressionModuleFactory factory,
        ModelDataProto definition, ExpressionSet set) throws Exception {
        var settings = SettingsProto.newBuilder().build();
        return factory.createSet(() -> false, new Hash256(new byte[32]), "player", set, factory.expressionBinding(),
            definition, null, settings, ProtoUtil.serializeToArray(settings));
    }

    private static ModelDataProto definition() throws Exception {
        var idle = AnimationProto.newBuilder().setName("idle").setLength(10)
            .setBlendWeight(ExpressionValueProto.newBuilder().setProgram(program("v.value")).build())
            .addInstructionKeyframes(
                InstructionKeyFrameProto.newBuilder().setStartTick(0).addPrograms(program("v.value=7;")).build())
            .addBoneAnimations(BoneAnimationProto.newBuilder().setBoneName("root")
                .addRotation(BoneKeyFrameProto.newBuilder().setStartTick(0)
                    .addPre(ExpressionValueProto.newBuilder().setProgram(program("90")).build()).build())
                .build())
            .build();
        return ModelDataProto.newBuilder()
            .putAnimationFiles("main",
                AnimationFileProto.newBuilder().addAnimations(idle)
                    .addAnimations(AnimationProto.newBuilder().setName("other").build()).build())
            .putAnimationFiles("alternate", AnimationFileProto.newBuilder().addAnimations(AnimationProto.newBuilder()
                .setName("idle").setBlendWeight(ExpressionValueProto.newBuilder().setNum(3).build()).build()).build())
            .build();
    }

    private static ProgramProto program(String source) throws Exception {
        return EncodedProgramMapper.toProto(new MolangFrontend().compile(source, MolangFrontend.SourceMode.EXPRESSION,
            new MolangFrontend.SourceLocation("test/animation-set")).program());
    }
}
