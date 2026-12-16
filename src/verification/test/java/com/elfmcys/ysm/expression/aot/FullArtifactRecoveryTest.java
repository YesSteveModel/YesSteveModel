package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.HostAvailability;
import com.elfmcys.ysm.expression.host.HostLinkage;
import com.elfmcys.ysm.expression.host.MolangContext;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.expression.inventory.MolangEventCatalog;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.render.AnimationInputStore;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import dev.semaweave.compilation.CompilerOptions;
import dev.semaweave.compilation.EngineMetrics;
import dev.semaweave.compilation.ModuleLinkageException;
import dev.semaweave.compilation.ModuleLoader;
import dev.semaweave.compilation.ModuleLoaders;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static com.elfmcys.ysm.testutil.DerivedStorageTestScope.track;
import static org.junit.jupiter.api.Assertions.*;

class FullArtifactRecoveryTest {
    private static final byte[] CONFIG = {};
    private static final ModelDataProto DEFINITION = ModelDataProto.newBuilder().build();
    private static final Hash256 CONTAINER = new Hash256(new byte[Hash256.SIZE]);

    @Test
    void failedColdLoadOrDictionaryNeverReachesEitherCache(@TempDir Path root) throws Exception {
        for (var dictionary : List.of(false, true)) {
            var f = new Fixture(root.resolve(Boolean.toString(dictionary)));
            var identity = f.seed();
            var attempts = new AtomicInteger();
            var loader = f.factory((task, artifact, expected, registry, parent, hash) -> {
                attempts.incrementAndGet();
                if (!dictionary)
                    throw corrupt();
                return f.standard.load(task, artifact, expected, registry, parent, hash);
            });
            var roaming = new RenderTargetExpressionModuleFactory.MainRoaming(List.of(), List.of("unknown"));
            var failure = assertThrows(AssetLoadException.class,
                () -> loader.createStore(() -> false, CONTAINER, "player", ExpressionSet.MAIN,
                    f.host.expressionBinding(), DEFINITION, null, null, CONFIG, ModelResourcePurpose.FULL,
                    CompilerOptions.DEFAULT, roaming, null));
            assertEquals(AssetLoadException.Reason.ACCESS, failure.reason());
            assertEquals(2, attempts.get(), "one disk generation and one private rebuild");
            assertEquals(2, f.compilations(), "initial seed and one rebuild");
            f.store.awaitPersistence();
            assertNull(f.store.find(identity.lookup()));
            f.store.clearMemory();
            assertNull(f.store.find(identity.lookup()));
            assertEquals(0, f.metrics.snapshot().active(EngineMetrics.Owner.RESOURCES));
        }
    }

    @Test
    void cancellationAtLoadDoesNotPublishOrInvalidateTheArtifact(@TempDir Path root) throws Exception {
        for (var source : List.of(ExpressionArtifactStore.Source.COLD, ExpressionArtifactStore.Source.DISK,
            ExpressionArtifactStore.Source.MEMORY)) {
            var f = new Fixture(root.resolve(source.name()));
            var standard = f.factory(f.standard);
            if (source != ExpressionArtifactStore.Source.COLD)
                f.seed();
            if (source == ExpressionArtifactStore.Source.MEMORY) {
                try (var warm = f.prepare(standard)) {
                    assertEquals(ExpressionArtifactStore.Source.DISK, warm.source());
                }
            }
            var before = f.metrics.snapshot();
            var cancelled = new AtomicBoolean();
            var interrupted = f.factory((task, artifact, expected, registry, parent, hash) -> {
                cancelled.set(true);
                return f.standard.load(task, artifact, expected, registry, parent, hash);
            });
            assertThrows(CancellationException.class, () -> f.prepare(interrupted, cancelled::get));
            var after = f.metrics.snapshot();
            assertEquals(before.stageCalls(EngineMetrics.Stage.MODULE_LOAD),
                after.stageCalls(EngineMetrics.Stage.MODULE_LOAD));
            assertArrayEquals(before.activeOwners(), after.activeOwners());
            try (var retry = f.prepare(standard)) {
                assertEquals(source, retry.source());
            }
        }
    }

    @Test
    void hostFailureCancellationAndFatalErrorsKeepTheOriginalIndex(@TempDir Path root) throws Exception {
        var f = new Fixture(root);
        var identity = f.seed();
        var original = f.store.path(identity);
        var dependency = new ModuleLinkageException(ModuleLinkageException.Reason.HOST_LINKAGE, "missing host");
        var cancelled = new CancellationException("interrupted");
        var fatal = new InternalError("injected");
        var dependencyFailure = assertThrows(AssetLoadException.class, () -> f.prepare(f.factory((t, a, e, r, p, h) -> {
            throw dependency;
        })));
        assertSame(dependency, dependencyFailure.getCause());
        assertSame(cancelled,
            assertThrows(CancellationException.class, () -> f.prepare(f.factory((t, a, e, r, p, h) -> {
                throw cancelled;
            }))));
        assertSame(fatal, assertThrows(InternalError.class, () -> f.prepare(f.factory((t, a, e, r, p, h) -> {
            throw fatal;
        }))));
        assertEquals(original, f.store.path(identity));
        try (var warm = f.prepare(f.factory(f.standard))) {
            assertEquals(ExpressionArtifactStore.Source.DISK, warm.source());
        }
        assertEquals(1, f.compilations());
    }

    @Test
    void unreadableIndexedFileDoesNotRetireTheQualification(@TempDir Path root) throws Exception {
        var f = new Fixture(root);
        var identity = f.seed();
        var original = f.store.path(identity);
        var backup = original.resolveSibling(original.getFileName() + ".saved");
        Files.move(original, backup);
        Files.createDirectory(original);
        try {
            var failure = assertThrows(AssetLoadException.class, () -> f.prepare(f.factory(f.standard)));
            assertEquals(AssetLoadException.Reason.ACCESS, failure.reason());
            assertEquals(original, f.store.path(identity));
        } finally {
            Files.delete(original);
            Files.move(backup, original);
        }
        try (var warm = f.prepare(f.factory(f.standard))) {
            assertEquals(ExpressionArtifactStore.Source.DISK, warm.source());
        }
        assertEquals(1, f.compilations());
    }

    @Test
    void lateFailureConsumesTheReplacementFromMemoryAndLeavesItOnDisk(@TempDir Path root) throws Exception {
        var f = new Fixture(root);
        var identity = f.seed();
        var original = f.store.path(identity);
        try (var promoted = f.prepare(f.factory(f.standard))) {
            assertEquals(ExpressionArtifactStore.Source.DISK, promoted.source());
        }
        var captured = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var oldLoads = new AtomicInteger();
        var late = f.factory((task, artifact, expected, registry, parent, hash) -> {
            if (oldLoads.getAndIncrement() == 0) {
                captured.countDown();
                try {
                    assertTrue(release.await(30, TimeUnit.SECONDS));
                } catch (InterruptedException failure) {
                    throw new AssertionError(failure);
                }
                throw corrupt();
            }
            return f.standard.load(task, artifact, expected, registry, parent, hash);
        });
        var executor = Executors.newSingleThreadExecutor();
        try {
            var lateSource = executor.submit(() -> {
                try (var module = f.prepare(late)) {
                    return module.source();
                }
            });
            assertTrue(captured.await(30, TimeUnit.SECONDS));
            var otherLoads = new AtomicInteger();
            var replace = f.factory((task, artifact, expected, registry, parent, hash) -> {
                if (otherLoads.getAndIncrement() == 0)
                    throw corrupt();
                return f.standard.load(task, artifact, expected, registry, parent, hash);
            });
            try (var replacement = f.prepare(replace)) {
                assertEquals(ExpressionArtifactStore.Source.COLD, replacement.source());
            }
            f.store.awaitPersistence();
            var replacementPath = f.store.path(identity);
            assertNotEquals(original, replacementPath);
            release.countDown();
            assertEquals(ExpressionArtifactStore.Source.MEMORY, lateSource.get(30, TimeUnit.SECONDS));
            assertEquals(replacementPath, f.store.path(identity));
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
        f.store.clearMemory();
        try (var disk = f.prepare(f.factory(f.standard))) {
            assertEquals(ExpressionArtifactStore.Source.DISK, disk.source());
        }
        assertEquals(2, f.compilations());
    }

    private static ModuleLinkageException corrupt() {
        return new ModuleLinkageException(ModuleLinkageException.Reason.GENERATED_CLASS, "injected generated class",
            new ClassFormatError("injected"));
    }

    private static final class Fixture {
        final ExpressionHost host = ExpressionHost.create(HostAvailability.none());
        final ExpressionEngineMetrics metrics = new ExpressionEngineMetrics();
        final ModuleLoader<MolangContext> standard = ModuleLoaders.standard(metrics);
        final ExpressionArtifactStore store;
        final AnimationInputStore animations;

        Fixture(Path root) {
            var cache = track(new AtomicSharedCache(root));
            store = track(new ExpressionArtifactStore(root, cache));
            animations = new AnimationInputStore(root, cache);
        }

        RenderTargetExpressionModuleFactory factory(ModuleLoader<MolangContext> loader) {
            return new RenderTargetExpressionModuleFactory(store, animations, host, MolangEventCatalog.production(),
                HostLinkage.production(host), metrics, loader);
        }

        RenderTargetExpressionModule prepare(RenderTargetExpressionModuleFactory factory) throws IOException {
            return prepare(factory, () -> false);
        }

        RenderTargetExpressionModule prepare(RenderTargetExpressionModuleFactory factory, BooleanSupplier cancelled)
            throws IOException {
            return factory.createSet(cancelled, CONTAINER, "player", ExpressionSet.MAIN, host.expressionBinding(),
                DEFINITION, null, null, CONFIG, ModelResourcePurpose.FULL, CompilerOptions.DEFAULT,
                new RenderTargetExpressionModuleFactory.MainRoaming(List.of(), List.of()), null, "test/model");
        }

        ExpressionArtifactIdentity seed() throws Exception {
            try (var initial = prepare(factory(standard))) {
                assertEquals(ExpressionArtifactStore.Source.COLD, initial.source());
                store.awaitPersistence();
                store.clearMemory();
                return initial.identity();
            }
        }

        long compilations() {
            return metrics.snapshot().stageCalls(EngineMetrics.Stage.BACKEND_COMPILATION);
        }
    }
}
