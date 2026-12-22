package com.elfmcys.ysm.expression.aot;

import static com.elfmcys.ysm.expression.TestRoamingPayloads.named;

import static com.elfmcys.ysm.expression.TestRoamingPayloads.fromMap;

import com.elfmcys.ysm.model.domain.Hash256;
import static com.elfmcys.ysm.testutil.DerivedStorageTestScope.track;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import com.elfmcys.ysm.expression.host.*;
import com.elfmcys.ysm.geckolib3.core.processor.AnimationProcessor.TransientResult;
import com.elfmcys.ysm.geckolib3.core.processor.MinecraftRuntimeInputs;
import com.elfmcys.ysm.model.resource.client.BakeProfile;
import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.expression.inventory.ModelProgramInventory;
import com.elfmcys.ysm.expression.inventory.ProgramRole;
import com.elfmcys.ysm.expression.inventory.MolangEventCatalog;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.resource.client.render.AnimationInputStore;
import com.elfmcys.ysm.model.resource.client.render.DefaultAnimationRuntime;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.CustomGeometrySpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectDefinitionProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectParameterProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectParameterType;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectRoute;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.data.UserFunctionProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;
import com.elfmcys.ysm.util.ProtoUtil;
import dev.semaweave.compilation.EngineMetrics;
import dev.semaweave.RoamingRole;
import dev.semaweave.backend.janino.JaninoJavaCompilerBackend;
import dev.semaweave.compilation.BackendDescriptor;
import dev.semaweave.compilation.BackendDiagnostic;
import dev.semaweave.compilation.BackendException;
import dev.semaweave.compilation.CompilationDiagnostic;
import dev.semaweave.compilation.CompilationUnit;
import dev.semaweave.compilation.GeneratedOrigin;
import dev.semaweave.compilation.SemanticCompilationException;
import dev.semaweave.compilation.TaskContext;
import dev.semaweave.compilation.CompilerOptions;
import dev.semaweave.program.ReadOnlyBytes;

import net.minecraft.world.entity.Entity;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExpressionArtifactPipelineTest {
    @Test
    void reportsActualAotPreparationSourcesAndKeepsOriginalOwnerForRetirement(@TempDir Path temp) throws Exception {
        var shared = track(new AtomicSharedCache(temp));
        var store = track(artifactStore(temp, shared));
        var factory = factory(store, new ExpressionEngineMetrics());
        var input = input();
        try (var trace = new TraceTestScope()) {
            var client = trace.client();
            client.set(TraceCategory.RESOURCE, true);
            var original = client.context();
            final RenderTargetExpressionModule cold;
            try (var ignored = StorageTrace.use(original)) {
                cold = factory.create(() -> false, input.model(), "player", "main", input.profile(), false,
                    input.definition(), null, input.settings(), input.configBytes());
            }
            var server = trace.startServer();
            server.set(TraceCategory.RESOURCE, true);
            var current = server.context();
            try (cold) {
                assertEquals(ExpressionArtifactStore.Source.COLD, cold.source());
                store.awaitPersistence();
            }
            try (var ignored = StorageTrace.use(current)) {
                try (var memory = factory.create(() -> false, input.model(), "player", "main", input.profile(), false,
                    input.definition(), null, input.settings(), input.configBytes())) {
                    assertEquals(ExpressionArtifactStore.Source.MEMORY, memory.source());
                }
                store.clearMemory();
                try (var disk = factory.create(() -> false, input.model(), "player", "main", input.profile(), false,
                    input.definition(), null, input.settings(), input.configBytes())) {
                    assertEquals(ExpressionArtifactStore.Source.DISK, disk.source());
                }
            }
            var reports = trace.events().stream().filter(event -> event.getLevel() == Level.INFO)
                .map(event -> event.getMessage().getFormattedMessage()).filter(message -> message.contains("molang "))
                .toList();
            assertEquals(1, reports.stream().filter(message -> message.contains("molang aot-compile ")).count());
            assertEquals(1,
                reports.stream()
                    .filter(
                        message -> message.contains("molang aot-cache-write ") && message.contains("origin=client "))
                    .count());
            assertEquals(1,
                reports.stream()
                    .filter(
                        message -> message.contains("molang aot-cache-lookup ") && message.contains("result=memory"))
                    .count());
            assertEquals(1,
                reports.stream()
                    .filter(message -> message.contains("molang aot-cache-load ") && message.contains("result=disk"))
                    .count());
            assertEquals(3, reports.stream().filter(message -> message.contains("molang aot-bind ")).count());
            assertEquals(3, reports.stream().filter(message -> message.contains("molang aot-retire ")).count());
            assertEquals(1,
                reports.stream()
                    .filter(message -> message.contains("molang aot-retire ") && message.contains("origin=client "))
                    .count());
        }
    }

    @Test
    void blockedPersistenceCannotDelayTheOriginalRuntimeCandidate(@TempDir Path temp) throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var shared = track(new AtomicSharedCache(temp));
        ExpressionArtifactStore.ArtifactMaterializer blocked = (key, target, validator, writer, gate) -> {
            entered.countDown();
            try {
                if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS))
                    throw new IOException("Timed out waiting for the test release");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
            writer.write(target.file());
            target.publish(validator, gate);
        };
        var store = track(artifactStore(temp, shared, blocked, 2));
        var metrics = new ExpressionEngineMetrics();
        var input = input();
        try {
            var factory = factory(store, metrics);
            try (var cold = factory.create(() -> false, input.model(), "player", "main", input.profile(), false,
                input.definition(), null, input.settings(), input.configBytes())) {
                assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(ExpressionArtifactStore.Source.COLD, cold.source());
                assertThrows(java.nio.file.NoSuchFileException.class, () -> store.path(cold.identity()));
                assertNotNull(cold.requireProgram(new ModelProgramInventory.SemanticLocation("player",
                    "animation/main/idle/blend-weight", ProgramRole.ANIMATION_SAMPLE, "")));
                assertEquals(0, metrics.snapshot().stageCalls(EngineMetrics.Stage.MODULE_VERIFICATION));
            }
            try (var memory = factory.create(() -> false, input.model(), "player", "main", input.profile(), false,
                input.definition(), null, input.settings(), input.configBytes())) {
                assertEquals(ExpressionArtifactStore.Source.MEMORY, memory.source());
                assertEquals(1, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
            }
        } finally {
            release.countDown();
            store.awaitPersistence();
        }
        try (var disk = factory(track(artifactStore(temp, shared)), new ExpressionEngineMetrics()).create(() -> false,
            input.model(), "player", "main", input.profile(), false, input.definition(), null, input.settings(),
            input.configBytes())) {
            assertEquals(ExpressionArtifactStore.Source.DISK, disk.source());
        }
    }

    private static final InvocationInputs<net.minecraft.world.entity.Entity> EMPTY_INPUTS =
        new InvocationInputs<net.minecraft.world.entity.Entity>() {

        };

    @Test
    void closingWatchOwnerReleasesInstanceGenerationAndQuotaBeforeCollection(@TempDir Path temp) throws Throwable {
        var metrics = new ExpressionEngineMetrics();
        var input = input("1");
        int baseline = TransientExpressionSession.liveLeaseCount();
        try (var module = factory(track(artifactStore(temp, track(new AtomicSharedCache(temp)))), metrics).create(
            () -> false, input.model(), "player", "main", input.profile(), false, input.definition(), null,
            input.settings(), input.configBytes())) {
            var references = closeRuntimeAndWatch(module);
            assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.INSTANCES));
            assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_ACCESS_LEASES));
            assertEquals(baseline, TransientExpressionSession.liveLeaseCount());
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline && references.stream().anyMatch(ref -> ref.get() != null)) {
                System.gc();
                Thread.sleep(10);
            }
            assertTrue(references.stream().allMatch(ref -> ref.get() == null));
            assertEquals(1, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
        }
        assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
    }

    private static List<java.lang.ref.WeakReference<?>> closeRuntimeAndWatch(RenderTargetExpressionModule module)
        throws Throwable {
        try (var runtime = new EntityExpressionRuntime()) {
            TestExpressionModules.replace(runtime, module, Map.of());
            try (var watch = runtime.compileTransient(runtime.generation(), "return 1;",
                TransientExpressionSession.Privilege.LOCAL_WATCH, TransientExpressionSession.Purpose.WATCH, "gc-watch",
                () -> false)) {
                assertEquals(1f, runtime.executeTransient(inputs(), watch));
                return List.of(new java.lang.ref.WeakReference<>(runtime), new java.lang.ref.WeakReference<>(watch));
            }
        }
    }

    @Test
    void publicStoreSurfaceAcceptsNeitherPathsNorExecutableBytes() {
        for (var method : ExpressionArtifactStore.class.getDeclaredMethods()) {
            if (!Modifier.isPublic(method.getModifiers())) {
                continue;
            }
            for (var parameter : method.getParameterTypes()) {
                assertFalse(parameter == Path.class || parameter == byte[].class
                    || parameter.getName().equals("dev.semaweave.program.ReadOnlyBytes")
                    || parameter.getName().equals("dev.semaweave.compilation.CompiledArtifact"));
            }
        }
    }

    @Test
    void lookupUsesTheVerifiedContainerAndDefaultProjectionWithTheCompilationEnvironment() throws Exception {
        var input = input();
        var cid = input.model().containerId();
        var host = ExpressionHost.create(HostAvailability.none());
        var binding = host.expressionBinding();
        var backend = new JaninoJavaCompilerBackend().descriptor();
        var config = input.configBytes();
        var events = MolangEventCatalog.production();
        var linkage = HostLinkage.production(host);
        var main = ExpressionSet.MAIN;
        var base = lookup(input, host, events, linkage, backend);
        var defaults = new DefaultAnimationRuntime.Source(cid, "player", main, input.definition(), null);
        var changed = List.of(
            ExpressionArtifactLookup.create(new Hash256(new byte[32]), "player", main, null, binding, config, host,
                events, linkage, CompilerOptions.DEFAULT, backend),
            ExpressionArtifactLookup.create(cid, "projectile", main, null, binding, config, host, events, linkage,
                CompilerOptions.DEFAULT, backend),
            ExpressionArtifactLookup.create(cid, "player", ExpressionSet.FP_ARM, null, binding, config, host, events,
                linkage, CompilerOptions.DEFAULT, backend),
            ExpressionArtifactLookup.create(cid, "player", main, defaults, binding, config, host, events, linkage,
                CompilerOptions.DEFAULT, backend),
            ExpressionArtifactLookup.create(cid, "player", main,
                new DefaultAnimationRuntime.Source(new Hash256(new byte[32]), "player", main, input.definition(), null),
                binding, config, host, events, linkage, CompilerOptions.DEFAULT, backend),
            ExpressionArtifactLookup.create(cid, "player", main, null, binding, new byte[] {1, 2}, host, events,
                linkage, CompilerOptions.DEFAULT, backend),
            ExpressionArtifactLookup.create(cid, "player", main, null, binding, config, host, events, linkage,
                new CompilerOptions(!CompilerOptions.DEFAULT.divZeroFallback()), backend),
            ExpressionArtifactLookup.create(cid, "player", main, null, binding, config, host, events, linkage,
                CompilerOptions.DEFAULT,
                new BackendDescriptor(backend.stableId(), "other", backend.abiVersion(), backend.canonicalOptions())));
        var keys = new HashSet<String>();
        keys.add(base.key());
        for (var lookup : changed)
            assertTrue(keys.add(lookup.key()), "each authoritative dimension must change the lookup");
        var x = EffectParameterProto.newBuilder().setName("x").setType(EffectParameterType.FLOAT).build();
        var y = x.withName("y");
        for (var fields : List.of(List.of(x, y), List.of(y, x), List.of(x.withType(EffectParameterType.INT), y))) {
            var geometry = CustomGeometrySpecProto.newBuilder().addBones("bone").setRoute(EffectRoute.OVERLAY)
                .setFragment(0).setUsesDepth(false).setUsesSceneColor(false).addAllParameters(fields).build();
            var effects = EffectsModelProto.newBuilder()
                .addEffects(EffectDefinitionProto.newBuilder().setName("glow").setGeometry(geometry).build()).build();
            var candidate = ExpressionArtifactLookup.create(cid, "player", main, null, binding, config, host, events,
                linkage, CompilerOptions.DEFAULT, backend, null, effects);
            assertTrue(keys.add(candidate.key()), "parameter type and order distinguish even the same structural path");
        }
        assertEquals(base.key(), lookup(input, host, events, linkage, backend).key());
        assertEquals(17, base.expected().identity().javaFeature());
        assertEquals(61, base.expected().identity().classfileMajor());
    }

    @Test
    void revisionTwoLookupIncludesEventCatalogAndProductionLinkage() throws Exception {
        var input = input();
        var host = ExpressionHost.create(HostAvailability.all());
        var backend = new JaninoJavaCompilerBackend().descriptor();
        var linkage = HostLinkage.production(host);
        var catalog = MolangEventCatalog.production();
        var base = lookup(input, host, catalog, linkage, backend);

        var routes = new java.util.ArrayList<>(catalog.routes());
        var route = routes.get(0);
        routes.set(0,
            new MolangEventCatalog.Route(route.routeId(), route.role(), route.payload() + "!", route.result(),
                route.maximumArguments(), route.handlerSelection(), route.ordering(), route.fallback(), route.effect(),
                route.diagnostic(), route.publicReachability()));
        var changedCatalog = lookup(input, host, new MolangEventCatalog(routes), linkage, backend);
        var changedLinkage = lookup(input, host, catalog, linkage.withAbiVersion(linkage.abiVersion() + 1), backend);

        assertNotEquals(base.fingerprint(), changedCatalog.fingerprint());
        assertNotEquals(base.eventCatalogFingerprint(), changedCatalog.eventCatalogFingerprint());
        assertNotEquals(base.fingerprint(), changedLinkage.fingerprint());
        assertNotEquals(base.productionLinkageFingerprint(), changedLinkage.productionLinkageFingerprint());
    }

    @Test
    void missingProductionLinkageRejectsCandidateBeforeActivationAndKeepsOldTarget(@TempDir Path temp)
        throws Exception {
        var paths = temp.resolve("cache");
        var store = track(artifactStore(paths, track(new AtomicSharedCache(paths))));
        var input = input();
        var host = ExpressionHost.create(HostAvailability.all());
        var goodMetrics = new ExpressionEngineMetrics();
        var good = pipelineFactory(store, host, goodMetrics).create(() -> false, input.model(), "player", "main",
            input.profile(), false, input.definition(), null, input.settings(), input.configBytes());
        var badMetrics = new ExpressionEngineMetrics();
        assertThrows(IllegalArgumentException.class, () -> pipelineFactory(store, host, MolangEventCatalog.production(),
            HostLinkage.production(host).without("global:o"), badMetrics));
        assertEquals(0, badMetrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
        try (var retained = good.retain()) {
            assertTrue(retained != null);
        }
        good.close();
    }

    @Test
    void coldMemoryAndDiskPathsBindTheSameCatalogWithoutWarmCompilation(@TempDir Path temp) throws Exception {
        var paths = temp.resolve("cache");
        var shared = track(new AtomicSharedCache(paths));
        var store = track(artifactStore(paths, shared, 2));
        var metrics = new ExpressionEngineMetrics();
        var factory = factory(store, metrics);
        var exact = factory.expressionBinding();
        var input = input();

        var cold = factory.create(() -> false, input.model(), "player", "main", input.profile(), exact, false,
            input.definition(), null, input.settings(), input.configBytes());
        var location = new ModelProgramInventory.SemanticLocation("player", "animation/main/idle/blend-weight",
            ProgramRole.ANIMATION_SAMPLE, "");
        var coldRef = cold.requireProgram(location);
        assertEquals(ExpressionArtifactStore.Source.COLD, cold.source());
        assertFalse(cold.identity().expected().bindingPlan().isIdentity());
        assertEquals(1, cold.programCount());
        var afterCold = metrics.snapshot();
        assertEquals(1, afterCold.stageCalls(EngineMetrics.Stage.SEMANTIC_ANALYSIS));
        assertEquals(1, afterCold.stageCalls(EngineMetrics.Stage.SYNTAX_GENERATION));
        assertEquals(1, afterCold.stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
        assertEquals(1, afterCold.portableProgramDecodes());
        cold.close();
        assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.RESOURCES));

        var memory = factory.create(() -> false, input.model(), "player", "main", input.profile(), exact, false,
            input.definition(), null, input.settings(), input.configBytes());
        assertEquals(ExpressionArtifactStore.Source.MEMORY, memory.source());
        assertEquals(coldRef.sourceId(), memory.requireProgram(location).sourceId());
        assertEquals(coldRef.entryId(), memory.requireProgram(location).entryId());
        assertTrue(coldRef != memory.requireProgram(location));
        var afterMemory = metrics.snapshot();
        assertEquals(afterCold.stageCalls(EngineMetrics.Stage.SEMANTIC_ANALYSIS),
            afterMemory.stageCalls(EngineMetrics.Stage.SEMANTIC_ANALYSIS));
        assertEquals(afterCold.stageCalls(EngineMetrics.Stage.SYNTAX_GENERATION),
            afterMemory.stageCalls(EngineMetrics.Stage.SYNTAX_GENERATION));
        assertEquals(afterCold.stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION),
            afterMemory.stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
        assertEquals(afterCold.portableProgramDecodes(), afterMemory.portableProgramDecodes());
        memory.close();

        com.elfmcys.ysm.testutil.DerivedStorageTestScope.drain();
        var diskMetrics = new ExpressionEngineMetrics();
        var diskFactory = factory(track(artifactStore(paths, shared)), diskMetrics);
        var diskExact = diskFactory.expressionBinding();
        var disk = diskFactory.create(() -> false, input.model(), "player", "main", input.profile(), diskExact, false,
            input.definition(), null, input.settings(), input.configBytes());
        assertEquals(ExpressionArtifactStore.Source.DISK, disk.source());
        assertEquals(coldRef.sourceId(), disk.requireProgram(location).sourceId());
        assertEquals(coldRef.entryId(), disk.requireProgram(location).entryId());
        assertTrue(coldRef != disk.requireProgram(location));
        assertEquals(0, diskMetrics.snapshot().stageCalls(EngineMetrics.Stage.SEMANTIC_ANALYSIS));
        assertEquals(0, diskMetrics.snapshot().stageCalls(EngineMetrics.Stage.SYNTAX_GENERATION));
        assertEquals(0, diskMetrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
        assertEquals(0, diskMetrics.snapshot().portableProgramDecodes());
        assertEquals(0, diskMetrics.snapshot().stageCalls(EngineMetrics.Stage.MODULE_VERIFICATION));
        assertEquals(1, diskMetrics.snapshot().stageCalls(EngineMetrics.Stage.MODULE_LOAD));
        disk.close();
    }

    @Test
    void inaccessibleCacheRegionStopsPreparationBeforeCompilation(@TempDir Path temp) throws Exception {
        var paths = temp.resolve("cache");
        Files.write(paths, new byte[] {1});
        var metrics = new ExpressionEngineMetrics();
        var store = track(artifactStore(paths, track(new AtomicSharedCache(paths))));
        var factory = factory(store, metrics);
        var input = input();

        var failure = assertThrows(IOException.class, () -> prepareAot(factory, input));
        assertFalse(failure instanceof AssetLoadException load && load.reason() == AssetLoadException.Reason.CONTENT);
        assertEquals(0, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
        assertArrayEquals(new byte[] {1}, Files.readAllBytes(paths));
    }

    @Test
    void verifiedCandidateSurvivesPersistenceFailureAfterWriterEntry(@TempDir Path temp) throws Exception {
        var paths = temp.resolve("cache");
        var shared = track(new AtomicSharedCache(paths));
        var writerEntries = new AtomicInteger();
        ExpressionArtifactStore.ArtifactMaterializer interrupted = (key, target, validator, writer, gate) -> {
            writerEntries.incrementAndGet();
            writer.write(target.file());
            throw new IOException("injected persistence interruption");
        };
        var metrics = new ExpressionEngineMetrics();
        var store = track(artifactStore(paths, shared, interrupted, 2));
        var factory = factory(store, metrics);
        var input = input();

        var cold = factory.create(() -> false, input.model(), "player", "main", input.profile(), false,
            input.definition(), null, input.settings(), input.configBytes());
        assertEquals(ExpressionArtifactStore.Source.COLD, cold.source());
        store.awaitPersistence();
        assertEquals(1, writerEntries.get());
        assertEquals(1, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
        assertThrows(java.nio.file.NoSuchFileException.class, () -> store.path(cold.identity()));
        var independentInputs = new AnimationInputStore(paths, shared);
        var inputRequest =
            AnimationInputStore.prepare(input.model().containerId(), "player", ExpressionSet.MAIN, input.definition());
        var persistedInputs = independentInputs.acquire(inputRequest);
        assertNotNull(persistedInputs);
        assertEquals(AnimationInputStore.Source.DISK, persistedInputs.source());
        assertEquals(
            input.definition().animationFiles().get("main").animations().get(0).blendWeight().orElseThrow().program(),
            persistedInputs.animations().source().load("main", "idle").blendWeight().orElseThrow().program());
        assertEquals(1, shared.derivedWork().snapshot().succeeded());
        assertEquals(1, shared.derivedWork().snapshot().failed());
        cold.close();

        var memory = factory.create(() -> false, input.model(), "player", "main", input.profile(), false,
            input.definition(), null, input.settings(), input.configBytes());
        assertEquals(ExpressionArtifactStore.Source.MEMORY, memory.source());
        store.awaitPersistence();
        assertEquals(1, writerEntries.get());
        assertEquals(1, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
        memory.close();
    }

    @Test
    void temporaryCorruptionAndCommitFailurePreserveOnlyTheLocalCandidate(@TempDir Path temp) throws Exception {
        for (boolean corrupt : List.of(true, false)) {
            var paths = temp.resolve(corrupt ? "corrupt-temp" : "commit-failure");
            var shared = track(new AtomicSharedCache(paths));
            ExpressionArtifactStore.ArtifactMaterializer failing = (key, target, validator, writer, gate) -> {
                var candidate = target.file();
                writer.write(candidate);
                if (corrupt) {
                    candidate.truncate(candidate.size() - 1);
                    assertFalse(validator.validate(candidate));
                } else {
                    candidate.position(0);
                    assertTrue(validator.validate(candidate));
                }
                throw new IOException(corrupt ? "injected invalid temporary" : "injected commit failure");
            };
            var store = track(artifactStore(paths, shared, failing, 2));
            var metrics = new ExpressionEngineMetrics();
            var factory = factory(store, metrics);
            var input = input();
            var cold = factory.create(() -> false, input.model(), "player", "main", input.profile(), false,
                input.definition(), null, input.settings(), input.configBytes());
            assertEquals(ExpressionArtifactStore.Source.COLD, cold.source());
            assertThrows(java.nio.file.NoSuchFileException.class, () -> store.path(cold.identity()));
            cold.close();
            var memory = factory.create(() -> false, input.model(), "player", "main", input.profile(), false,
                input.definition(), null, input.settings(), input.configBytes());
            assertEquals(ExpressionArtifactStore.Source.MEMORY, memory.source());
            assertEquals(1, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
            memory.close();
            var subsequentMetrics = new ExpressionEngineMetrics();
            var subsequent = factory(track(artifactStore(paths, shared)), subsequentMetrics).create(() -> false,
                input.model(), "player", "main", input.profile(), false, input.definition(), null, input.settings(),
                input.configBytes());
            assertEquals(ExpressionArtifactStore.Source.COLD, subsequent.source());
            assertEquals(1, subsequentMetrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
            subsequent.close();
        }
    }

    @Test
    void verifiedCandidateSurvivesTargetValidatorReadFailure(@TempDir Path temp) throws Exception {
        var paths = temp.resolve("cache");
        var validatorEntries = new AtomicInteger();
        ExpressionArtifactStore.ArtifactMaterializer interrupted = (key, target, validator, writer, gate) -> {
            validatorEntries.incrementAndGet();
            var channel = java.nio.channels.FileChannel.open(target.path(), java.nio.file.StandardOpenOption.READ);
            channel.close();
            validator.validate(com.elfmcys.ysm.model.storage.CacheFile.borrow(channel));
        };
        var metrics = new ExpressionEngineMetrics();
        var store = track(artifactStore(paths, track(new AtomicSharedCache(paths)), interrupted, 2));
        var factory = factory(store, metrics);
        var input = input();

        var cold = factory.create(() -> false, input.model(), "player", "main", input.profile(), false,
            input.definition(), null, input.settings(), input.configBytes());
        assertEquals(ExpressionArtifactStore.Source.COLD, cold.source());
        store.awaitPersistence();
        assertEquals(1, validatorEntries.get());
        assertEquals(1, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
        cold.close();

        var memory = factory.create(() -> false, input.model(), "player", "main", input.profile(), false,
            input.definition(), null, input.settings(), input.configBytes());
        assertEquals(ExpressionArtifactStore.Source.MEMORY, memory.source());
        store.awaitPersistence();
        assertEquals(1, validatorEntries.get());
        assertEquals(1, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
        memory.close();
    }

    @Test
    void unpublishedStagingDoesNotInvalidateVerifiedMemory(@TempDir Path temp) throws Exception {
        var input = input();
        var seedPaths = temp.resolve("seed");
        var seedStore = track(artifactStore(seedPaths, track(new AtomicSharedCache(seedPaths))));
        var seed = factory(seedStore, new ExpressionEngineMetrics()).create(() -> false, input.model(), "player",
            "main", input.profile(), false, input.definition(), null, input.settings(), input.configBytes());
        seedStore.awaitPersistence();
        var envelope = Files.readAllBytes(seedStore.path(seed.identity()));
        seed.close();

        var paths = temp.resolve("cache");
        ExpressionArtifactStore.ArtifactMaterializer disappearingHit = (key, target, validator, writer, gate) -> {
            target.file().writeBytes(envelope);
            try (var channel =
                java.nio.channels.FileChannel.open(target.path(), java.nio.file.StandardOpenOption.READ)) {
                assertTrue(validator.validate(com.elfmcys.ysm.model.storage.CacheFile.borrow(channel)));
            }
            Files.delete(target.path());
        };
        var metrics = new ExpressionEngineMetrics();
        var store = track(artifactStore(paths, track(new AtomicSharedCache(paths)), disappearingHit, 2));
        var factory = factory(store, metrics);

        var cold = factory.create(() -> false, input.model(), "player", "main", input.profile(), false,
            input.definition(), null, input.settings(), input.configBytes());
        assertEquals(ExpressionArtifactStore.Source.COLD, cold.source());
        assertEquals(1, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
        cold.close();

        var memory = factory.create(() -> false, input.model(), "player", "main", input.profile(), false,
            input.definition(), null, input.settings(), input.configBytes());
        assertEquals(ExpressionArtifactStore.Source.MEMORY, memory.source());
        assertEquals(1, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
        memory.close();
    }

    @Test
    void producerFailureCannotBeReclassifiedAsPersistenceSuccess(@TempDir Path temp) throws Exception {
        var paths = temp.resolve("cache");
        var materializations = new AtomicInteger();
        ExpressionArtifactStore.ArtifactMaterializer materializer =
            (key, target, validator, writer, gate) -> materializations.incrementAndGet();
        var store = track(artifactStore(paths, track(new AtomicSharedCache(paths)), materializer, 2));
        var input = input();
        var host = ExpressionHost.create(HostAvailability.all());
        var lookup = lookup(input, host, MolangEventCatalog.production(), HostLinkage.production(host),
            new JaninoJavaCompilerBackend().descriptor());

        var failure = assertThrows(AssetLoadException.class, () -> store.compile(lookup, () -> {
            throw AssetLoadException.content("injected producer failure");
        }));
        assertEquals(AssetLoadException.Reason.CONTENT, failure.reason());
        assertEquals(0, materializations.get());
    }

    @Test
    void roleSpecificEventEntriesCompileThroughTheProductionCatalog(@TempDir Path temp) throws Exception {
        var input = input();
        var strings = StringDataProto.newBuilder().addUserFunctions(eventFunction("@player_init", "v.init=1;"))
            .addUserFunctions(eventFunction("@player_update", "v.update=args[0];"))
            .addUserFunctions(eventFunction("@sync", "v.sync=args[99];"))
            .addUserFunctions(eventFunction("@player_ctrl_main", "return 2;")).build();
        var paths = temp.resolve("cache");
        var module =
            factory(track(artifactStore(paths, track(new AtomicSharedCache(paths)))), new ExpressionEngineMetrics())
                .create(() -> false, input.model(), "player", "main", input.profile(), false,
                    ModelDataProto.newBuilder().build(), strings, input.settings(), input.configBytes());

        try (module) {
            assertEquals(4, module.programCount());
            assertEquals(MolangEventCatalog.production().fingerprint(), module.identity().eventCatalogFingerprint());
            assertEquals(ProgramRole.EVENT_PLAYER_INIT.shape(),
                module.requireProgram("function/@player_init", ProgramRole.EVENT_PLAYER_INIT, "player_init:0").shape());
            assertEquals(ProgramRole.EVENT_PLAYER_UPDATE.shape(), module
                .requireProgram("function/@player_update", ProgramRole.EVENT_PLAYER_UPDATE, "player_update:0").shape());
            assertEquals(ProgramRole.EVENT_SYNC.shape(),
                module.requireProgram("function/@sync", ProgramRole.EVENT_SYNC, "sync:0").shape());
            assertEquals(ProgramRole.EVENT_CODED_CONTROLLER.shape(), module
                .requireProgram("function/@player_ctrl_main", ProgramRole.EVENT_CODED_CONTROLLER, "player_ctrl_main:0")
                .shape());
        }
    }

    @Test
    void sharedSourcesKeepLocalAndDefaultCallableOriginsAcrossColdAndDisk(@TempDir Path temp) throws Exception {
        var input = input();
        var definition = ModelDataProto.newBuilder().putAnimationFiles("main", AnimationFileProto.newBuilder()
            .addAnimations(animation("idle", "fn.common()")).addAnimations(animation("copy", "fn.common()")).build())
            .build();
        var strings = StringDataProto.newBuilder().addUserFunctions(eventFunction("common", "return 41;")).build();
        var defaultDefinition = ModelDataProto.newBuilder().putAnimationFiles("main",
            AnimationFileProto.newBuilder().addAnimations(animation("idle", "fn.common()")).build()).build();
        var defaultStrings =
            StringDataProto.newBuilder().addUserFunctions(eventFunction("common", "return 11;")).build();
        var borrowed = new DefaultAnimationRuntime.Source(Hash256.parse("a".repeat(64)), "player", ExpressionSet.MAIN,
            defaultDefinition, defaultStrings).borrowed();
        var paths = temp.resolve("cache");
        var shared = track(new AtomicSharedCache(paths));
        for (var expectedSource : List.of(ExpressionArtifactStore.Source.COLD, ExpressionArtifactStore.Source.DISK)) {
            var store = track(artifactStore(paths, shared, 1));
            var factory = factory(store, new ExpressionEngineMetrics());
            try (
                var module = factory.createSet(() -> false, input.model().containerId(), "player", ExpressionSet.MAIN,
                    factory.expressionBinding(), definition, strings, input.settings(), input.configBytes(),
                    ModelResourcePurpose.FULL, CompilerOptions.DEFAULT, null, borrowed, "borrower");
                var runtime = new EntityExpressionRuntime()) {
                assertEquals(expectedSource, module.source());
                var local = new ModelProgramInventory.SemanticLocation("player", "animation/main/idle/blend-weight",
                    ProgramRole.ANIMATION_SAMPLE, "");
                var copy = new ModelProgramInventory.SemanticLocation("player", "animation/main/copy/blend-weight",
                    ProgramRole.ANIMATION_SAMPLE, "");
                var fallback = new ModelProgramInventory.SemanticLocation("player", ExpressionSet.MAIN,
                    "animation/" + borrowed.namespace() + "main/idle/blend-weight", ProgramRole.ANIMATION_SAMPLE, "",
                    true);
                assertNotEquals(module.requireProgram(local).sourceId(), module.requireProgram(copy).sourceId());
                assertEquals(module.requireProgram(local).entryId(), module.requireProgram(copy).entryId());
                assertNotEquals(module.requireProgram(local).entryId(), module.requireProgram(fallback).entryId());
                TestExpressionModules.replace(runtime, module, Map.of());
                float localValue =
                    runtime.observe(inputs(), evaluation -> evaluation.evaluate(module.requireFloatProgram(local)));
                float copiedValue =
                    runtime.observe(inputs(), evaluation -> evaluation.evaluate(module.requireFloatProgram(copy)));
                float fallbackValue =
                    runtime.observe(inputs(), evaluation -> evaluation.evaluate(module.requireFloatProgram(fallback)));
                assertEquals(41f, localValue);
                assertEquals(41f, copiedValue);
                assertEquals(11f, fallbackValue);
                store.awaitPersistence();
            }
            com.elfmcys.ysm.testutil.DerivedStorageTestScope.drain();
        }
    }

    @Test
    void transientUsesCurrentRootAndSharedFunctionsUnderBothActionCeilings(@TempDir Path temp) throws Exception {
        var input = input("fn.reader()");
        var strings = StringDataProto.newBuilder()
            .addUserFunctions(eventFunction("@player_init", "fn.writer(); return fn.reader()+1;"))
            .addUserFunctions(eventFunction("reader", "return v.sample;"))
            .addUserFunctions(eventFunction("writer", "v.sample=7;return 0;")).build();
        var paths = temp.resolve("cache");
        var module =
            factory(track(artifactStore(paths, track(new AtomicSharedCache(paths)))), new ExpressionEngineMetrics())
                .create(() -> false, input.model(), "player", "main", input.profile(), false, input.definition(),
                    strings, input.settings(), input.configBytes());
        var runtime = new EntityExpressionRuntime();
        TestExpressionModules.replace(runtime, module, Map.of());
        var baseline = TransientExpressionSession.liveLeaseCount();

        try (var write = runtime.compileTransient(runtime.generation(), "v.sample=7;",
            TransientExpressionSession.Privilege.LOCAL_EXECUTE, TransientExpressionSession.Purpose.ONE_SHOT,
            "test:write", () -> false)) {
            runtime.executeTransient(inputs(), write);
        }
        try (
            var observation = runtime.compileTransient(runtime.generation(), "return v.sample;",
                TransientExpressionSession.Privilege.LOCAL_WATCH, TransientExpressionSession.Purpose.WATCH,
                "test:current-root", () -> false);
            var shared = runtime.compileTransient(runtime.generation(), "return fn.reader();",
                TransientExpressionSession.Privilege.LOCAL_DEBUG, TransientExpressionSession.Purpose.ONE_SHOT,
                "test:shared-read", () -> false)) {
            assertEquals(7f, runtime.executeTransient(inputs(), observation));
            assertEquals(7f, runtime.executeTransient(inputs(), shared));
            try (var write = runtime.compileTransient(runtime.generation(), "v.sample=9;",
                TransientExpressionSession.Privilege.LOCAL_EXECUTE, TransientExpressionSession.Purpose.ONE_SHOT,
                "test:next-write", () -> false)) {
                runtime.executeTransient(inputs(), write);
            }
            assertEquals(9f, runtime.executeTransient(inputs(), observation));
            assertEquals(9f, runtime.executeTransient(inputs(), shared));
            try (
                var debugWrite = runtime.compileTransient(runtime.generation(), "v.sample=1;return v.sample;",
                    TransientExpressionSession.Privilege.LOCAL_DEBUG, TransientExpressionSession.Purpose.ONE_SHOT,
                    "test:debug-write", () -> false);
                var indirect = runtime.compileTransient(runtime.generation(), "fn.writer();return v.sample;",
                    TransientExpressionSession.Privilege.LOCAL_DEBUG, TransientExpressionSession.Purpose.ONE_SHOT,
                    "test:indirect-write", () -> false)) {
                assertEquals(1f, runtime.executeTransient(inputs(), debugWrite));
                assertEquals(7f, runtime.executeTransient(inputs(), indirect));
            }
        }
        for (String discarded : List.of("missing.call(v.sample=1); return v.sample;",
            "math.abs(v.sample=1,2); return v.sample;", "ysm.sync(v.sample=1); return v.sample;")) {
            try (var watch = runtime.compileTransient(runtime.generation(), discarded,
                TransientExpressionSession.Privilege.LOCAL_WATCH, TransientExpressionSession.Purpose.WATCH,
                "test:discarded-write", () -> false)) {
                assertEquals(7f, runtime.executeTransient(inputs(), watch));
            }
        }
        try (var watch = runtime.compileTransient(runtime.generation(), "v.sample ? fn.writer() : 0;return v.sample;",
            TransientExpressionSession.Privilege.LOCAL_WATCH, TransientExpressionSession.Purpose.WATCH,
            "test:conditional-write", () -> false)) {
            assertEquals(7f, runtime.executeTransient(inputs(), watch));
        }
        assertEquals(baseline, TransientExpressionSession.liveLeaseCount());
        runtime.close();
        module.close();
    }

    @Test
    void transientCancellationAndGenerationMismatchReleaseEveryLease(@TempDir Path temp) throws Exception {
        var paths = temp.resolve("cache");
        var shared = track(new AtomicSharedCache(paths));
        var input = input();
        var module = factory(track(artifactStore(paths, shared)), new ExpressionEngineMetrics()).create(() -> false,
            input.model(), "player", "main", input.profile(), false, input.definition(), null, input.settings(),
            input.configBytes());
        var replacement = factory(track(artifactStore(paths, shared)), new ExpressionEngineMetrics()).create(
            () -> false, input.model(), "player", "main", input.profile(), false, input.definition(), null,
            input.settings(), input.configBytes());
        var runtime = new EntityExpressionRuntime();
        TestExpressionModules.replace(runtime, module, Map.of());
        var baseline = TransientExpressionSession.liveLeaseCount();

        assertThrows(java.util.concurrent.CancellationException.class,
            () -> runtime.compileTransient(runtime.generation(), "1", TransientExpressionSession.Privilege.LOCAL_DEBUG,
                TransientExpressionSession.Purpose.ONE_SHOT, "test:cancelled", () -> true));
        var stale =
            runtime.compileTransient(runtime.generation(), "1", TransientExpressionSession.Privilege.LOCAL_DEBUG,
                TransientExpressionSession.Purpose.ONE_SHOT, "test:stale", () -> false);
        TestExpressionModules.replace(runtime, replacement, Map.of());
        assertThrows(IllegalStateException.class, () -> runtime.executeTransient(inputs(), stale));
        stale.close();

        assertEquals(baseline, TransientExpressionSession.liveLeaseCount());
        runtime.close();
        module.close();
        replacement.close();
    }

    @Test
    void preparedTransientAccessIsReusedAndExplicitCloseReleasesBothHolds(@TempDir Path temp) throws Exception {
        var metrics = new ExpressionEngineMetrics();
        var input = input("1");
        int baseline = TransientExpressionSession.liveLeaseCount();
        try (var module = factory(track(artifactStore(temp, track(new AtomicSharedCache(temp)))), metrics).create(
            () -> false, input.model(), "player", "main", input.profile(), false, input.definition(), null,
            input.settings(), input.configBytes()); var runtime = new EntityExpressionRuntime()) {
            TestExpressionModules.replace(runtime, module, Map.of());
            long installationHolds = metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES);
            var session = runtime.compileTransient(runtime.generation(), "return 3;",
                TransientExpressionSession.Privilege.LOCAL_WATCH, TransientExpressionSession.Purpose.WATCH,
                "test:prepared-watch", () -> false);
            try {
                var field = TransientExpressionSession.class.getDeclaredField("access");
                field.setAccessible(true);
                var access = field.get(session);
                long preparedHolds = metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES);
                assertEquals(1, metrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_ACCESS_LEASES));
                for (int round = 0; round < 3; round++) {
                    runtime.observe(inputs(), evaluation -> {
                        for (int expression = 0; expression < 16; expression++) {
                            assertEquals(3f, evaluation.executeTransient(session));
                            org.junit.jupiter.api.Assertions.assertSame(access, field.get(session));
                        }
                        return null;
                    });
                    assertEquals(preparedHolds, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
                    assertEquals(1, metrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_ACCESS_LEASES));
                }
                runtime.invalidate();
                assertThrows(IllegalStateException.class, () -> runtime.executeTransient(inputs(), session));
            } finally {
                session.close();
                session.close();
            }
            assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_ACCESS_LEASES));
            assertEquals(installationHolds, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
            assertEquals(baseline, TransientExpressionSession.liveLeaseCount());
        }
        assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
    }

    @Test
    void compileInboxPublishCloseOrdersReturnEveryProgramOnceWithoutOpeningAccess(@TempDir Path temp) throws Exception {
        var programMetrics = transientProgramMetrics();
        long programHolds = programMetrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_PROGRAM_LEASES);
        var metrics = new ExpressionEngineMetrics();
        var input = input("1");
        int programs = TransientExpressionSession.liveLeaseCount();
        var type = Class.forName("com.elfmcys.ysm.geckolib3.core.processor.AnimationProcessor$CompileInbox");
        var constructor = type.getDeclaredConstructor();
        var publish = type.getDeclaredMethod("publish", Object.class);
        var seal = type.getDeclaredMethod("seal");
        var poll = type.getDeclaredMethod("poll");
        constructor.setAccessible(true);
        publish.setAccessible(true);
        seal.setAccessible(true);
        poll.setAccessible(true);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var module = factory(track(artifactStore(temp, track(new AtomicSharedCache(temp)))), metrics).create(
            () -> false, input.model(), "player", "main", input.profile(), false, input.definition(), null,
            input.settings(), input.configBytes());
        try (var animations = TestExpressionModules.store(module, Map.of());
            var runtime = new EntityExpressionRuntime()) {
            runtime.replace(animations, TestExpressionModules.linkage(module));
            long installation = metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES);
            int installationUses = animations.activeUses();
            for (int order = 0; order < 18; order++) {
                var request = runtime.prepareTransient(runtime.generation(), "return 7;",
                    TransientExpressionSession.Privilege.LOCAL_WATCH, TransientExpressionSession.Purpose.WATCH,
                    "test:inbox-race-" + order);
                assertEquals(installationUses + 1, animations.activeUses());
                assertEquals(installation, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
                var session = request.compile(() -> false);
                assertEquals(installationUses + 1, animations.activeUses());
                assertEquals(installation, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
                assertEquals(programs + 1, TransientExpressionSession.liveLeaseCount());
                assertEquals(programHolds + 1,
                    programMetrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_PROGRAM_LEASES));
                assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_ACCESS_LEASES));
                var inbox = constructor.newInstance();
                var closes = new AtomicInteger();
                AutoCloseable delivery = () -> {
                    assertEquals(1, closes.incrementAndGet());
                    try {
                        session.close();
                    } finally {
                        request.close();
                    }
                };
                java.util.concurrent.Callable<Void> publishing = () -> {
                    if (!(boolean)publish.invoke(inbox, delivery))
                        delivery.close();
                    return null;
                };
                java.util.concurrent.Callable<Void> closing = () -> {
                    seal.invoke(inbox);
                    for (var owned = poll.invoke(inbox); owned != null; owned = poll.invoke(inbox))
                        ((AutoCloseable)owned).close();
                    return null;
                };
                if (order == 0) {
                    publishing.call();
                    closing.call();
                } else if (order == 1) {
                    closing.call();
                    publishing.call();
                } else {
                    var start = new java.util.concurrent.CyclicBarrier(2);
                    var worker = pool.submit(() -> {
                        start.await();
                        return publishing.call();
                    });
                    var retirement = pool.submit(() -> {
                        start.await();
                        return closing.call();
                    });
                    worker.get(10, java.util.concurrent.TimeUnit.SECONDS);
                    retirement.get(10, java.util.concurrent.TimeUnit.SECONDS);
                }
                closing.call();
                assertEquals(1, closes.get());
                assertEquals(programs, TransientExpressionSession.liveLeaseCount());
                assertEquals(programHolds,
                    programMetrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_PROGRAM_LEASES));
                assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_ACCESS_LEASES));
                assertEquals(installation, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
                assertEquals(installationUses, animations.activeUses());
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
    }

    @Test
    void retiringAnExecutingWatchJoinsBeforeClosingItsProgramAccessAndInstallation(@TempDir Path temp)
        throws Exception {
        var programMetrics = transientProgramMetrics();
        long programHolds = programMetrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_PROGRAM_LEASES);
        var metrics = new ExpressionEngineMetrics();
        var input = input("1");
        int programs = TransientExpressionSession.liveLeaseCount();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var events = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var closes = new AtomicInteger();
        var module = factory(track(artifactStore(temp, track(new AtomicSharedCache(temp)))), metrics).create(
            () -> false, input.model(), "player", "main", input.profile(), false, input.definition(), null,
            input.settings(), input.configBytes());
        try (var animations = TestExpressionModules.store(module, Map.of());
            var runtime = new EntityExpressionRuntime()) {
            long moduleHolds = metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES);
            runtime.replace(animations, TestExpressionModules.linkage(module));
            long installation = metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES);
            var request = runtime.prepareTransient(runtime.generation(), "return 3;",
                TransientExpressionSession.Privilege.LOCAL_WATCH, TransientExpressionSession.Purpose.WATCH,
                "test:executing-watch");
            assertEquals(2, animations.activeUses());
            assertEquals(installation, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
            var session = request.compile(() -> false);
            assertEquals(2, animations.activeUses());
            assertEquals(installation, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
            runtime.attachTransient(request, session);
            assertEquals(1, animations.activeUses());
            long preparedHolds = metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES);
            var field = TransientExpressionSession.class.getDeclaredField("lease");
            field.setAccessible(true);
            var lease = field.get(session);
            var leaseType = dev.semaweave.compilation.TransientProgramLease.class;
            var programType = dev.semaweave.compilation.TransientProgram.class;
            var program = leaseType.getMethod("program").invoke(lease);
            var blockedProgram = java.lang.reflect.Proxy.newProxyInstance(programType.getClassLoader(),
                new Class<?>[] {programType}, (proxy, method, arguments) -> {
                    if (!method.getName().startsWith("execute"))
                        return method.invoke(program, arguments);
                    entered.countDown();
                    try {
                        assertTrue(release.await(10, java.util.concurrent.TimeUnit.SECONDS));
                        return method.invoke(program, arguments);
                    } finally {
                        events.add("execution-exit");
                    }
                });
            // The Cleaner still owns the original lease; this proxy only gates the invocation.
            field.set(session,
                java.lang.reflect.Proxy.newProxyInstance(leaseType.getClassLoader(), new Class<?>[] {leaseType},
                    (proxy, method, arguments) -> method.getName().equals("program") ? blockedProgram
                        : method.invoke(lease, arguments)));
            var lifecycleType = Class.forName("com.elfmcys.ysm.client.entity.EntityExecutionLifecycle");
            var schedulerType = Class.forName("com.elfmcys.ysm.client.entity.EntityExecutionLifecycle$Scheduler");
            var constructor = lifecycleType.getDeclaredConstructor(EntityExpressionRuntime.class, Runnable.class,
                java.util.function.Consumer.class, schedulerType);
            constructor.setAccessible(true);
            var scheduler = java.lang.reflect.Proxy.newProxyInstance(schedulerType.getClassLoader(),
                new Class<?>[] {schedulerType}, (proxy, method, arguments) -> {
                    if (method.getName().equals("execute")) {
                        new Thread((Runnable)arguments[0], "executing-watch").start();
                        return null;
                    }
                    if (method.getName().equals("tryTakeQueued"))
                        return false;
                    throw new UnsupportedOperationException(method.getName());
                });
            var lifecycle = constructor.newInstance(runtime, (Runnable)() -> {
                events.add("close");
                closes.incrementAndGet();
                session.close();
                session.close();
                runtime.clear();
            }, (java.util.function.Consumer<Throwable>)failure -> {
                throw new AssertionError(failure);
            }, scheduler);
            var submit = lifecycleType.getDeclaredMethod("submit", java.util.function.Supplier.class);
            var retire = lifecycleType.getDeclaredMethod("retire");
            submit.setAccessible(true);
            retire.setAccessible(true);
            submit.invoke(lifecycle, (java.util.function.Supplier<
                Object>)() -> runtime.observe(inputs(), evaluation -> evaluation.executeTransient(session)));
            assertTrue(entered.await(10, java.util.concurrent.TimeUnit.SECONDS));
            var main = Thread.currentThread();
            var gateFailure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            var gate = new Thread(() -> {
                try {
                    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
                    while (main.getState() != Thread.State.WAITING && System.nanoTime() < deadline)
                        Thread.onSpinWait();
                    assertEquals(Thread.State.WAITING, main.getState());
                    assertEquals(0, closes.get());
                    assertEquals(programs + 1, TransientExpressionSession.liveLeaseCount());
                    assertEquals(programHolds + 1,
                        programMetrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_PROGRAM_LEASES));
                    assertEquals(1, metrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_ACCESS_LEASES));
                    assertEquals(preparedHolds, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
                } catch (Throwable failure) {
                    gateFailure.set(failure);
                } finally {
                    release.countDown();
                }
            }, "watch-close-observer");
            gate.start();
            try {
                retire.invoke(lifecycle);
                events.add("retire-return");
                retire.invoke(lifecycle);
                gate.join(10000);
                assertFalse(gate.isAlive());
                assertEquals(null, gateFailure.get());
                assertEquals(List.of("execution-exit", "close", "retire-return"), events);
                assertEquals(1, closes.get());
                assertEquals(programs, TransientExpressionSession.liveLeaseCount());
                assertEquals(programHolds,
                    programMetrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_PROGRAM_LEASES));
                assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_ACCESS_LEASES));
                assertEquals(moduleHolds, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
                assertEquals(0, animations.activeUses());
            } finally {
                release.countDown();
                session.close();
            }
        }
        assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
    }

    private static ExpressionEngineMetrics transientProgramMetrics() throws Exception {
        var field = TransientExpressionSession.class.getDeclaredField("RESOURCE_METRICS");
        field.setAccessible(true);
        return (ExpressionEngineMetrics)field.get(null);
    }

    @Test
    void transientPreparationRejectsRetiredStateAndReleasesTheCompileHold(@TempDir Path temp) throws Exception {
        var metrics = new ExpressionEngineMetrics();
        var input = input("1");
        int baseline = TransientExpressionSession.liveLeaseCount();
        var factory = factory(track(artifactStore(temp, track(new AtomicSharedCache(temp)))), metrics);
        var module = factory.create(() -> false, input.model(), "player", "main", input.profile(), false,
            input.definition(), null, input.settings(), input.configBytes());
        var replacement = factory.create(() -> false, input.model(), "player", "main", input.profile(), false,
            input.definition(), null, input.settings(), input.configBytes());
        try (var animations = TestExpressionModules.store(module, Map.of());
            var nextAnimations = TestExpressionModules.store(replacement, Map.of());
            var runtime = new EntityExpressionRuntime()) {
            runtime.replace(animations, TestExpressionModules.linkage(module));
            long holds = metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES);
            var replaced = new java.util.concurrent.atomic.AtomicBoolean();
            assertThrows(IllegalStateException.class,
                () -> runtime.compileTransient(runtime.generation(), "return 1;",
                    TransientExpressionSession.Privilege.LOCAL_WATCH, TransientExpressionSession.Purpose.WATCH,
                    "test:retired-during-compile", () -> {
                        if (replaced.compareAndSet(false, true)) {
                            assertEquals(2, animations.activeUses());
                            assertEquals(holds, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
                            runtime.replace(nextAnimations, TestExpressionModules.linkage(replacement));
                        }
                        return false;
                    }));
            assertTrue(replaced.get());
            assertEquals(0, animations.activeUses());
            assertEquals(1, nextAnimations.activeUses());
            assertEquals(holds, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
            assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_ACCESS_LEASES));
            assertEquals(baseline, TransientExpressionSession.liveLeaseCount());
            try (var fresh = runtime.compileTransient(runtime.generation(), "return 2;",
                TransientExpressionSession.Privilege.LOCAL_WATCH, TransientExpressionSession.Purpose.WATCH,
                "test:fresh-after-retire", () -> false)) {
                assertEquals(2f, runtime.executeTransient(inputs(), fresh));
            }
        }
        assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
    }

    @Test
    void transientPreparationFailuresAndActiveRoundCannotLeakQuotaOrAccess(@TempDir Path temp) throws Exception {
        var metrics = new ExpressionEngineMetrics();
        var input = input("1");
        int baseline = TransientExpressionSession.liveLeaseCount();
        try (var module = factory(track(artifactStore(temp, track(new AtomicSharedCache(temp)))), metrics).create(
            () -> false, input.model(), "player", "main", input.profile(), false, input.definition(), null,
            input.settings(), input.configBytes()); var runtime = new EntityExpressionRuntime()) {
            TestExpressionModules.replace(runtime, module, Map.of());
            long holds = metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES);
            assertThrows(java.util.concurrent.CancellationException.class,
                () -> runtime.compileTransient(runtime.generation(), "1",
                    TransientExpressionSession.Privilege.LOCAL_WATCH, TransientExpressionSession.Purpose.WATCH,
                    "test:cancel-prepare", () -> true));
            assertThrows(com.elfmcys.ysm.expression.frontend.MolangFrontendException.class,
                () -> runtime.compileTransient(runtime.generation(), "(",
                    TransientExpressionSession.Privilege.LOCAL_WATCH, TransientExpressionSession.Purpose.WATCH,
                    "test:syntax-prepare", () -> false));
            assertThrows(IllegalStateException.class, () -> runtime.observe(inputs(), evaluation -> {
                runtime.compileTransient(runtime.generation(), "1", TransientExpressionSession.Privilege.LOCAL_WATCH,
                    TransientExpressionSession.Purpose.WATCH, "test:active-prepare", () -> false);
                return null;
            }));
            assertEquals(holds, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
            assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_ACCESS_LEASES));
            assertEquals(baseline, TransientExpressionSession.liveLeaseCount());
        }
        assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
    }

    @Test
    void productionTransientQueueAndWatchReadOneCurrentOwner(@TempDir Path temp) throws Exception {
        for (boolean warm : List.of(false, true))
            productionTransientQueueAndWatch(temp.resolve(Boolean.toString(warm)), warm);
    }

    @Test
    void originalWeddingControllerWithoutOptionalProviderKeepsAuthoredBranches(@TempDir Path temp) throws Exception {
        weddingControllerWithoutOptionalProvider(temp, List.of(false, true));
    }

    public static void main(String[] args) throws Exception {
        com.elfmcys.ysm.testutil.NativeLibraryExtension.loadNativeLibrary();
        new ExpressionArtifactPipelineTest().weddingControllerWithoutOptionalProvider(Path.of(args[0]),
            List.of(args[1].equals("DISK")));
    }

    private void weddingControllerWithoutOptionalProvider(Path temp, List<Boolean> modes) throws Exception {
        var initializer = Class.forName("com.elfmcys.ysm.expression.host.ComponentScopeTest")
            .getDeclaredMethod("initializeMinecraftEntityClasses");
        initializer.setAccessible(true);
        initializer.invoke(null);
        var unsafe = com.elfmcys.ysm.util.UnsafeUtil.getUnsafe();
        var subject = (SwordSubject)unsafe.allocateInstance(SwordSubject.class);
        var position = net.minecraft.world.entity.Entity.class.getDeclaredField("position");
        position.setAccessible(true);
        position.set(subject, net.minecraft.world.phys.Vec3.ZERO);
        var item = new net.minecraft.world.item.Item(new net.minecraft.world.item.Item.Properties());
        var holder = item.builtInRegistryHolder();
        var bindTags = holder.getClass().getDeclaredMethod("bindTags", java.util.Collection.class);
        bindTags.setAccessible(true);
        bindTags.invoke(holder, List.of(net.minecraft.tags.ItemTags.SWORDS));
        net.minecraftforge.registries.ForgeRegistries.ITEMS
            .register(new net.minecraft.resources.ResourceLocation("test", "wedding_sword"), item);
        subject.sword = new net.minecraft.world.item.ItemStack(item);
        var source = Files.readString(Path.of(
            "src/main/resources/assets/ysm/builtin/wine_fox/18_wedding/functions/简单万用BC动画控制器@player_ctrl_swing.molang"));
        var input = input();
        var strings =
            StringDataProto.newBuilder().addUserFunctions(eventFunction("@player_ctrl_swing", source)).build();
        var host = ExpressionHost.create(HostAvailability.none());
        var paths = temp.resolve("cache");
        for (boolean warm : modes) {
            var metrics = new ExpressionEngineMetrics();
            var module =
                pipelineFactory(track(artifactStore(paths, track(new AtomicSharedCache(paths)))), host, metrics).create(
                    () -> false, input.model(), "player", "main", input.profile(), false, input.definition(), strings,
                    input.settings(), input.configBytes());
            assertEquals(warm ? ExpressionArtifactStore.Source.DISK : ExpressionArtifactStore.Source.COLD,
                module.source());
            assertTrue(module.compilationReport().statementWarnings().isEmpty());
            if (warm) {
                for (var stage : List.of(EngineMetrics.Stage.SEMANTIC_ANALYSIS, EngineMetrics.Stage.SYNTAX_GENERATION,
                    EngineMetrics.Stage.BACKEND_COMPILATION)) {
                    assertEquals(0, metrics.snapshot().stageCalls(stage));
                }
                assertEquals(0, metrics.snapshot().portableProgramDecodes());
            }
            var animations = TestExpressionModules.store(module, Map.of());
            var runtime = new EntityExpressionRuntime();
            var owner = com.elfmcys.ysm.expression.host.TestComponentHolders.owner((Entity)subject);
            var domainCalls = new java.util.ArrayList<String>();
            var sounds = new com.elfmcys.ysm.client.sound.instance.SoundInstanceManager() {
                public boolean playSound(com.elfmcys.ysm.client.entity.AnimatableEntity<?> target, ModelSoundId id,
                    String name, boolean force,
                    java.util.function.Consumer<com.elfmcys.ysm.client.sound.instance.SoundControl> configure) {
                    org.junit.jupiter.api.Assertions.assertSame(owner, target);
                    domainCalls.add("sound:" + id + ":" + name + ":" + force);
                    return true;
                }
            };
            com.elfmcys.ysm.expression.host.TestComponentHolders.installProcessor(owner,
                net.minecraft.util.RandomSource.create(), sounds);
            var target = new com.elfmcys.ysm.geckolib3.core.controller.CodedAnimationController<>(owner, "oracle", 0,
                event -> com.elfmcys.ysm.geckolib3.core.PlayState.CONTINUE) {
                public void setBeginningTransitionLength(float seconds) {
                    domainCalls.add("transition:" + seconds);
                }

                public void setAnimation(String name, com.elfmcys.ysm.geckolib3.core.builder.LoopType loop) {
                    domainCalls.add("animation:" + name + ":" + loop);
                }

                public void indicateReload() {
                    domainCalls.add("reload");
                }
            };
            var components = BuiltinDeclarations.createComponents(owner, host);
            runtime.replace(animations, components);
            var controller = new com.elfmcys.ysm.expression.host.ControllerExecutionState(false, target);
            var event = new com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent<>(owner, 0, 0, 0, null,
                new com.elfmcys.ysm.geckolib3.model.provider.data.EntityModelData(), null);
            event.setCodedAnimationController(target);
            var inputs = new MinecraftRuntimeInputs<Entity>() {
                public net.minecraft.world.entity.Entity entity() {
                    return subject;
                }

                public com.elfmcys.ysm.client.entity.AnimatableEntity<?> animatable() {
                    return null;
                }

                public com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent<?> animationEvent() {
                    return event;
                }

                public net.minecraft.util.RandomSource randomSource() {
                    return null;
                }

                public com.elfmcys.ysm.expression.host.ControllerExecutionState controllerState() {
                    return controller;
                }

                public com.elfmcys.ysm.expression.host.AnimationExecutionState animationState() {
                    return null;
                }

            };
            var invocation = new EntityExpressionRuntime.InvocationInputs(inputs);
            var location = new ModelProgramInventory.SemanticLocation("player", "function/@player_ctrl_swing",
                ProgramRole.EVENT_CODED_CONTROLLER, "player_ctrl_swing:0");
            var program = module.requireFloatProgram(location);
            try {
                for (int stage : List.of(2, 3, 1)) {
                    try (var session = runtime.compileTransient(runtime.generation(), "v.attackStage=" + stage,
                        TransientExpressionSession.Privilege.LOCAL_DEBUG, TransientExpressionSession.Purpose.WATCH,
                        "wedding-stage", () -> false)) {
                        runtime.executeTransient(invocation, session);
                    }
                    domainCalls.clear();
                    subject.swinging = true;
                    float result = runtime.update(invocation, evaluation -> evaluation.evaluate(program));
                    assertEquals(2, result);
                    String animation = stage == 2 ? "Attackdown4" : stage == 3 ? "Attackdown5" : "Attackdown3";
                    String sound = stage == 2 ? "swingswordtwo" : stage == 3 ? "swingswordspin" : "swingsword";
                    assertEquals(List.of("transition:0.05", "animation:" + animation + ":null",
                        "sound:" + ModelSoundId.string(sound) + ":" + sound + ":false"), domainCalls);
                    System.out.println("WEDDING_ORACLE " + module.source() + " stage=" + stage + " result=" + result
                        + " actions=" + domainCalls);
                }
                subject.swinging = false;
                for (boolean finished : List.of(false, true)) {
                    controller.setAllAnimationsFinished(finished);
                    domainCalls.clear();
                    float result = runtime.update(invocation, evaluation -> evaluation.evaluate(program));
                    assertEquals(0, result);
                    assertEquals(finished ? List.of("reload") : List.of(), domainCalls);
                    System.out.println("WEDDING_ORACLE " + module.source() + " swing=false finished=" + finished
                        + " actions=" + domainCalls);
                }
            } finally {
                runtime.close();
                animations.close();
                components.invalidate();
            }
            com.elfmcys.ysm.testutil.DerivedStorageTestScope.drain();
        }
    }

    private static final class SwordSubject extends net.minecraft.world.entity.decoration.ArmorStand {
        private net.minecraft.world.item.ItemStack sword;

        @Override
        public java.util.UUID getUUID() {
            return new java.util.UUID(0, 1);
        }

        // No SynchedEntityData is installed; these fixtures do not consume locomotion facts.
        @Override
        public boolean isDeadOrDying() {
            return true;
        }

        private SwordSubject() {
            super(net.minecraft.world.entity.EntityType.ARMOR_STAND, null);
        }

        @Override
        public boolean isSleeping() {
            return false;
        }

        @Override
        public net.minecraft.world.item.ItemStack getItemBySlot(net.minecraft.world.entity.EquipmentSlot slot) {
            return sword;
        }
    }

    private void productionTransientQueueAndWatch(Path temp, boolean warm) throws Exception {
        var initializer = Class.forName("com.elfmcys.ysm.expression.host.ComponentScopeTest")
            .getDeclaredMethod("initializeMinecraftEntityClasses");
        initializer.setAccessible(true);
        initializer.invoke(null);
        var subject = (net.minecraft.world.entity.Entity)com.elfmcys.ysm.util.UnsafeUtil.getUnsafe()
            .allocateInstance(net.minecraft.world.entity.decoration.ArmorStand.class);
        var input = input("fn.reader()+fn.actor()");
        var strings = StringDataProto.newBuilder()
            .addUserFunctions(eventFunction("@player_init", "fn.writer(); return fn.reader()+fn.actor();"))
            .addUserFunctions(eventFunction("reader", "return v.sample;"))
            .addUserFunctions(eventFunction("writer", "v.sample=1;return 0;"))
            .addUserFunctions(eventFunction("actor", "ysm.sync(9);return 5;")).build();
        var paths = temp.resolve("cache");
        if (warm)
            factory(track(artifactStore(paths, track(new AtomicSharedCache(paths)))), new ExpressionEngineMetrics())
                .create(() -> false, input.model(), "player", "main", input.profile(), false, input.definition(),
                    strings, input.settings(), input.configBytes())
                .close();
        com.elfmcys.ysm.testutil.DerivedStorageTestScope.drain();
        var moduleMetrics = new ExpressionEngineMetrics();
        var module = factory(track(artifactStore(paths, track(new AtomicSharedCache(paths)))), moduleMetrics).create(
            () -> false, input.model(), "player", "main", input.profile(), false, input.definition(), strings,
            input.settings(), input.configBytes());
        assertEquals(warm ? ExpressionArtifactStore.Source.DISK : ExpressionArtifactStore.Source.COLD, module.source());
        var animations = TestExpressionModules.store(module, Map.of());
        try (var target = QueueOwner.expressionTarget(animations); var model = new QueueOwner(subject)) {
            model.installExpressionTarget(target);
            var processor = model.animation.processor();
            var productionInputs = new InvocationInputs<Entity>() {
                public net.minecraft.world.entity.Entity entity() {
                    return subject;
                }

            };
            var invocation = new EntityExpressionRuntime.InvocationInputs(productionInputs);
            var watches = new com.elfmcys.ysm.geckolib3.core.processor.DebugInfo();
            int programsBefore = TransientExpressionSession.liveLeaseCount();
            var programMetrics = transientProgramMetrics();
            long leasesBefore = programMetrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_PROGRAM_LEASES);
            var pending = (AtomicInteger)transientProcessorField(processor, "pendingTransientCompiles");
            var owned = (AtomicInteger)transientProcessorField(processor, "ownedTransientRequests");
            processor.setDebugInfo(watches);
            assertEquals("UNSET", queued(model, processor, invocation, "return q.position(3);",
                TransientExpressionSession.Privilege.LOCAL_DEBUG).message());
            assertEquals("0.0",
                queued(model, processor, invocation, "return 0;", TransientExpressionSession.Privilege.LOCAL_DEBUG)
                    .message());
            assertEquals("false",
                queued(model, processor, invocation, "return false;", TransientExpressionSession.Privilege.LOCAL_DEBUG)
                    .message());
            var executionResult = queued(model, processor, invocation, "v.sample=7;return v.sample;",
                TransientExpressionSession.Privilege.LOCAL_EXECUTE);
            assertEquals("7.0", executionResult.message());
            assertFalse(executionResult.syntaxError());
            watches.add(com.elfmcys.ysm.geckolib3.core.processor.DebugInfo.Phase.PRE_ANIMATION, "current",
                "return fn.reader();");
            watches.add(com.elfmcys.ysm.geckolib3.core.processor.DebugInfo.Phase.PRE_ANIMATION, "direct",
                "return v.sample;");
            awaitWatch(model, processor, invocation, watches, "7.0");
            assertEquals("9.0", queued(model, processor, invocation, "v.sample=9;return v.sample;",
                TransientExpressionSession.Privilege.LOCAL_EXECUTE).message());
            awaitWatch(model, processor, invocation, watches, "9.0");
            assertEquals("1.0", queued(model, processor, invocation, "fn.writer();return v.sample;",
                TransientExpressionSession.Privilege.LOCAL_DEBUG).message());
            awaitWatch(model, processor, invocation, watches, "1.0");
            assertEquals("6.0", queued(model, processor, invocation, "return fn.actor()+1;",
                TransientExpressionSession.Privilege.LOCAL_DEBUG).message());
            assertEquals("6.0", queued(model, processor, invocation, "return fn.actor()+1;",
                TransientExpressionSession.Privilege.LOCAL_EXECUTE).message());
            var syntaxError =
                queued(model, processor, invocation, "(", TransientExpressionSession.Privilege.LOCAL_EXECUTE);
            assertTrue(syntaxError.syntaxError());
            assertTrue(syntaxError.message().contains("expected expression"));

            var pre = com.elfmcys.ysm.geckolib3.core.processor.DebugInfo.Phase.PRE_ANIMATION;
            watches.add(pre, "direct", "return 27;");
            processor.prepareTransientWork();
            awaitTransientCompiles(pending);
            watches.add(pre, "direct", "return v.sample;");
            awaitWatch(model, processor, invocation, watches, "1.0");
            assertEquals(programsBefore + 2, TransientExpressionSession.liveLeaseCount());
            assertEquals(leasesBefore + 2,
                programMetrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_PROGRAM_LEASES));
            assertEquals(2, moduleMetrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_ACCESS_LEASES));
            watches.remove("direct");
            processor.prepareTransientWork();
            assertEquals(programsBefore + 1, TransientExpressionSession.liveLeaseCount());
            assertEquals(1, moduleMetrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_ACCESS_LEASES));

            var cancelledResults = new java.util.ArrayList<String>();
            model.executeTransient("return 19;", TransientExpressionSession.Privilege.LOCAL_DEBUG, true,
                result -> cancelledResults.add(result.message()));
            awaitTransientCompiles(pending);
            assertEquals(programsBefore + 2, TransientExpressionSession.liveLeaseCount());
            processor.clearModel();
            assertEquals(List.of("Error: transient request cancelled"), cancelledResults);
            assertEquals(programsBefore, TransientExpressionSession.liveLeaseCount(),
                "Closing the inbox must close compiled but unadopted programs and active watches");

            var commandInbox = transientProcessorField(processor, "transientInbox");
            var watchInbox = transientProcessorField(processor, "watchInbox");
            watches.clear();
            watches.add(pre, "late", "return 21;");
            // Hold both inbox monitors so accepted workers cannot finish their cancellation checks before retirement.
            synchronized (commandInbox) {
                synchronized (watchInbox) {
                    model.executeTransient("return 23;", TransientExpressionSession.Privilege.LOCAL_DEBUG, true,
                        result -> cancelledResults.add(result.message()));
                    processor.prepareTransientWork();
                    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
                    while (TransientExpressionSession.liveLeaseCount() == programsBefore
                        && System.nanoTime() < deadline)
                        Thread.sleep(10);
                    assertTrue(TransientExpressionSession.liveLeaseCount() > programsBefore);
                    assertEquals(2, pending.get());
                    processor.clearModel();
                }
            }
            awaitTransientCompiles(pending);
            assertEquals(List.of("Error: transient request cancelled"), cancelledResults);
            assertEquals(0, owned.get());
            assertEquals(programsBefore, TransientExpressionSession.liveLeaseCount());
            assertEquals(leasesBefore, programMetrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_PROGRAM_LEASES));
            assertEquals(0, moduleMetrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_GENERATION_LEASES));
            assertEquals(0, moduleMetrics.snapshot().active(EngineMetrics.Owner.TRANSIENT_ACCESS_LEASES));
        }
    }

    private static Object
        transientProcessorField(com.elfmcys.ysm.geckolib3.core.processor.AnimationProcessor<?> processor, String name)
            throws ReflectiveOperationException {
        var field = processor.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(processor);
    }

    private static void awaitTransientCompiles(AtomicInteger pending) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
        while (pending.get() != 0 && System.nanoTime() < deadline)
            Thread.sleep(10);
        assertEquals(0, pending.get());
    }

    private static TransientResult queued(QueueOwner model,
        com.elfmcys.ysm.geckolib3.core.processor.AnimationProcessor<?> processor,
        EntityExpressionRuntime.InvocationInputs inputs, String source, TransientExpressionSession.Privilege privilege)
        throws Exception {
        var result = new java.util.concurrent.CompletableFuture<TransientResult>();
        model.executeTransient(source, privilege, true, result::complete);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
        while (!result.isDone() && System.nanoTime() < deadline) {
            processor.prepareTransientWork();
            model.getExpressionRuntime().animationPass(inputs, false, evaluation -> {
                processor.processTransientTasks(evaluation, true);
                return null;
            }, delta -> {
            });
            Thread.sleep(10);
        }
        return result.get(1, java.util.concurrent.TimeUnit.SECONDS);
    }

    private static void awaitWatch(QueueOwner model,
        com.elfmcys.ysm.geckolib3.core.processor.AnimationProcessor<?> processor,
        EntityExpressionRuntime.InvocationInputs inputs, com.elfmcys.ysm.geckolib3.core.processor.DebugInfo watches,
        String expected) throws Exception {
        var values = new java.util.HashMap<String, String>();
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15);
        do {
            processor.prepareTransientWork();
            model.getExpressionRuntime().animationPass(inputs, false, evaluation -> {
                processor.processTransientTasks(evaluation, true);
                return null;
            }, delta -> {
            });
            watches.enumerate(values::put);
            if (expected.equals(values.get("current")) && expected.equals(values.get("direct")))
                return;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        assertEquals(expected, values.get("current"));
        assertEquals(expected, values.get("direct"));
    }

    private static final class QueueOwner extends com.elfmcys.ysm.client.entity.GuiExpressionTestEntity {
        private QueueOwner(Entity subject) {
            super(subject);
        }

        @Override
        public int getFrameRateLimit() {
            return 60;
        }

        @Override
        protected com.elfmcys.ysm.model.resource.client.ModelResourcePurpose resourcePurpose() {
            return com.elfmcys.ysm.model.resource.client.ModelResourcePurpose.FULL;
        }

        public net.minecraft.resources.ResourceLocation getTextureLocation() {
            return null;
        }

        public float getWidthScale() {
            return 1;
        }

        public float getHeightScale() {
            return 1;
        }

        public com.elfmcys.ysm.geckolib3.core.builder.Animation getAnimation(String name) {
            return null;
        }

    }

    @Test
    void corruptEnvelopeIsRebuiltWithoutQuarantine(@TempDir Path temp) throws Exception {
        var paths = temp.resolve("cache");
        var shared = track(new AtomicSharedCache(paths));
        var firstStore = track(artifactStore(paths, shared));
        var input = input();
        var first = factory(firstStore, new ExpressionEngineMetrics()).create(() -> false, input.model(), "player",
            "main", input.profile(), false, input.definition(), null, input.settings(), input.configBytes());
        var identity = first.identity();
        first.close();
        firstStore.awaitPersistence();
        var artifactPath = firstStore.path(identity);
        var tampered = Files.readAllBytes(artifactPath);
        tampered[0] ^= 0x7f;
        Files.write(artifactPath, tampered);

        var metrics = new ExpressionEngineMetrics();
        var rebuilt = factory(track(artifactStore(paths, shared)), metrics).create(() -> false, input.model(), "player",
            "main", input.profile(), false, input.definition(), null, input.settings(), input.configBytes());
        assertEquals(ExpressionArtifactStore.Source.COLD, rebuilt.source());
        assertEquals(1, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
        rebuilt.close();

        com.elfmcys.ysm.testutil.DerivedStorageTestScope.drain();
        try (var files = Files.list(artifactPath.getParent())) {
            assertEquals(0,
                files.filter(path -> path.getFileName().toString().startsWith(artifactPath.getFileName() + ".corrupt-"))
                    .count());
        }
        assertTrue(artifactPath.normalize().startsWith(paths));
        assertFalse(artifactPath.toString().contains(".."));
    }

    @ParameterizedTest
    @CsvSource({"file,Missing cached Molang file,server,true",
        "envelope,Unsupported expression artifact envelope,client,true",
        "artifact,BAD_MAGIC at artifact byte offset,client,true",
        "truncated,Truncated expression artifact envelope,client,true", "class,Invalid cached Molang code,client,true",
        "class,Invalid cached Molang code,client,false"})
    void persistentAotLoadFailureIsReportedOnceBeforeRebuilding(String damagedPart, String reason, String origin,
        boolean enabled, @TempDir Path temp) throws Exception {
        var input = input();
        var cache = track(new AtomicSharedCache(temp));
        var store = track(artifactStore(temp, cache));
        var metrics = new ExpressionEngineMetrics();
        var factory = factory(store, metrics);
        try (var trace = new TraceTestScope()) {
            var client = trace.client();
            var reportsOnClient = new java.util.ArrayList<String>();
            client.setDisplay((time, level, scope, content) -> {
                if (level == Level.ERROR)
                    reportsOnClient.add(content);
            });
            var owner = origin.equals("server") ? trace.startServer() : client;
            owner.set(TraceCategory.RESOURCE, enabled);
            try (var ignored = StorageTrace.use(owner.context())) {
                final Path artifact;
                try (var first = prepareAot(factory, input)) {
                    assertEquals(ExpressionArtifactStore.Source.COLD, first.source());
                    store.awaitPersistence();
                    artifact = store.path(first.identity());
                }
                store.clearMemory();
                try (var warm = prepareAot(factory, input)) {
                    assertEquals(ExpressionArtifactStore.Source.DISK, warm.source());
                }
                assertEquals(1, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
                assertTrue(trace.events().stream().noneMatch(event -> event.getLevel() == Level.ERROR));

                switch (damagedPart) {
                    case "file" -> Files.delete(artifact);
                    case "envelope" -> {
                        var bytes = Files.readAllBytes(artifact);
                        bytes[0] ^= 1;
                        Files.write(artifact, bytes);
                    }
                    case "truncated" -> Files.write(artifact, new byte[5]);
                    case "class" -> {
                        var bytes = Files.readAllBytes(artifact);
                        var data = ByteBuffer.wrap(bytes);
                        int offset = AotArtifactEnvelope.HEADER_BYTES;
                        while (offset <= bytes.length - Integer.BYTES && data.getInt(offset) != 0xcafebabe)
                            offset++;
                        assertTrue(offset <= bytes.length - Integer.BYTES, "a generated class must be present");
                        bytes[offset] = 0;
                        Files.write(artifact, bytes);
                    }
                    case "artifact" -> {
                        var bytes = Files.readAllBytes(artifact);
                        bytes[AotArtifactEnvelope.HEADER_BYTES] ^= 1;
                        Files.write(artifact, bytes);
                    }
                    default -> throw new AssertionError(damagedPart);
                }
                store.clearMemory();
                try (var rebuilt = prepareAot(factory, input)) {
                    assertEquals(ExpressionArtifactStore.Source.COLD, rebuilt.source());
                    store.awaitPersistence();
                }
                store.clearMemory();
                try (var warm = prepareAot(factory, input)) {
                    assertEquals(ExpressionArtifactStore.Source.DISK, warm.source());
                }
                assertEquals(2, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
            }
            var errors = trace.events().stream().filter(event -> event.getLevel() == Level.ERROR)
                .map(event -> event.getMessage().getFormattedMessage()).toList();
            assertEquals(enabled && origin.equals("client") ? 1 : 0, reportsOnClient.size());
            assertEquals(enabled ? 1 : 0, errors.size(), errors::toString);
            if (!enabled)
                return;
            var error = errors.get(0);
            assertTrue(
                error.contains(
                    "[RESOURCE] origin=" + origin + " Rebuilding cached Molang code for models/fox.ysm (player/main)"),
                error);
            assertTrue(error.contains(reason), error);
        }
    }

    private static RenderTargetExpressionModule prepareAot(RenderTargetExpressionModuleFactory factory, Input input)
        throws IOException {
        return factory.createSet(() -> false, input.model().containerId(), "player", ExpressionSet.MAIN,
            factory.expressionBinding(), ExpressionSet.MAIN.select(input.definition()), null, input.settings(),
            input.configBytes(), ModelResourcePurpose.FULL, CompilerOptions.DEFAULT, null, null, "models/fox.ysm");
    }

    @Test
    void unknownAotHeaderIsRejectedBeforeArtifactDecode(@TempDir Path temp) throws Exception {
        var paths = temp.resolve("cache");
        var shared = track(new AtomicSharedCache(paths));
        var store = track(artifactStore(paths, shared));
        var input = input();
        var first = factory(store, new ExpressionEngineMetrics()).create(() -> false, input.model(), "player", "main",
            input.profile(), false, input.definition(), null, input.settings(), input.configBytes());
        store.awaitPersistence();
        var artifactPath = store.path(first.identity());
        first.close();
        var bytes = Files.readAllBytes(artifactPath);
        ByteBuffer.wrap(bytes).putLong(0, 99);
        Files.write(artifactPath, bytes);

        var metrics = new ExpressionEngineMetrics();
        var rebuilt = factory(track(artifactStore(paths, shared)), metrics).create(() -> false, input.model(), "player",
            "main", input.profile(), false, input.definition(), null, input.settings(), input.configBytes());
        assertEquals(ExpressionArtifactStore.Source.COLD, rebuilt.source());
        assertEquals(1, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
        rebuilt.close();
    }

    @Test
    void staleExactIdentityCannotPopulateAnotherLookup(@TempDir Path temp) throws Exception {
        var paths = temp.resolve("cache");
        var shared = track(new AtomicSharedCache(paths));
        var store = track(artifactStore(paths, shared));
        var input = input();
        var player = factory(store, new ExpressionEngineMetrics()).create(() -> false, input.model(), "player", "main",
            input.profile(), false, input.definition(), null, input.settings(), input.configBytes());
        store.awaitPersistence();
        var playerEnvelope = Files.readAllBytes(store.path(player.identity()));
        player.close();
        var npc = factory(store, new ExpressionEngineMetrics()).create(() -> false, input.model(), "npc", "main",
            input.profile(), false, input.definition(), null, input.settings(), input.configBytes());
        store.awaitPersistence();
        var npcPath = store.path(npc.identity());
        npc.close();
        Files.write(npcPath, playerEnvelope);

        var metrics = new ExpressionEngineMetrics();
        var rebuilt = factory(track(artifactStore(paths, shared)), metrics).create(() -> false, input.model(), "npc",
            "main", input.profile(), false, input.definition(), null, input.settings(), input.configBytes());
        assertEquals(ExpressionArtifactStore.Source.COLD, rebuilt.source());
        assertEquals("npc", rebuilt.identity().targetId());
        assertEquals(1, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
        rebuilt.close();
    }

    @Test
    void frozenTransientCompilationRetainsStoreUntilLateResultsAreDiscarded(@TempDir Path temp) throws Exception {
        try (var trace = new TraceTestScope(); var ignored = StorageTrace.use(trace.client().context())) {
            trace.client().set(TraceCategory.RESOURCE, true);
            verifyLateTransientResultsReleaseStore(temp, trace);
        }
    }

    private void verifyLateTransientResultsReleaseStore(Path temp, TraceTestScope trace) throws Exception {
        var metrics = new ExpressionEngineMetrics();
        var input = input();
        var module = factory(track(artifactStore(temp, track(new AtomicSharedCache(temp)))), metrics).create(
            () -> false, input.model(), "player", "main", input.profile(), false, input.definition(), null,
            input.settings(), input.configBytes());
        var animations = TestExpressionModules.store(module, Map.of());
        var runtime = new EntityExpressionRuntime();
        runtime.replace(animations, TestExpressionModules.linkage(module));
        int programs = TransientExpressionSession.liveLeaseCount();
        var request = runtime.prepareTransient(runtime.generation(), "return 7;",
            TransientExpressionSession.Privilege.LOCAL_DEBUG, TransientExpressionSession.Purpose.ONE_SHOT, "late");
        var secondRequest = runtime.prepareTransient(runtime.generation(), "return 11;",
            TransientExpressionSession.Privilege.LOCAL_DEBUG, TransientExpressionSession.Purpose.ONE_SHOT, "second");
        animations.close();
        runtime.close();
        assertFalse(animations.isClosed());
        assertEquals(2, animations.activeUses());
        assertEquals(1, animationLifetimeEvents(trace, "retire"));
        assertEquals(0, animationLifetimeEvents(trace, "close"));
        var compiler = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var result = compiler.submit(() -> request.compile(() -> false));
            try (var session = result.get(30, java.util.concurrent.TimeUnit.SECONDS)) {
                assertThrows(IllegalStateException.class, () -> runtime.attachTransient(request, session));
                assertEquals(programs + 1, TransientExpressionSession.liveLeaseCount());
            }
            assertEquals(programs, TransientExpressionSession.liveLeaseCount());
            assertEquals(2, animations.activeUses(), "The request owns the completed result handoff");
            request.close();
            assertFalse(animations.isClosed());
            var second = compiler.submit(() -> secondRequest.compile(() -> false));
            try (var session = second.get(30, java.util.concurrent.TimeUnit.SECONDS)) {
                assertThrows(IllegalStateException.class, () -> runtime.attachTransient(secondRequest, session));
            }
            assertEquals(programs, TransientExpressionSession.liveLeaseCount());
            assertFalse(animations.isClosed(), "Closing a late program does not discard its request");
            secondRequest.close();
            assertTrue(animations.isClosed());
            assertEquals(1, animationLifetimeEvents(trace, "close"));
            assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
        } finally {
            compiler.shutdownNow();
            request.close();
            secondRequest.close();
            animations.close();
        }
    }

    private static long animationLifetimeEvents(TraceTestScope trace, String action) {
        return trace
            .events().stream().filter(event -> event.getLevel() == Level.INFO).filter(event -> event.getMessage()
                .getFormattedMessage().contains("animation_store_" + action + " resource=player result=success"))
            .count();
    }

    @Test
    void targetCloseSealsNewRetainsWhileOwnedLeaseCanFinish(@TempDir Path temp) throws Exception {
        var paths = temp.resolve("cache");
        var metrics = new ExpressionEngineMetrics();
        var input = input();
        var module = factory(track(artifactStore(paths, track(new AtomicSharedCache(paths)))), metrics).create(
            () -> false, input.model(), "player", "main", input.profile(), false, input.definition(), null,
            input.settings(), input.configBytes());
        var lease = module.retain();
        module.close();
        assertThrows(IllegalStateException.class, module::retain);
        assertThrows(IllegalStateException.class,
            () -> module.newInstance((dev.semaweave.RuntimeLinkage<MolangContext>)null));
        assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.RESOURCES));
        assertEquals(1, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
        lease.close();
        assertEquals(0, metrics.snapshot().active(EngineMetrics.Owner.RESOURCE_LEASES));
    }

    @Test
    void missingOrWrongShapeSemanticBindingIsRejected(@TempDir Path temp) throws Exception {
        var paths = temp.resolve("cache");
        var input = input();
        var module =
            factory(track(artifactStore(paths, track(new AtomicSharedCache(paths)))), new ExpressionEngineMetrics())
                .create(() -> false, input.model(), "player", "main", input.profile(), false, input.definition(), null,
                    input.settings(), input.configBytes());
        try (module) {
            assertThrows(IllegalArgumentException.class,
                () -> module.requireProgram("animation/main/missing/blend-weight", ProgramRole.ANIMATION_SAMPLE, ""));
            assertThrows(IllegalArgumentException.class,
                () -> module.requireProgram("animation/main/idle/blend-weight", ProgramRole.ANIMATION_INSTRUCTION, ""));
        }
    }

    @Test
    void configLabelRoutesBindAndExecuteInDeclaredOrder(@TempDir Path temp) throws Exception {
        var frontend = new MolangFrontend();
        var form = com.elfmcys.ysm.proto.mixel.manifest.info.ConfigFormsProto.newBuilder().setType("radio").setTitle("")
            .setDescription("").setStep(1).setMin(0).setMax(1)
            .setReadProgram(EncodedProgramMapper.toProto(frontend.compile("v.mode",
                MolangFrontend.SourceMode.EXPRESSION, new MolangFrontend.SourceLocation("test/config/read")).program()))
            .setWriteProgram(
                EncodedProgramMapper.toProto(frontend.compile("v.mode=t.value", MolangFrontend.SourceMode.CONFIG_WRITE,
                    new MolangFrontend.SourceLocation("test/config/write")).program()));
        var names = List.of("z-default", "a-alternate");
        for (int index = 0; index < names.size(); index++) {
            form.addLabels(
                com.elfmcys.ysm.proto.mixel.manifest.info.ConfigLabelProto.newBuilder().setName(names.get(index))
                    .setActionProgram(EncodedProgramMapper
                        .toProto(frontend.compile("v.mode=" + index, MolangFrontend.SourceMode.INSTRUCTION,
                            new MolangFrontend.SourceLocation("test/config/label/" + index)).program()))
                    .build());
        }
        var settings =
            input().settings().toBuilder()
                .addExtraAnimationButtons(com.elfmcys.ysm.proto.mixel.manifest.info.ExtraAnimationButtonProto
                    .newBuilder().setId("expression").setName("").setSound("").addConfigForms(form.build()).build())
                .build();
        var input = input();
        var paths = temp.resolve("cache");
        try (
            var module =
                factory(track(artifactStore(paths, track(new AtomicSharedCache(paths)))), new ExpressionEngineMetrics())
                    .create(() -> false, input.model(), "player", "main", input.profile(), false, input.definition(),
                        null, settings, ProtoUtil.serializeToArray(settings));
            var runtime = new EntityExpressionRuntime()) {
            TestExpressionModules.replace(runtime, module, Map.of());
            var route = new com.elfmcys.ysm.info.roulette.forms.ConfigActionRoute("expression", 0);
            assertEquals(0f, runtime.readConfigFloat(inputs(), runtime.generation(), route));
            for (int index : List.of(1, 0, 1)) {
                module.requireProgram(route.labelLocation(), ProgramRole.CONFIG_LABEL_ACTION,
                    route.labelDiscriminator(names.get(index), index));
                runtime.executeConfigLabel(inputs(), runtime.generation(), route, names.get(index), index);
                assertEquals((float)index, runtime.readConfigFloat(inputs(), runtime.generation(), route));
            }
        }
    }

    @Test
    void defaultEqualityAndFrozenWatchPresenceFollowModelDemand(@TempDir Path temp) throws Exception {
        var input = input("(v.hh==0)+(v.hhh==0)+(v.yj==0)+(r.b==0)+(null==0)+(''==null)+(null=='')+(null==null)");
        var paths = temp.resolve("cache");
        try (var module =
            factory(track(artifactStore(paths, track(new AtomicSharedCache(paths)))), new ExpressionEngineMetrics())
                .create(() -> false, input.model(), "player", "main", input.profile(), false, input.definition(), null,
                    input.settings(), input.configBytes());
            var runtime = new EntityExpressionRuntime()) {
            TestExpressionModules.replace(runtime, module, Map.of(), RoamingRole.PRODUCER);
            var location = new ModelProgramInventory.SemanticLocation("player", "animation/main/idle/blend-weight",
                ProgramRole.ANIMATION_SAMPLE, "");
            float initial =
                runtime.update(inputs(), evaluation -> evaluation.evaluate(module.requireFloatProgram(location)));
            assertEquals(8f, initial);
            for (var source : List.of("v.hh==0", "v.hh==null", "v.hh==''", "''==v.hh", "v.hh!=1", "null==''",
                "''==null", "null==0")) {
                try (var watch = runtime.compileTransient(runtime.generation(), source,
                    TransientExpressionSession.Privilege.LOCAL_WATCH, TransientExpressionSession.Purpose.WATCH,
                    "test:unset-equality", () -> false)) {
                    assertEquals(true, runtime.executeTransient(inputs(), watch), source);
                }
            }
            var frozenDefaults = Map.of("v.hh??99", 0f, "r.b??99", 0f);
            for (var entry : frozenDefaults.entrySet()) {
                try (var watch = runtime.compileTransient(runtime.generation(), entry.getKey(),
                    TransientExpressionSession.Privilege.LOCAL_WATCH, TransientExpressionSession.Purpose.WATCH,
                    "test:unset-coalesce", () -> false)) {
                    assertEquals(entry.getValue(), runtime.executeTransient(inputs(), watch), entry.getKey());
                }
            }
            var presentDefaults = Map.<String, Object>of("0??99", 0f, "false??true", false, "''??'fallback'", "");
            for (var entry : presentDefaults.entrySet()) {
                try (var watch = runtime.compileTransient(runtime.generation(), entry.getKey(),
                    TransientExpressionSession.Privilege.LOCAL_WATCH, TransientExpressionSession.Purpose.WATCH,
                    "test:present-coalesce", () -> false)) {
                    assertEquals(entry.getValue(), runtime.executeTransient(inputs(), watch), entry.getKey());
                }
            }
            var absentBiomeCategory =
                Map.<String, Object>of("ysm.biome_category??'fallback'", "fallback", "ysm.biome_category()??73", 73f);
            for (var entry : absentBiomeCategory.entrySet()) {
                try (var watch = runtime.compileTransient(runtime.generation(), entry.getKey(),
                    TransientExpressionSession.Privilege.LOCAL_WATCH, TransientExpressionSession.Purpose.WATCH,
                    "test:biome-category-missing", () -> false)) {
                    assertEquals(entry.getValue(), runtime.executeTransient(inputs(), watch), entry.getKey());
                }
            }
        }
    }

    @Test
    void storeBindsDualRoleDeclarationsAndDispatchesOnlyTheirEventEntry(@TempDir Path root) throws Exception {
        var input = input("fn.mark();return v.hits");
        var modules =
            factory(track(artifactStore(root, track(new AtomicSharedCache(root)))), new ExpressionEngineMetrics());
        var sourceName = "mark@player_init";
        var functions =
            StringDataProto.newBuilder().addUserFunctions(eventFunction(sourceName, "v.hits=v.hits+1")).build();
        var local = new ModelProgramInventory.SemanticLocation("player", "animation/main/idle/blend-weight",
            ProgramRole.ANIMATION_SAMPLE, "");
        var proto =
            input.definition().animationFiles().get("main").animations().get(0).blendWeight().orElseThrow().program();
        for (var purpose : com.elfmcys.ysm.model.resource.client.ModelResourcePurpose.values()) {
            var binding = modules.expressionBinding();
            if (purpose.isGui())
                binding = modules.linkInterpreterBinding(binding);
            var module = modules.createSet(() -> false, input.model().containerId(), "player", ExpressionSet.MAIN,
                binding, input.definition(), functions, input.settings(), input.configBytes(), purpose,
                CompilerOptions.DEFAULT);
            try (var store = new com.elfmcys.ysm.model.resource.client.AnimationStore(module, purpose);
                var runtime = new EntityExpressionRuntime()) {
                try (var preparation = store.prepare()) {
                    preparation.initialize(com.elfmcys.ysm.model.resource.client.AnimationStore.Index.eager(Map.of()),
                        null, Map.of(), functions, java.util.Set.of(sourceName));
                }
                var function = store.functions().get("mark");
                assertEquals(ProgramRole.USER_FUNCTION, function.location().role());
                assertEquals("function/" + sourceName, function.location().location());
                var sample = module.requireFloatProgram(local, proto);
                runtime.replace(store, TestComponentHolders.linkageScope());
                var values = runtime.update(inputs(), evaluation -> {
                    var first = evaluation.evaluate(sample);
                    evaluation.dispatchPlayerInit();
                    return List.of(first, evaluation.evaluate(sample));
                });
                assertEquals(List.of(1f, 3f), values, purpose.name());
            }
        }
    }

    @Test
    void computedNaNIsZeroForWorldAndGuiExpressions(@TempDir Path temp) throws Exception {
        var paths = temp.resolve("cache");
        var modules =
            factory(track(artifactStore(paths, track(new AtomicSharedCache(paths)))), new ExpressionEngineMetrics());
        var input = input("5 + (0 / 0)");
        var location = new ModelProgramInventory.SemanticLocation("player", "animation/main/idle/blend-weight",
            ProgramRole.ANIMATION_SAMPLE, "");
        for (var purpose : com.elfmcys.ysm.model.resource.client.ModelResourcePurpose.values()) {
            var binding = modules.expressionBinding(false);
            if (purpose.isGui())
                binding = modules.linkInterpreterBinding(binding);
            var module =
                modules.createSet(() -> false, input.model().containerId(), "player", ExpressionSet.MAIN, binding,
                    input.definition(), null, input.settings(), input.configBytes(), purpose, CompilerOptions.DEFAULT);
            try (var store = TestExpressionModules.store(module, Map.of());
                var runtime = new EntityExpressionRuntime()) {
                runtime.replace(store, TestComponentHolders.linkageScope());
                var blendWeight = input.definition().animationFiles().get("main").animations().get(0).blendWeight()
                    .orElseThrow().program();
                var program = module.requireFloatProgram(location, blendWeight);
                float actual = runtime.observe(inputs(), evaluation -> evaluation.evaluate(program));
                assertEquals(5.0f, actual, purpose.name());
            }
        }
    }

    @Test
    void legacyMolangDivisionByZeroRemainsZero(@TempDir Path temp) throws Exception {
        var paths = temp.resolve("cache");
        var input = input("1 / 0");
        var modules =
            factory(track(artifactStore(paths, track(new AtomicSharedCache(paths)))), new ExpressionEngineMetrics());
        var module = modules.createSet(() -> false, input.model().containerId(), "player",
            com.elfmcys.ysm.expression.inventory.ExpressionSet.MAIN, modules.expressionBinding(false),
            input.definition(), null, input.settings(), input.configBytes(),
            com.elfmcys.ysm.model.resource.client.ModelResourcePurpose.FULL,
            new dev.semaweave.compilation.CompilerOptions(true));
        var location = new ModelProgramInventory.SemanticLocation("player", "animation/main/idle/blend-weight",
            ProgramRole.ANIMATION_SAMPLE, "");
        var runtime = new EntityExpressionRuntime();
        TestExpressionModules.replace(runtime, module, Map.of());

        try {
            float actual =
                runtime.update(inputs(), evaluation -> evaluation.evaluate(module.requireFloatProgram(location)));
            assertEquals(0.0f, actual);
        } finally {
            runtime.close();
            module.close();
        }
    }

    @Test
    void generatedRoamingStateCrossesTheHostFullAndDeltaBoundary(@TempDir Path temp) throws Exception {
        var input = input();
        var strings =
            StringDataProto.newBuilder().addUserFunctions(eventFunction("@player_update", "r.a=5;r.b=0;")).build();
        var paths = temp.resolve("cache");
        var module =
            factory(track(artifactStore(paths, track(new AtomicSharedCache(paths)))), new ExpressionEngineMetrics())
                .create(() -> false, input.model(), "player", "main", input.profile(), false,
                    ModelDataProto.newBuilder().build(), strings, input.settings(), input.configBytes());
        var location = new ModelProgramInventory.SemanticLocation("player", "function/@player_update",
            ProgramRole.EVENT_PLAYER_UPDATE, "player_update:0");
        var handlers = Map.of("player_update", List.of(module.requireEventProgram(location)));
        var producer = new EntityExpressionRuntime();
        var consumer = new EntityExpressionRuntime();

        try {
            TestExpressionModules.replace(producer, module, handlers, RoamingRole.PRODUCER);
            producer.initializeRoaming(fromMap(Map.of("a", 1.0f), module.roamingFields()));
            assertFalse(producer.hasRoamingDelta());

            producer.update(inputs(), evaluation -> {
                evaluation.dispatchPlayerUpdate(true);
                return null;
            });
            assertTrue(producer.hasRoamingDelta());
            var delta = producer.takeRoamingDelta();
            assertEquals(Map.of("a", 5.0f, "b", 0.0f), named(delta, module.roamingFields()));
            assertFalse(producer.hasRoamingDelta());
            var full = producer.takeRoamingFull();
            assertEquals(Map.of("a", 5.0f, "b", 0.0f), named(full, module.roamingFields()));

            TestExpressionModules.replace(consumer, module, handlers, RoamingRole.CONSUMER);
            consumer.initializeRoaming(full);
            assertEquals(5.0f, consumer.roamingState().orElseThrow()
                .read((short)consumer.roamingState().orElseThrow().fieldNames().indexOf("a")));
            assertEquals(0.0f, consumer.roamingState().orElseThrow()
                .read((short)consumer.roamingState().orElseThrow().fieldNames().indexOf("b")));
            consumer.applyRoamingPatch(fromMap(Map.of("a", 8.0f), module.roamingFields()));
            assertEquals(8.0f, consumer.roamingState().orElseThrow()
                .read((short)consumer.roamingState().orElseThrow().fieldNames().indexOf("a")));
            assertEquals(0.0f, consumer.roamingState().orElseThrow()
                .read((short)consumer.roamingState().orElseThrow().fieldNames().indexOf("b")));
            consumer.update(inputs(), evaluation -> {
                evaluation.dispatchPlayerUpdate(true);
                return null;
            });
            assertEquals(5.0f, consumer.roamingState().orElseThrow()
                .read((short)consumer.roamingState().orElseThrow().fieldNames().indexOf("a")));
            assertEquals(0.0f, consumer.roamingState().orElseThrow()
                .read((short)consumer.roamingState().orElseThrow().fieldNames().indexOf("b")));
            consumer.applyRoamingPatch(fromMap(Map.of("a", 8.0f), module.roamingFields()));
            assertEquals(8.0f, consumer.roamingState().orElseThrow()
                .read((short)consumer.roamingState().orElseThrow().fieldNames().indexOf("a")));

            var state = consumer.roamingState().orElseThrow();
            short b = (short)state.fieldNames().indexOf("b");
            state.write(b, 3.0f);
            var patch = fromMap(Map.of("a", 9.0f), module.roamingFields());
            consumer.applyRoamingPatch(patch);
            assertEquals(3.0f, state.read(b));
            consumer.applyRoamingFull(patch);
            assertEquals(0, Float.floatToRawIntBits(state.read(b)));
        } finally {
            producer.close();
            consumer.close();
            module.close();
        }
    }

    @Test
    void degradedLocalWriteKeepsItsMainNumberAndDoesNotPublishADelta(@TempDir Path temp) throws Exception {
        var input = input();
        var local = ModelDataProto.newBuilder()
            .putAnimationFiles("fp_arm", AnimationFileProto.newBuilder().addAnimations(animation("arm", "r.d")).build())
            .build();
        var strings = StringDataProto.newBuilder()
            .addUserFunctions(eventFunction("@player_update", "q.anim_time=r.a=1; r.c=3;")).build();
        var fallbackModel = ModelDataProto.newBuilder().putAnimationFiles("main",
            AnimationFileProto.newBuilder().addAnimations(animation("idle", "r.b+r.c")).build()).build();
        var fallbackId = new Hash256(new byte[32]);
        var borrowed = new DefaultAnimationRuntime.Source(fallbackId, "player", ExpressionSet.MAIN, fallbackModel, null)
            .borrowed();
        var metrics = new ExpressionEngineMetrics();
        var cache = track(artifactStore(temp, track(new AtomicSharedCache(temp))));
        var factory = factory(cache, metrics);
        for (var expected : List.of(ExpressionArtifactStore.Source.COLD, ExpressionArtifactStore.Source.DISK)) {
            try (var store = factory.createStore(() -> false, input.model().containerId(), "player", ExpressionSet.MAIN,
                factory.expressionBinding(), ExpressionSet.MAIN.select(local), strings, input.settings(),
                input.configBytes(), com.elfmcys.ysm.model.resource.client.ModelResourcePurpose.FULL,
                CompilerOptions.DEFAULT,
                new RenderTargetExpressionModuleFactory.MainRoaming(List.of("a", "c"), List.of("a", "b", "c")),
                borrowed); var prep = store.prepare(); var runtime = new EntityExpressionRuntime()) {
                assertEquals(expected, store.source());
                assertEquals(List.of("a", "b", "c"), store.roamingFields());
                assertEquals(1, store.diagnostics().compilationReport().statementWarnings().size());
                var location = new ModelProgramInventory.SemanticLocation("player", "function/@player_update",
                    ProgramRole.EVENT_PLAYER_UPDATE, "player_update:0");
                prep.initialize(prep.animations(List.of()), null, Map.of(), Map.of(),
                    Map.of("player_update", List.of(prep.requireEventProgram(location))));
                runtime.replace(store, TestComponentHolders.linkageScope(), RoamingRole.PRODUCER);
                runtime.initializeRoaming(com.elfmcys.ysm.expression.TestRoamingPayloads.empty());
                runtime.update(inputs(), evaluation -> {
                    evaluation.dispatchPlayerUpdate(true);
                    return null;
                });
                assertEquals(Map.of("c", 3F), named(runtime.takeRoamingDelta(), store.roamingFields()));
            }
            cache.awaitPersistence();
            cache.clearMemory();
        }
        assertEquals(1, metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
    }

    @Test
    void generatedRoamingLayoutIncludesTargetDeclaredNames(@TempDir Path temp) throws Exception {
        var input = input();
        var strings =
            StringDataProto.newBuilder().addUserFunctions(eventFunction("@player_update", "r.custom_state=5;")).build();
        var paths = temp.resolve("cache");
        var module =
            factory(track(artifactStore(paths, track(new AtomicSharedCache(paths)))), new ExpressionEngineMetrics())
                .create(() -> false, input.model(), "player", "main", input.profile(), false,
                    ModelDataProto.newBuilder().build(), strings, input.settings(), input.configBytes());
        var location = new ModelProgramInventory.SemanticLocation("player", "function/@player_update",
            ProgramRole.EVENT_PLAYER_UPDATE, "player_update:0");
        var runtime = new EntityExpressionRuntime();

        try {
            TestExpressionModules.replace(runtime, module,
                Map.of("player_update", List.of(module.requireEventProgram(location))), RoamingRole.PRODUCER);
            runtime.initializeRoaming(com.elfmcys.ysm.expression.TestRoamingPayloads.empty());
            runtime.update(inputs(), evaluation -> {
                evaluation.dispatchPlayerUpdate(true);
                return null;
            });

            assertEquals(Map.of("custom_state", 5.0f), named(runtime.takeRoamingDelta(), module.roamingFields()));
        } finally {
            runtime.close();
            module.close();
        }
    }

    @Test
    void roamingLayoutAcceptsExtraFieldsButRejectsInvalidNames(@TempDir Path temp) throws Exception {
        var input = input();
        var tooMany = new StringBuilder();
        for (int index = 0; index <= 128; index++) {
            tooMany.append("r.field_").append(index).append("=1;");
        }
        var tooManyStrings =
            StringDataProto.newBuilder().addUserFunctions(eventFunction("@player_update", tooMany.toString())).build();
        var tooManyPaths = temp.resolve("too-many");
        try (var module = factory(track(artifactStore(tooManyPaths, track(new AtomicSharedCache(tooManyPaths)))),
            new ExpressionEngineMetrics()).create(() -> false, input.model(), "player", "main", input.profile(),
                false, ModelDataProto.newBuilder().build(), tooManyStrings, input.settings(), input.configBytes())) {
            assertEquals(129, module.roamingFields().size());
        }

        var longName = "r." + "x".repeat(33) + "=1;";
        var longNameStrings =
            StringDataProto.newBuilder().addUserFunctions(eventFunction("@player_update", longName)).build();
        var longNamePaths = temp.resolve("long-name");
        assertThrows(AssetLoadException.class,
            () -> factory(track(artifactStore(longNamePaths, track(new AtomicSharedCache(longNamePaths)))),
                new ExpressionEngineMetrics()).create(() -> false, input.model(), "player", "main", input.profile(),
                    false, ModelDataProto.newBuilder().build(), longNameStrings, input.settings(),
                    input.configBytes()));
    }

    @Test
    void generatedRoamingFullPreservesTargetDeclaredNames(@TempDir Path temp) throws Exception {
        var input = input();
        var strings =
            StringDataProto.newBuilder().addUserFunctions(eventFunction("@player_update", "r.custom_state=5;")).build();
        var paths = temp.resolve("cache");
        var module =
            factory(track(artifactStore(paths, track(new AtomicSharedCache(paths)))), new ExpressionEngineMetrics())
                .create(() -> false, input.model(), "player", "main", input.profile(), false,
                    ModelDataProto.newBuilder().build(), strings, input.settings(), input.configBytes());
        var location = new ModelProgramInventory.SemanticLocation("player", "function/@player_update",
            ProgramRole.EVENT_PLAYER_UPDATE, "player_update:0");
        var producer = new EntityExpressionRuntime();
        var consumer = new EntityExpressionRuntime();

        try {
            TestExpressionModules.replace(producer, module,
                Map.of("player_update", List.of(module.requireEventProgram(location))), RoamingRole.PRODUCER);
            producer.initializeRoaming(com.elfmcys.ysm.expression.TestRoamingPayloads.empty());
            producer.update(inputs(), evaluation -> {
                evaluation.dispatchPlayerUpdate(true);
                return null;
            });

            var full = producer.takeRoamingFull();
            assertEquals(Map.of("custom_state", 5.0f), named(full, module.roamingFields()));
            assertFalse(producer.hasRoamingDelta());

            TestExpressionModules.replace(consumer, module, Map.of(), RoamingRole.CONSUMER);
            consumer.initializeRoaming(full);
            assertEquals(5.0f, consumer.roamingState().orElseThrow()
                .read((short)consumer.roamingState().orElseThrow().fieldNames().indexOf("custom_state")));
        } finally {
            producer.close();
            consumer.close();
            module.close();
        }
    }

    @Test
    void semanticRejectionKeepsTheSourceAndCauseWithoutReportingTwice(@TempDir Path temp) throws Exception {
        var input = input("break; return 3;");
        var shared = track(new AtomicSharedCache(temp));
        var host = ExpressionHost.create(HostAvailability.none(), dev.semaweave.CompilationPolicy.DEFAULT);
        var factory = new RenderTargetExpressionModuleFactory(track(artifactStore(temp, shared)),
            new AnimationInputStore(temp, shared), host, new ExpressionEngineMetrics());
        try (var trace = new TraceTestScope(); var ignored = StorageTrace.use(trace.client().context())) {
            trace.client().set(TraceCategory.RESOURCE, true);
            for (int attempt = 0; attempt < 2; attempt++) {
                var failure = assertThrows(AssetLoadException.class, () -> prepareAot(factory, input));
                assertEquals(AssetLoadException.Reason.CONTENT, failure.reason());
                assertTrue(failure.getMessage().contains("main/player/animation/main/idle/blend-weight"),
                    failure::getMessage);
                assertTrue(failure.getCause() instanceof SemanticCompilationException);
                assertTrue(failure.getCause().getMessage().contains("loop"), failure.getCause()::getMessage);
            }
            assertTrue(trace.events().stream().noneMatch(event -> event.getLevel() == Level.ERROR));
        }
    }

    @Test
    void janinoDiagnosticUsesProgramOriginsAndKeepsTheSpecificReason() throws Exception {
        var input = input();
        var inventory = ModelProgramInventory.prepare("player", ExpressionSet.MAIN, input.definition(), null,
            input.settings(), MolangEventCatalog.production());
        var builder = CompilationUnit.builder(ExpressionPolicy.COMPILATION,
            dev.semaweave.program.PortableProgramCodecs.v1(), ExpressionIdentityHash.SHA_256);
        inventory.addDecodedTo(TaskContext.NONE, builder);
        var unit = builder.build();
        var origin =
            new GeneratedOrigin("generated.Example", "method", 0, List.of(new dev.semaweave.ProgramId(0)), "r1");
        var diagnostic = new BackendDiagnostic(CompilationDiagnostic.Severity.ERROR, "JANINO_COMPILE",
            "Method exceeds 64 KB", java.util.Optional.empty(), List.of(origin));
        var failure = new BackendException(BackendException.FailureKind.COMPILATION,
            new JaninoJavaCompilerBackend().descriptor(), List.of(diagnostic), 1);
        assertEquals(
            "Janino could not compile Molang for player/animation/main/idle/blend-weight: Method exceeds 64 KB",
            RenderTargetExpressionModuleFactory.backendDetail(unit, failure));
    }

    @Test
    void semanticFailureFallsBackOnlyTheAffectedProgram(@TempDir Path temp) throws Exception {
        var paths = temp.resolve("cache");
        var shared = track(new AtomicSharedCache(paths));
        var input = input("q.anim_time=1");
        var valid = animation("valid", "7");
        var file = input.definition().animationFiles().get("main").toBuilder().addAnimations(valid).build();
        var definition = input.definition().toBuilder().putAnimationFiles("main", file).build();
        var module = factory(track(artifactStore(paths, shared)), new ExpressionEngineMetrics()).create(() -> false,
            input.model(), "player", "main", input.profile(), false, definition, null, input.settings(),
            input.configBytes());
        var failedLocation = new ModelProgramInventory.SemanticLocation("player", "animation/main/idle/blend-weight",
            ProgramRole.ANIMATION_SAMPLE, "");
        var validLocation = new ModelProgramInventory.SemanticLocation("player", "animation/main/valid/blend-weight",
            ProgramRole.ANIMATION_SAMPLE, "");
        var runtime = new EntityExpressionRuntime();
        TestExpressionModules.replace(runtime, module, Map.of());

        try {
            var replacement = module.compilationReport().statementWarnings().get(0);
            assertEquals(failedLocation.key(), replacement.programKey());
            var values = runtime.update(inputs(),
                evaluation -> new float[] {evaluation.evaluate(module.requireFloatProgram(failedLocation)),
                    evaluation.evaluate(module.requireFloatProgram(validLocation))});
            assertEquals(0.0f, values[0]);
            assertEquals(7.0f, values[1]);
        } finally {
            runtime.close();
            module.close();
        }

        com.elfmcys.ysm.testutil.DerivedStorageTestScope.drain();
        var warmMetrics = new ExpressionEngineMetrics();
        var warm = factory(track(artifactStore(paths, shared)), warmMetrics).create(() -> false, input.model(),
            "player", "main", input.profile(), false, definition, null, input.settings(), input.configBytes());
        try {
            assertEquals(ExpressionArtifactStore.Source.DISK, warm.source());
            assertEquals(module.compilationReport().statementWarnings(), warm.compilationReport().statementWarnings());
            var replacement = warm.compilationReport().statementWarnings().get(0);
            assertEquals(failedLocation.key(), replacement.programKey());
            assertEquals(0, warmMetrics.snapshot().stageCalls(EngineMetrics.Stage.SEMANTIC_ANALYSIS));
            assertEquals(0, warmMetrics.snapshot().stageCalls(EngineMetrics.Stage.SYNTAX_GENERATION));
            assertEquals(0, warmMetrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION));
        } finally {
            warm.close();
        }
    }

    @Test
    void coldWarmAndTransientLoopsIgnoreFunctionDepthAndKeepTheNextEntry(@TempDir Path paths) throws Exception {
        var input = input("loop(2,1);return 7;");
        var good = animation("good", "loop(1,1);return 7;");
        var file = input.definition().animationFiles().get("main").toBuilder().addAnimations(good).build();
        var definition = input.definition().toBuilder().putAnimationFiles("main", file).build();
        var host = ExpressionHost.create(HostAvailability.none(),
            ExpressionPolicy.create(new dev.semaweave.ExecutionLimits(2)));
        var store = track(artifactStore(paths, track(new AtomicSharedCache(paths))));
        var badLocation = new ModelProgramInventory.SemanticLocation("player", "animation/main/idle/blend-weight",
            ProgramRole.ANIMATION_SAMPLE, "");
        var goodLocation = new ModelProgramInventory.SemanticLocation("player", "animation/main/good/blend-weight",
            ProgramRole.ANIMATION_SAMPLE, "");
        for (int pass = 0; pass < 2; pass++) {
            var metrics = new ExpressionEngineMetrics();
            var currentStore = pass == 0 ? store : track(artifactStore(paths, track(new AtomicSharedCache(paths))));
            try (
                var module = pipelineFactory(currentStore, host, metrics).create(() -> false, input.model(), "player",
                    "main", input.profile(), false, definition, null, input.settings(), input.configBytes());
                var runtime = new EntityExpressionRuntime()) {
                TestExpressionModules.replace(runtime, module, Map.of());
                runtime.observe(inputs(), evaluation -> {
                    assertEquals(7f, evaluation.evaluate(module.requireFloatProgram(badLocation)));
                    assertTrue(evaluation.failure().isEmpty());
                    assertEquals(7f, evaluation.evaluate(module.requireFloatProgram(goodLocation)));
                    return null;
                });
                float next = runtime.observe(inputs(),
                    evaluation -> evaluation.evaluate(module.requireFloatProgram(goodLocation)));
                assertEquals(7f, next);
                try (var transientProgram = runtime.compileTransient(runtime.generation(), "loop(2,1);return 7;",
                    TransientExpressionSession.Privilege.LOCAL_WATCH, TransientExpressionSession.Purpose.WATCH,
                    "test/independent-loop", () -> false)) {
                    assertEquals(7f, runtime.executeTransient(inputs(), transientProgram));
                }
                if (pass == 1) {
                    assertEquals(ExpressionArtifactStore.Source.DISK, module.source());
                    assertEquals(0, metrics.snapshot().stageCalls(EngineMetrics.Stage.SEMANTIC_ANALYSIS));
                }
            }
            currentStore.awaitPersistence();
        }
    }

    private final Map<ExpressionArtifactStore, AnimationInputStore> animationInputs = new java.util.IdentityHashMap<>();

    private ExpressionArtifactStore artifactStore(Path root, AtomicSharedCache cache) {
        return rememberInputs(new ExpressionArtifactStore(root, cache), root, cache);
    }

    private ExpressionArtifactStore artifactStore(Path root, AtomicSharedCache cache, int maximumEntries) {
        return rememberInputs(new ExpressionArtifactStore(root, cache, maximumEntries), root, cache);
    }

    private ExpressionArtifactStore artifactStore(Path root, AtomicSharedCache cache,
        ExpressionArtifactStore.ArtifactMaterializer materializer, int maximumEntries) {
        return rememberInputs(new ExpressionArtifactStore(root, cache, materializer, maximumEntries), root, cache);
    }

    private ExpressionArtifactStore rememberInputs(ExpressionArtifactStore artifacts, Path root,
        AtomicSharedCache cache) {
        animationInputs.put(artifacts, new AnimationInputStore(root, cache));
        return artifacts;
    }

    private RenderTargetExpressionModuleFactory pipelineFactory(ExpressionArtifactStore store, ExpressionHost host,
        ExpressionEngineMetrics metrics) {
        return new RenderTargetExpressionModuleFactory(store, animationInputs.get(store), host, metrics);
    }

    private RenderTargetExpressionModuleFactory pipelineFactory(ExpressionArtifactStore store, ExpressionHost host,
        MolangEventCatalog events, HostLinkage linkage, ExpressionEngineMetrics metrics) {
        return new RenderTargetExpressionModuleFactory(store, animationInputs.get(store), host, events, linkage,
            metrics);
    }

    private RenderTargetExpressionModuleFactory factory(ExpressionArtifactStore store,
        ExpressionEngineMetrics metrics) {
        return pipelineFactory(store, ExpressionHost.create(HostAvailability.all()), metrics);
    }

    private static EntityExpressionRuntime.InvocationInputs inputs() {
        return new EntityExpressionRuntime.InvocationInputs(EMPTY_INPUTS);
    }

    private static ExpressionArtifactLookup lookup(Input input, ExpressionHost host, MolangEventCatalog eventCatalog,
        HostLinkage productionLinkage, BackendDescriptor backend) {
        return ExpressionArtifactLookup.create(input.model().containerId(), "player", ExpressionSet.MAIN, null,
            host.expressionBinding(), input.configBytes(), host, eventCatalog, productionLinkage,
            CompilerOptions.DEFAULT, backend);
    }

    private static Input input() throws Exception {
        return input("1.25");
    }

    private static Input input(String source) throws Exception {
        var definition = ModelDataProto.newBuilder()
            .putAnimationFiles("main", AnimationFileProto.newBuilder().addAnimations(animation("idle", source)).build())
            .build();
        var settings = SettingsProto.newBuilder().setDefaultTexture("").setPreviewAnimation("")
            .setDisablePreviewRotation(false).build();
        return new Input(new ModelFileIdentity(hash(1), Hash256.parse(hash(2).toString().substring(5))),
            new BakeProfile("test-profile"), definition, settings, ProtoUtil.serializeToArray(settings));
    }

    private static AnimationProto animation(String name, String source) throws Exception {
        var program = EncodedProgramMapper.toProto(new MolangFrontend().compile(source,
            MolangFrontend.SourceMode.EXPRESSION, new MolangFrontend.SourceLocation("test/blend-weight")).program());
        return AnimationProto.newBuilder().setName(name).setLength(0)
            .setLoop(com.elfmcys.ysm.proto.mixel.asset.model.data.LoopType.PLAY_ONCE)
            .setBlendWeight(ExpressionValueProto.newBuilder().setProgram(program).build()).build();
    }

    private static UserFunctionProto eventFunction(String name, String source) throws Exception {
        var encoded = EncodedProgramMapper.toProto(new MolangFrontend()
            .compile(source, MolangFrontend.SourceMode.EXPRESSION, new MolangFrontend.SourceLocation("test/" + name))
            .program());
        return UserFunctionProto.newBuilder().setName(name).setBody(encoded).build();
    }

    private static ModelId hash(int marker) {
        var bytes = new byte[Hash256.SIZE];
        Arrays.fill(bytes, (byte)marker);
        return ModelId.fromHash(new Hash256(bytes));
    }

    private record Input(ModelFileIdentity model, BakeProfile profile, ModelDataProto definition,
        SettingsProto settings, byte[] configBytes) {
    }
}
