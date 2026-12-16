package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.elfmcys.ysm.testutil.DerivedStorageTestScope.track;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnimationInputStoreTest {
    private static final Hash256 CONTAINER = hash(1);

    @Test
    void coldMemoryAndDiskInputsRemainUsableAfterCacheReferencesAreCleared(@TempDir Path root) throws Exception {
        var shared = track(new AtomicSharedCache(root));
        var store = new AnimationInputStore(root, shared, 1);
        var request = request(CONTAINER, definition());

        try (var trace = new TraceTestScope(); var ignored = StorageTrace.use(trace.client().context())) {
            trace.client().set(TraceCategory.RESOURCE, true);
            acquireAcrossCacheLayers(shared, store, request);
            trace.flush();

            var identity = request.identity().key();
            var events = trace.events().stream().filter(event -> event.getLevel() == Level.INFO)
                .map(event -> event.getMessage().getFormattedMessage()).toList();
            assertEquals(1,
                events.stream()
                    .filter(line -> line.contains("animation_set_prepare resource=" + identity + " result=success"))
                    .count());
            assertEquals(1,
                events.stream()
                    .filter(line -> line.contains("animation_set_write resource=" + identity + " result=committed"))
                    .count());
            assertEquals(1,
                events.stream()
                    .filter(line -> line.contains("animation_set_reuse resource=" + identity + " result=resident"))
                    .count());
            assertEquals(1, events.stream()
                .filter(line -> line.contains("animation_set_load resource=" + identity + " result=success")).count());
            assertEquals(2, trace.count(Level.INFO, "anim-input-evict"));
        }
    }

    private static void acquireAcrossCacheLayers(AtomicSharedCache shared, AnimationInputStore store,
        AnimationInputStore.Request request) throws Exception {
        var cold = store.acquire(request);
        assertEquals(AnimationInputStore.Source.COLD, cold.source());
        var sample =
            request.definition().animationFiles().get("main").animations().get(0).blendWeight().orElseThrow().program();
        assertEquals(sample, cold.animations().source().load("main", "idle").blendWeight().orElseThrow().program());

        var memory = store.acquire(request);
        assertEquals(AnimationInputStore.Source.MEMORY, memory.source());
        assertSame(cold.animations(), memory.animations());
        store.awaitPersistence();
        assertEquals(1, shared.derivedWork().snapshot().succeeded());
        assertTrue(Files.isRegularFile(store.path(cold.identity())));
        assertTrue(shared.bakeIndex().find(AnimationInputStore.indexKey(cold.identity())).isPresent());

        store.clearMemory();
        var disk = store.acquire(request);
        assertNotNull(disk);
        assertEquals(AnimationInputStore.Source.DISK, disk.source());
        assertEquals(cold.identity(), disk.identity());
        assertNotSame(cold.animations(), disk.animations());
        store.clearMemory();
        try (var phase = disk.animations().source().openReadPhase()) {
            assertEquals("idle", phase.load("main", "idle").name());
            assertEquals(sample, phase.load("main", "idle").blendWeight().orElseThrow().program());
        }
        assertEquals("idle", cold.animations().source().load("main", "idle").name());
    }

    @Test
    void containerTargetAndSetIdentifyAnAnimationInputWithinItsActualRegion(@TempDir Path root) throws Exception {
        var model = definition();
        var localRoot = root.resolve("local");
        var remoteRoot = root.resolve("remote");
        var local = new AnimationInputStore(localRoot, track(new AtomicSharedCache(localRoot)));
        var remote = new AnimationInputStore(remoteRoot, track(new AtomicSharedCache(remoteRoot)));
        var request = request(CONTAINER, model);
        assertNotEquals(request.identity(), request(hash(2), model).identity());
        assertNotEquals(request.identity(),
            AnimationInputStore.prepare(CONTAINER, "other", ExpressionSet.MAIN, model).identity());
        assertNotEquals(request.identity(),
            AnimationInputStore.prepare(CONTAINER, "player", ExpressionSet.FP_ARM, model).identity());
        assertEquals(AnimationInputStore.Source.COLD, local.acquire(request).source());
        local.awaitPersistence();
        assertThrows(java.nio.file.NoSuchFileException.class, () -> remote.path(request.identity()));
        assertEquals(AnimationInputStore.Source.COLD, remote.acquire(request).source());
        remote.awaitPersistence();
        assertTrue(local.path(request.identity()).startsWith(localRoot));
        assertTrue(remote.path(request.identity()).startsWith(remoteRoot));
        local.clearMemory();
        remote.clearMemory();
        assertEquals(AnimationInputStore.Source.DISK, local.acquire(request).source());
        assertEquals(AnimationInputStore.Source.DISK, remote.acquire(request).source());
    }

    @Test
    void simultaneousColdRequestsKeepIndependentInputsWhenOneRequesterCancels(@TempDir Path root) throws Exception {
        var enteredWork = new CountDownLatch(1);
        var releaseWork = new CountDownLatch(1);
        var shared = track(new AtomicSharedCache(root));
        assertNotNull(shared.derivedWork().submit(gate -> {
            enteredWork.countDown();
            await(releaseWork);
            gate.commit(() -> {
            });
        }));
        assertTrue(enteredWork.await(10, TimeUnit.SECONDS));
        var firstStore = new AnimationInputStore(root, shared);
        var secondStore = new AnimationInputStore(root, shared);
        var request = request(CONTAINER, definition());
        var cancelled = new AtomicBoolean();
        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> {
                await(start);
                return firstStore.acquire(request, cancelled::get);
            });
            var second = workers.submit(() -> {
                await(start);
                return secondStore.acquire(request);
            });
            start.countDown();
            var firstResult = first.get(10, TimeUnit.SECONDS);
            var secondResult = second.get(10, TimeUnit.SECONDS);
            assertEquals(AnimationInputStore.Source.COLD, firstResult.source());
            assertEquals(AnimationInputStore.Source.COLD, secondResult.source());
            assertEquals(firstResult.identity(), secondResult.identity());
            assertNotSame(firstResult.animations(), secondResult.animations());

            cancelled.set(true);
            firstStore.clearMemory();
            assertThrows(CancellationException.class, () -> firstStore.acquire(request, cancelled::get));
            assertEquals("idle", firstResult.animations().source().load("main", "idle").name());
            assertEquals("idle", secondResult.animations().source().load("main", "idle").name());
            releaseWork.countDown();
            shared.derivedWork().awaitIdle();
            assertEquals(3, shared.derivedWork().snapshot().succeeded());
            assertEquals(0, shared.derivedWork().snapshot().failed());
            secondStore.clearMemory();
            var persisted = secondStore.acquire(request);
            assertEquals(AnimationInputStore.Source.DISK, persisted.source());
            assertEquals("idle", persisted.animations().source().load("main", "idle").name());
        } finally {
            start.countDown();
            releaseWork.countDown();
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyRecoverableCacheFailureReportsTheCurrentModelPath(boolean enabled, @TempDir Path root) throws Exception {
        var store = new AnimationInputStore(root, track(new AtomicSharedCache(root)));
        var request = request(CONTAINER, definition());
        var cold = store.acquire(request, () -> false, "old/fox.ysm");
        store.awaitPersistence();
        store.clearMemory();
        Files.write(store.path(cold.identity()), new byte[3]);

        try (var trace = new TraceTestScope(); var ignored = StorageTrace.use(trace.client().context())) {
            trace.client().set(TraceCategory.RESOURCE, enabled);
            var rebuilt = store.acquire(request, () -> false, "new/fox.ysm");
            assertEquals(AnimationInputStore.Source.COLD, rebuilt.source());
            assertEquals(cold.identity(), rebuilt.identity());
            store.awaitPersistence();

            var invalid =
                ModelDataProto.newBuilder()
                    .putAnimationFiles("main",
                        AnimationFileProto.newBuilder()
                            .addAnimations(AnimationProto.newBuilder().setName("").setLength(1).build()).build())
                    .build();
            var failure = assertThrows(IOException.class,
                () -> store.acquire(request(hash(2), invalid), () -> false, "invalid/model.ysm"));
            assertTrue(failure.getMessage().contains("Empty animation name"));
            var errors = trace.events().stream().filter(event -> event.getLevel() == Level.ERROR)
                .map(event -> event.getMessage().getFormattedMessage()).toList();
            assertEquals(enabled ? 1 : 0, errors.size(), errors::toString);
            if (enabled)
                assertTrue(errors.get(0).contains("Rebuilding cached animations for new/fox.ysm (player/main)"),
                    errors::toString);
        }
    }

    @Test
    void failedPersistencePreservesMemoryAndDoesNotPreventAnotherInputProducer(@TempDir Path root) throws Exception {
        var moves = new AtomicInteger();
        var failingCache = track(new AtomicSharedCache(root, replacement -> {
            moves.incrementAndGet();
            throw new IOException("Rejected animation input publication");
        }));
        var failingStore = new AnimationInputStore(root, failingCache);
        var request = request(CONTAINER, definition());
        var original = failingStore.acquire(request);
        failingStore.awaitPersistence();
        assertEquals(1, moves.get());
        assertEquals(1, failingCache.derivedWork().snapshot().failed());
        assertEquals(0, failingCache.derivedWork().snapshot().jobs());
        assertEquals(0, failingCache.derivedWork().snapshot().succeeded());
        assertThrows(java.nio.file.NoSuchFileException.class, () -> failingStore.path(original.identity()));
        assertSame(original.animations(), failingStore.acquire(request).animations());
        assertEquals("idle", original.animations().source().load("main", "idle").name());

        var otherCache = track(new AtomicSharedCache(root));
        var otherStore = new AnimationInputStore(root, otherCache);
        var rebuilt = otherStore.acquire(request);
        assertEquals(AnimationInputStore.Source.COLD, rebuilt.source());
        otherStore.awaitPersistence();
        assertEquals(1, otherCache.derivedWork().snapshot().succeeded());
        failingStore.clearMemory();
        var restored = failingStore.acquire(request);
        assertEquals(AnimationInputStore.Source.DISK, restored.source());
        assertEquals(original.identity(), restored.identity());
        assertEquals("idle", restored.animations().source().load("main", "idle").name());
        assertEquals("idle", original.animations().source().load("main", "idle").name());
    }

    private static AnimationInputStore.Request request(Hash256 container, ModelDataProto definition) {
        return AnimationInputStore.prepare(container, "player", ExpressionSet.MAIN, definition);
    }

    private static ModelDataProto definition() throws Exception {
        return ModelDataProto.newBuilder()
            .putAnimationFiles("main",
                AnimationFileProto.newBuilder().addAnimations(AnimationProto.newBuilder().setName("idle").setLength(20)
                    .setBlendWeight(
                        ExpressionValueProto.newBuilder().setProgram(program("query.anim_time + 1")).build())
                    .build()).build())
            .build();
    }

    private static ProgramProto program(String source) throws Exception {
        return EncodedProgramMapper.toProto(new MolangFrontend().compile(source, MolangFrontend.SourceMode.EXPRESSION,
            new MolangFrontend.SourceLocation("animation-input-store-test")).program());
    }

    private static Hash256 hash(int value) {
        var bytes = new byte[Hash256.SIZE];
        java.util.Arrays.fill(bytes, (byte)value);
        return new Hash256(bytes);
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            if (!latch.await(10, TimeUnit.SECONDS))
                throw new IOException("Timed out waiting for test release");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        }
    }

}
