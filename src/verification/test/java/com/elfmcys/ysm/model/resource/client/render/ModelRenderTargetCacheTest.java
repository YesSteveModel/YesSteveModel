package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.model.resource.client.ModelTextureLimit;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.storage.CacheRegion;
import com.elfmcys.ysm.model.storage.ContentStorageBinding;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.format.schema.file.ChunkDataSource;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.HostAvailability;
import com.elfmcys.ysm.format.schema.file.PBRImageSources;
import com.elfmcys.ysm.format.schema.model.ModelFileView;
import com.elfmcys.ysm.format.schema.model.views.ModelInfoView;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelRepresentation;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.BakeProfile;
import com.elfmcys.ysm.model.resource.client.CommonAsset;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailures;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.RenderTargetResources;
import com.elfmcys.ysm.model.resource.client.ResourceFailure;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.model.resource.client.TargetSoundResources;
import com.elfmcys.ysm.model.resource.client.work.ClientResourceScheduler;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import com.elfmcys.ysm.natives.image.ImageSource;
import com.elfmcys.ysm.util.UnsafeUtil;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap;
import java.io.IOException;
import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.ResourceLocation;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelRenderTargetCacheTest {
    private final ClientResourceScheduler scheduler = new ClientResourceScheduler(2);

    @AfterEach
    void stopScheduler() throws InterruptedException {
        scheduler.shutdown();
        scheduler.awaitTermination();
    }

    private static final BakeProfile PROFILE = new BakeProfile("test");
    private static final Object OWNER = new Object();
    private static final AtomicInteger NEXT_CONTAINER_ID = new AtomicInteger(100);

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void framePinsRetainOnlyTheOriginalReadyWithoutAnotherDelivery(boolean resident) throws Exception {
        var content = content(hash(18));
        var original = request(content.modelId());
        var request = resident ? new ResourceRequest(PublishedModelId.INTRINSIC_DEFAULT, "player", "default", PROFILE,
            original.expressionBinding(), ModelResourcePurpose.FULL) : original;
        var key = new RenderTargetKey("player", "default", PROFILE, request.expressionBinding(), request.purpose(),
            request.modelId().role());
        var pending = new CompletableFuture<ModelRenderTargetLoader.LoadResult>();
        var lookups = new AtomicInteger();
        ModelRenderTargetCache.CurrentLookup lookup = (identity, target, use) -> lookups.incrementAndGet() > 0;
        try (var cache = new ModelRenderTargetCache(scheduler, ModelRenderTarget::close, failure -> {
            throw new AssertionError(failure);
        }, HostTexturePublisher.production(), () -> 4, () -> 0); var actual = target(); var other = target()) {
            var originalLease = cache.getOrStart(request, content, key,
                FlightTestLoads.pending((cancelled, dispatch) -> pending), lookup, OWNER, WorkPriority.LOCAL_PLAYER);
            assertNull(originalLease.retainForFrame(actual));
            pending.complete(readyResult(actual));
            cache.tick();
            var second = cache.findReady(request, content, key, lookup).orElseThrow();
            var before = lookups.get();
            assertNull(originalLease.retainForFrame(other));
            var firstPin = originalLease.retainForFrame(actual);
            var secondPin = second.retainForFrame(actual);
            assertEquals(before, lookups.get());
            originalLease.close();
            second.close();
            assertNull(originalLease.retainForFrame(actual));
            assertTrue(cache.hasReady(request, content, key, lookup));
            firstPin.close();
            firstPin.close();
            assertTrue(cache.hasReady(request, content, key, lookup));
            secondPin.close();
            assertFalse(cache.hasReady(request, content, key, lookup));
        }
    }

    @Test
    void readyTargetReportsTheBorrowerAndKeepsCountingWhenSamplesFill() throws Exception {
        var content = content(hash(17));
        var request = request(content.modelId());
        var key = key();
        var actual = target();
        var pending = new CompletableFuture<ModelRenderTargetLoader.LoadResult>();
        var starts = new AtomicInteger();
        try (var logs = new TraceTestScope(); var cache = new ModelRenderTargetCache(scheduler)) {
            var client = logs.client();
            var server = logs.startServer();
            client.set(TraceCategory.RESOURCE, true);
            server.set(TraceCategory.RESOURCE, true);
            ModelRenderTargetCache.Loader loader = FlightTestLoads.pending((cancelled, dispatch) -> {
                starts.incrementAndGet();
                return pending;
            });
            ResourceLease first;
            try (var owner = StorageTrace.use(client.context())) {
                first = cache.getOrStart(request, content, key, loader, current(), OWNER, WorkPriority.BACKGROUND);
            }
            try (first; var borrower = StorageTrace.use(server.context()); var joined =
                cache.getOrStart(request, content, key, loader, current(), OWNER, WorkPriority.BACKGROUND)) {
                assertInstanceOf(AcquireResult.Pending.class, joined.poll());
                pending.complete(readyResult(actual));
                cache.tick();
                assertSame(actual, assertInstanceOf(AcquireResult.Ready.class, joined.poll()).target());
                assertEquals(1, starts.get());
                for (int index = 0; index < 24; index++)
                    try (var hit = cache.findReady(request, content, key, current()).orElseThrow()) {
                        assertSame(actual, assertInstanceOf(AcquireResult.Ready.class, hit.poll()).target());
                    }
            }
            logs.flush();
            assertEquals(24, logs.count(Level.INFO, "target-reuse"));
            assertEquals(1, logs.count(Level.INFO, "flight-reuse"));
            var expected = content.representation().containerId() + "/" + key.targetId();
            var records = logs.events().stream().map(event -> event.getMessage().getFormattedMessage()).toList();
            assertTrue(
                records.stream().anyMatch(record -> record.contains("origin=client target_load resource=" + expected)));
            for (var action : List.of("flight-reuse", "target-reuse"))
                assertTrue(records.stream().anyMatch(record -> record.contains("origin=server ")
                    && record.contains("sample-" + action) && record.contains(expected)));
            assertTrue(records.stream().anyMatch(record -> record.contains("samples-omitted=")));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void closingLeaseAroundCacheShutdownDropsItsTargetWithoutAnotherTick(boolean releaseFirst) throws Exception {
        var id = hash(14);
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            var target = target();
            var lease = cache.getOrStart(request(id), content(id), key(),
                FlightTestLoads.pending((cancelled, dispatch) -> ready(target)), current(), OWNER,
                WorkPriority.BACKGROUND);
            cache.tick();
            assertInstanceOf(AcquireResult.Ready.class, lease.poll());
            if (releaseFirst)
                lease.close();
            cache.close();
            lease.close();
            assertInstanceOf(AcquireResult.Ended.class, lease.poll());
            var stateField = lease.getClass().getDeclaredField("state");
            stateField.setAccessible(true);
            var state = stateField.get(lease);
            for (var name : List.of("cache", "flight", "interest", "ready")) {
                var field = state.getClass().getDeclaredField(name);
                field.setAccessible(true);
                assertNull(field.get(state), name);
            }
            var releases = ModelRenderTargetCache.class.getDeclaredField("releases");
            releases.setAccessible(true);
            assertTrue(((java.util.Queue<?>)releases.get(cache)).isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sameContentRolesKeepSeparateFlightsReadyAndReceivingLeases(boolean intrinsicFirst) throws Exception {
        var content = content(hash(13));
        var ordinary = request(content.modelId());
        var intrinsic = new ResourceRequest(PublishedModelId.INTRINSIC_DEFAULT, "player", "default", PROFILE,
            ordinary.expressionBinding(), ModelResourcePurpose.FULL);
        var intrinsicKey = new RenderTargetKey("player", "default", PROFILE, intrinsic.expressionBinding(),
            intrinsic.purpose(), PublishedModelId.Role.INTRINSIC_DEFAULT);
        var first = intrinsicFirst ? intrinsic : ordinary;
        var second = intrinsicFirst ? ordinary : intrinsic;
        var firstKey = intrinsicFirst ? intrinsicKey : key();
        var secondKey = intrinsicFirst ? key() : intrinsicKey;
        var starts = new AtomicInteger();
        var firstTarget = target();
        var secondTarget = target();
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            var a = cache.getOrStart(first, content, firstKey, FlightTestLoads.pending((cancelled, dispatch) -> {
                starts.incrementAndGet();
                return ready(firstTarget);
            }), current(), OWNER, WorkPriority.BACKGROUND);
            var b = cache.getOrStart(second, content, secondKey, FlightTestLoads.pending((cancelled, dispatch) -> {
                starts.incrementAndGet();
                return ready(secondTarget);
            }), current(), OWNER, WorkPriority.BACKGROUND);
            cache.tick();
            assertEquals(2, starts.get());
            assertTrue(hasReady(cache, first, content, firstKey, current()));
            assertTrue(hasReady(cache, second, content, secondKey, current()));
            assertSame(firstTarget, assertInstanceOf(AcquireResult.Ready.class, a.poll()).target());
            assertSame(secondTarget, assertInstanceOf(AcquireResult.Ready.class, b.poll()).target());
            assertFalse(a.isCurrent(second));
            assertFalse(b.isCurrent(first));
            assertThrows(IllegalArgumentException.class,
                () -> cache.findReady(ordinary, content, intrinsicKey, current()));
            a.close();
            cache.tick();
            assertInstanceOf(AcquireResult.Ready.class, b.poll());
            b.close();
        }
    }

    @BeforeAll
    static void establishRenderOwner() {
        ClientConfig.init().setConfig(CommentedConfig.inMemory());
        if (!RenderSystem.isOnRenderThread()) {
            RenderSystem.initRenderThread();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 10, 30, 17})
    void retentionCountsTargetsAndPreservesIndependentActiveAndRequiredLeases(int count) throws Exception {
        var limit = ClientConfig.MODEL_RETENTION_COUNT;
        var original = limit.get();
        limit.set(count);
        var closes = new AtomicInteger();
        try (var cache = new ModelRenderTargetCache(scheduler, ignored -> closes.incrementAndGet(), failure -> {
            throw new AssertionError(failure);
        })) {
            var activeId = hash(90);
            var activeContent = content(activeId);
            var activeTarget = target();
            var active = cache.getOrStart(request(activeId), activeContent, key(),
                FlightTestLoads.pending((ignored, dispatch) -> ready(activeTarget)), current(), OWNER,
                WorkPriority.BACKGROUND);
            cache.tick();
            var shared = cache.findReady(request(activeId), activeContent, key(), current()).orElseThrow();
            var requiredId = hash(91);
            var requiredContent = content(requiredId);
            var requiredTarget = target();
            var required = cache.getOrStartRequiredAsync(request(requiredId), requiredContent, key(),
                FlightTestLoads
                    .pending((ignored, dispatch) -> CompletableFuture.completedFuture(readyResult(requiredTarget))),
                current(), OWNER, Runnable::run);
            var contents = new java.util.ArrayList<ModelContent>();
            for (int index = 0; index <= count; ++index) {
                var id = hash(200 + index);
                var content = content(id);
                contents.add(content);
                var target = target();
                var lease = cache.getOrStart(request(id), content, key(),
                    FlightTestLoads.pending((ignored, dispatch) -> ready(target)), current(), OWNER,
                    WorkPriority.BACKGROUND);
                cache.tick();
                lease.close();
                cache.tick();
            }
            assertTrue(cache.findReady(request(hash(200)), contents.get(0), key(), current()).isEmpty());
            assertTrue(hasReady(cache, request(activeId), activeContent, key(), current()));
            active.close();
            cache.tick();
            assertTrue(hasReady(cache, request(activeId), activeContent, key(), current()));
            assertSame(activeTarget, assertInstanceOf(AcquireResult.Ready.class, shared.poll()).target());
            if (count > 0) {
                var id = hash(200 + count);
                try (var reused = cache.findReady(request(id), contents.get(count), key(), current()).orElseThrow()) {
                    assertInstanceOf(AcquireResult.Ready.class, reused.poll());
                }
                cache.tick();
            }
            limit.set(0);
            cache.tick();
            assertTrue(cache.findReady(request(hash(200 + count)), contents.get(count), key(), current()).isEmpty());
            assertTrue(hasReady(cache, request(activeId), activeContent, key(), current()));
            assertInstanceOf(AcquireResult.Ready.class, required.poll());
            shared.close();
            cache.tick();
            assertTrue(cache.findReady(request(activeId), activeContent, key(), current()).isEmpty());
            assertInstanceOf(AcquireResult.Ready.class, required.poll());
            required.close();
            cache.tick();
            assertTrue(cache.findReady(request(requiredId), requiredContent, key(), current()).isEmpty());
            assertEquals(0, closes.get());
        } finally {
            limit.set(original);
        }
    }

    @Test
    void configuredLimitEvictsOldestUnusedTargetsAndPreservesActiveTargets() throws Exception {
        var limit = ClientConfig.MODEL_RETENTION_COUNT;
        var original = limit.get();
        limit.set(2);
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            var firstContent = content(hash(81));
            var secondContent = content(hash(82));
            var activeContent = content(hash(83));
            var firstTarget = target();
            var secondTarget = target();
            var activeTarget = target();
            var first = cache.getOrStart(request(hash(81)), firstContent, key(),
                FlightTestLoads.pending((ignored, dispatch) -> ready(firstTarget)), current(), OWNER,
                WorkPriority.BACKGROUND);
            var second = cache.getOrStart(request(hash(82)), secondContent, key(),
                FlightTestLoads.pending((ignored, dispatch) -> ready(secondTarget)), current(), OWNER,
                WorkPriority.BACKGROUND);
            var active = cache.getOrStart(request(hash(83)), activeContent, key(),
                FlightTestLoads.pending((ignored, dispatch) -> ready(activeTarget)), current(), OWNER,
                WorkPriority.BACKGROUND);
            cache.tick();
            first.close();
            second.close();
            cache.tick();
            assertTrue(hasReady(cache, request(hash(82)), secondContent, key(), current()));
            assertTrue(hasReady(cache, request(hash(83)), activeContent, key(), current()));
            assertTrue(cache.hasReady(request(hash(81)), firstContent, key(), current()));
            assertFalse(cache.hasReady(request(hash(81)), firstContent, key(), (identity, target, request) -> false));

            limit.set(1);
            cache.tick();
            assertFalse(cache.hasReady(request(hash(81)), firstContent, key(), current()));
            assertTrue(cache.findReady(request(hash(81)), firstContent, key(), current()).isEmpty());
            try (var reused = cache.findReady(request(hash(82)), secondContent, key(), current()).orElseThrow()) {
                assertInstanceOf(AcquireResult.Ready.class, reused.poll());
            }

            limit.set(0);
            cache.tick();
            assertTrue(cache.findReady(request(hash(82)), secondContent, key(), current()).isEmpty());
            assertTrue(hasReady(cache, request(hash(83)), activeContent, key(), current()));
            assertInstanceOf(AcquireResult.Ready.class, active.poll());
            active.close();
            cache.tick();
            assertTrue(cache.findReady(request(hash(83)), activeContent, key(), current()).isEmpty());
        } finally {
            limit.set(original);
        }
    }

    @Test
    void oneFrozenPlanSharesPreparationAcrossConsumers() throws Exception {
        var modelId = hash(70);
        var content = content(modelId);
        var host = ExpressionHost.create(HostAvailability.none());
        var dynamic = host.expressionBinding();
        var exact = host.expressionBinding();
        var dynamicRequest = new ResourceRequest(modelId, "player", "default", PROFILE, dynamic);
        var exactRequest = new ResourceRequest(modelId, "player", "default", PROFILE, exact);
        var dynamicKey = new RenderTargetKey("player", "default", PROFILE, dynamic);
        var exactKey = new RenderTargetKey("player", "default", PROFILE, exact);
        var loads = new AtomicInteger();
        var dynamicTarget = target();
        var exactTarget = target();

        try (var cache = new ModelRenderTargetCache(scheduler)) {
            var dynamicLease =
                cache.getOrStart(dynamicRequest, content, dynamicKey, FlightTestLoads.pending((ignored, dispatch) -> {
                    loads.incrementAndGet();
                    return ready(dynamicTarget);
                }), current(), OWNER, WorkPriority.BACKGROUND);
            var exactLease =
                cache.getOrStart(exactRequest, content, exactKey, FlightTestLoads.pending((ignored, dispatch) -> {
                    loads.incrementAndGet();
                    return ready(exactTarget);
                }), current(), OWNER, WorkPriority.BACKGROUND);
            cache.tick();

            assertEquals(1, loads.get());
            assertTrue(hasReady(cache, exactRequest, content, exactKey, current()));
            assertSame(dynamicTarget, assertInstanceOf(AcquireResult.Ready.class, dynamicLease.poll()).target());
            assertSame(dynamicTarget, assertInstanceOf(AcquireResult.Ready.class, exactLease.poll()).target());
            dynamicLease.close();
            exactLease.close();
        }
    }

    @Test
    void guiAndFullTargetsKeepSeparateFlightsReadyEntriesAndLeaseEligibility() throws Exception {
        var modelId = hash(71);
        var content = content(modelId);
        var binding = ExpressionHost.create(HostAvailability.none()).expressionBinding();
        var full = new ResourceRequest(modelId, "player", "default", PROFILE, binding, ModelResourcePurpose.FULL);
        var gui = new ResourceRequest(modelId, "player", "default", PROFILE, binding, ModelResourcePurpose.GUI);
        var fullKey = new RenderTargetKey("player", "default", PROFILE, binding, ModelResourcePurpose.FULL);
        var guiKey = new RenderTargetKey("player", "default", PROFILE, binding, ModelResourcePurpose.GUI);
        var fullTarget = target();
        var guiTarget = target();
        var loads = new AtomicInteger();
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            var fullLease = cache.getOrStart(full, content, fullKey, FlightTestLoads.pending((ignored, dispatch) -> {
                loads.incrementAndGet();
                return ready(fullTarget);
            }), current(), OWNER, WorkPriority.BACKGROUND);
            var guiLease = cache.getOrStart(gui, content, guiKey, FlightTestLoads.pending((ignored, dispatch) -> {
                loads.incrementAndGet();
                return ready(guiTarget);
            }), current(), OWNER, WorkPriority.BACKGROUND);
            assertEquals(ModelResourcePurpose.FULL, fullLease.purpose());
            assertEquals(ModelResourcePurpose.GUI, guiLease.purpose());
            cache.tick();

            assertEquals(2, loads.get());
            assertTrue(hasReady(cache, full, content, fullKey, current()));
            assertTrue(hasReady(cache, gui, content, guiKey, current()));
            assertSame(fullTarget, assertInstanceOf(AcquireResult.Ready.class, fullLease.poll()).target());
            assertSame(guiTarget, assertInstanceOf(AcquireResult.Ready.class, guiLease.poll()).target());
            assertFalse(fullLease.isCurrent(gui));
            assertFalse(guiLease.isCurrent(full));
            assertEquals(ModelResourcePurpose.FULL, fullLease.purpose());
            assertEquals(ModelResourcePurpose.GUI, guiLease.purpose());
            fullLease.close();
            guiLease.close();
        }
    }

    @Test
    void multiConsumerReadyReuseAndEvictionOnlyDropCacheReachability() throws Exception {
        var hash = hash(1);
        var content = content(hash);
        var pending = new CompletableFuture<ModelRenderTargetLoader.LoadResult>();
        var firstTarget = target();
        var replacementTarget = target();
        var loads = new AtomicInteger();
        var closes = new AtomicInteger();
        try (var cache = new ModelRenderTargetCache(scheduler, ignored -> closes.incrementAndGet(), ignored -> {
        }, ignored -> {
            throw new AssertionError("Testing candidates bypass the host");
        }, () -> 4, () -> 0)) {
            ModelRenderTargetCache.Loader loader = FlightTestLoads.pending((ignored, dispatch) -> {
                loads.incrementAndGet();
                return pending;
            });
            var first =
                cache.getOrStart(request(hash), content, key(), loader, current(), OWNER, WorkPriority.BACKGROUND);
            var second =
                cache.getOrStart(request(hash), content, key(), loader, current(), OWNER, WorkPriority.BACKGROUND);

            assertNotSame(first, second);
            assertEquals(1, loads.get());
            pending.complete(readyResult(firstTarget));
            cache.tick();
            assertSame(firstTarget, assertInstanceOf(AcquireResult.Ready.class, first.poll()).target());
            assertSame(firstTarget, assertInstanceOf(AcquireResult.Ready.class, second.poll()).target());
            assertTrue(hasReady(cache, request(hash), content, key(), current()));

            cache.tick();
            assertTrue(hasReady(cache, request(hash), content, key(), current()));
            first.close();
            second.close();
            cache.tick();
            assertTrue(cache.findReady(request(hash), content, key(), current()).isEmpty());
            assertEquals(0, closes.get());

            var replacement =
                cache.getOrStart(request(hash), content, key(), FlightTestLoads.pending((ignored, dispatch) -> {
                    loads.incrementAndGet();
                    return ready(replacementTarget);
                }), current(), OWNER, WorkPriority.BACKGROUND);
            cache.tick();
            assertEquals(2, loads.get());
            assertSame(replacementTarget, assertInstanceOf(AcquireResult.Ready.class, replacement.poll()).target());
            replacement.close();
        }
        assertEquals(0, closes.get());
    }

    @Test
    void retainedCancellationProbeDoesNotRetainEvictedReadyTarget() throws Exception {
        var probe = new AtomicReference<BooleanSupplier>();
        var collected = new ReferenceQueue<ModelRenderTarget>();
        try (var cache = new ModelRenderTargetCache(scheduler, ignored -> {
            throw new AssertionError("Eviction must not close a shared target");
        }, ignored -> {
            throw new AssertionError("The loader must complete successfully");
        }, ignored -> {
            throw new AssertionError("Testing candidates bypass the host");
        }, () -> 4, () -> 0)) {
            var target = publishAndEvict(cache, probe, collected);
            assertFalse(probe.get().getAsBoolean());
            Reference<? extends ModelRenderTarget> released = null;
            for (var attempt = 0; attempt < 50 && released == null; attempt++) {
                System.gc();
                released = collected.remove(100);
            }
            assertSame(target, released, "A retained read probe must not retain the completed target");
            assertFalse(probe.get().getAsBoolean());
            Reference.reachabilityFence(probe);
        }
    }

    private static WeakReference<ModelRenderTarget> publishAndEvict(ModelRenderTargetCache cache,
        AtomicReference<BooleanSupplier> probe, ReferenceQueue<ModelRenderTarget> collected) throws Exception {
        var target = target();
        var reference = new WeakReference<>(target, collected);
        var hash = hash(84);
        var content = content(hash);
        try (var lease =
            cache.getOrStart(request(hash), content, key(), FlightTestLoads.pending((cancelled, dispatch) -> {
                probe.set(cancelled);
                return ready(target);
            }), current(), OWNER, WorkPriority.BACKGROUND)) {
            cache.tick();
            assertSame(target, assertInstanceOf(AcquireResult.Ready.class, lease.poll()).target());
        }
        cache.tick();
        assertTrue(cache.findReady(request(hash), content, key(), current()).isEmpty());
        assertEquals(0, cache.loadingCount());
        return reference;
    }

    @Test
    void failedFlightLosesEligibilityBeforeSameKeyRetry() throws Exception {
        var hash = hash(2);
        var content = content(hash);
        var loads = new AtomicInteger();
        var loaded = target();
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            var first = cache.getOrStart(request(hash), content, key(), FlightTestLoads.pending((ignored, dispatch) -> {
                loads.incrementAndGet();
                return failed(ResourceFailure.Kind.DETERMINISTIC, new IOException("broken"));
            }), current(), OWNER, WorkPriority.BACKGROUND);
            cache.tick();
            assertEquals(ResourceFailure.Kind.DETERMINISTIC,
                assertInstanceOf(AcquireResult.Failed.class, first.poll()).failure().kind());
            assertEquals(0, cache.loadingCount());

            var retry = cache.getOrStart(request(hash), content, key(), FlightTestLoads.pending((ignored, dispatch) -> {
                loads.incrementAndGet();
                return ready(loaded);
            }), current(), OWNER, WorkPriority.BACKGROUND);
            cache.tick();
            assertEquals(2, loads.get());
            assertSame(loaded, assertInstanceOf(AcquireResult.Ready.class, retry.poll()).target());
        }
    }

    @Test
    void preAdmissionCollapseHasNoTransportEffect() {
        var hash = hash(3);
        var content = content(hash);
        var flight = new AtomicReference<BooleanSupplier>();
        var transportCancels = new AtomicInteger();
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            var lease = cache.getOrStart(request(hash), content, key(), FlightTestLoads.pending((context, dispatch) -> {
                flight.set(context);
                return new CompletableFuture<>();
            }), current(), OWNER, WorkPriority.BACKGROUND);

            lease.cancelPending();
            cache.tick();
            assertTrue(flight.get().getAsBoolean());
            assertEquals(0, transportCancels.get());
            assertEquals(0, cache.loadingCount());
        }
    }

    @Test
    void postAdmissionLastInterestCancelsExactTransferOnce() {
        var hash = hash(4);
        var content = content(hash);
        var pending = new CountingFuture<ModelRenderTargetLoader.LoadResult>();
        var reports = new AtomicInteger();
        try (var cache = new ModelRenderTargetCache(scheduler, ignored -> {
        }, ignored -> reports.incrementAndGet())) {
            ModelRenderTargetCache.Loader loader = FlightTestLoads.pending((context, dispatch) -> {
                return pending;
            });
            var first =
                cache.getOrStart(request(hash), content, key(), loader, current(), OWNER, WorkPriority.BACKGROUND);
            var second =
                cache.getOrStart(request(hash), content, key(), loader, current(), OWNER, WorkPriority.BACKGROUND);

            first.cancelPending();
            cache.tick();
            assertEquals(0, pending.cancelCalls.get());
            assertEquals(1, cache.loadingCount());
            second.cancelPending();
            second.cancelPending();
            cache.tick();
            assertEquals(1, pending.cancelCalls.get());
            assertEquals(0, cache.loadingCount());
            assertEquals(0, reports.get());
        }
    }

    @Test
    void exceptionalLoaderCompletionReportsContractViolationExactlyOnce() {
        var hash = hash(13);
        var content = content(hash);
        var pending = new CompletableFuture<ModelRenderTargetLoader.LoadResult>();
        var reported = new AtomicReference<Throwable>();
        try (var cache = new ModelRenderTargetCache(scheduler, ignored -> {
        }, failure -> {
            assertTrue(reported.compareAndSet(null, failure));
        })) {
            var lease = cache.getOrStart(request(hash), content, key(),
                FlightTestLoads.pending((ignored, dispatch) -> pending), current(), OWNER, WorkPriority.BACKGROUND);
            var cause = new IllegalStateException("loader failed exceptionally");

            pending.completeExceptionally(cause);
            cache.tick();

            var failure = assertInstanceOf(AcquireResult.Failed.class, lease.poll());
            var violation = assertInstanceOf(IllegalStateException.class, failure.failure().cause());
            assertSame(cause, violation.getCause());
            assertSame(violation, reported.get());
            assertEquals(0, cache.loadingCount());
        }
    }

    @Test
    void sessionRetirementCancelsOnlyItsExactPendingWork() {
        var epoch = new Object();
        var process = new Object();
        var epochPending = new CountingFuture<ModelRenderTargetLoader.LoadResult>();
        var processPending = new CountingFuture<ModelRenderTargetLoader.LoadResult>();
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            cache.getOrStart(request(hash(40)), content(hash(40)), key(),
                FlightTestLoads.pending((ignored, dispatch) -> epochPending), current(), epoch,
                WorkPriority.BACKGROUND);
            cache.getOrStart(request(hash(41)), content(hash(41)), key(),
                FlightTestLoads.pending((ignored, dispatch) -> processPending), current(), process,
                WorkPriority.BACKGROUND);

            cache.clearSession(epoch);

            assertEquals(1, epochPending.cancelCalls.get());
            assertEquals(0, processPending.cancelCalls.get());
            assertEquals(1, cache.loadingCount());
        }
    }

    @Test
    void readyProbeNeverStartsWorkAndReturnsAnIndependentConsumer() throws Exception {
        var hash = hash(60);
        var content = content(hash);
        var loaded = target();
        var loads = new AtomicInteger();
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            assertFalse(cache.hasReady(request(hash), content, key(), current()));
            assertTrue(cache.findReady(request(hash), content, key(), current()).isEmpty());

            var builder =
                cache.getOrStart(request(hash), content, key(), FlightTestLoads.pending((ignored, dispatch) -> {
                    loads.incrementAndGet();
                    return ready(loaded);
                }), current(), OWNER, WorkPriority.BACKGROUND);
            cache.tick();
            assertTrue(cache.hasReady(request(hash), content, key(), current()));
            var probe = cache.findReady(request(hash), content, key(), current()).orElseThrow();

            assertEquals(1, loads.get());
            assertNotSame(builder, probe);
            assertSame(loaded, assertInstanceOf(AcquireResult.Ready.class, probe.poll()).target());
            builder.close();
            probe.close();
        }
    }

    @Test
    void changedLimitPreservesReadyLeaseAndRetiresFixedInputBeforePublication(
        @org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        var content = com.elfmcys.ysm.model.catalog.content.ManagedContainer.openDirect(
            com.elfmcys.ysm.model.service.ExportTestFixture.parse(root),
            new com.elfmcys.ysm.model.domain.CatalogLocation(com.elfmcys.ysm.model.domain.CatalogRootKind.MODELS,
                new com.elfmcys.ysm.model.domain.ModelPath("device")));
        var request = request(content.modelId());
        var loaded = target();
        var detached = new CompletableFuture<ModelRenderTargetLoader.LoadResult>();
        var edge = content.modelFile().largestTexture().longestEdge();
        ModelRenderTargetCache.CurrentLookup eligible =
            (identity, key, candidate) -> ModelTextureLimit.allows(content.modelFile());
        try (var cache = new ModelRenderTargetCache(scheduler);
            var held = cache.getOrStartOffline(request, content, key(),
                FlightTestLoads.pending((ignored, dispatch) -> ready(loaded)), eligible, OWNER,
                WorkPriority.BACKGROUND);
            var fixed = cache.getOrStartDetached(request, content, key(),
                FlightTestLoads.pending((ignored, dispatch) -> detached), OWNER, WorkPriority.BACKGROUND)) {
            cache.tick();
            assertSame(loaded, assertInstanceOf(AcquireResult.Ready.class, held.poll()).target());
            assertInstanceOf(AcquireResult.Pending.class, fixed.poll());
            assertTrue(ModelTextureLimit.publish(edge - 1));
            cache.cancelIneligible();
            assertTrue(detached.isCancelled());
            assertInstanceOf(AcquireResult.Failed.class, fixed.poll());
            assertFalse(held.isCurrent(request));
            assertSame(loaded, assertInstanceOf(AcquireResult.Ready.class, held.poll()).target());
            assertTrue(cache.findReady(request, content, key(), eligible).isEmpty());
            assertTrue(ModelTextureLimit.publish(edge));
            cache.cancelIneligible();
            try (var next = cache.findReady(request, content, key(), eligible).orElseThrow()) {
                assertSame(loaded, assertInstanceOf(AcquireResult.Ready.class, next.poll()).target());
            }
            assertFalse(ModelTextureLimit.publish(edge));
        } finally {
            ModelTextureLimit.publish(0);
            content.representation().close();
        }
    }

    @Test
    void detachedUseCannotPublishOrReplaceAnOrdinaryFlight() throws Exception {
        var id = hash(63);
        var content = content(id);
        var detachedTarget = target();
        var ordinaryTarget = target();
        var detachedLoading = new CompletableFuture<ModelRenderTargetLoader.LoadResult>();
        var ordinaryLoading = new CompletableFuture<ModelRenderTargetLoader.LoadResult>();
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            var detached = cache.getOrStartDetached(request(id), content, key(),
                FlightTestLoads.pending((cancelled, dispatch) -> detachedLoading), OWNER, WorkPriority.BACKGROUND);
            var ordinary = cache.getOrStart(request(id), content, key(),
                FlightTestLoads.pending((cancelled, dispatch) -> ordinaryLoading), current(), OWNER,
                WorkPriority.BACKGROUND);
            detachedLoading.complete(readyResult(detachedTarget));
            cache.tick();
            assertSame(detachedTarget, assertInstanceOf(AcquireResult.Ready.class, detached.poll()).target());
            assertInstanceOf(AcquireResult.Pending.class, ordinary.poll());
            assertTrue(cache.findReady(request(id), content, key(), current()).isEmpty());
            ordinaryLoading.complete(readyResult(ordinaryTarget));
            cache.tick();
            assertSame(ordinaryTarget, assertInstanceOf(AcquireResult.Ready.class, ordinary.poll()).target());
            detached.close();
            cache.tick();
            try (var retained = cache.findReady(request(id), content, key(), current()).orElseThrow()) {
                assertSame(ordinaryTarget, assertInstanceOf(AcquireResult.Ready.class, retained.poll()).target());
            }
            assertSame(ordinaryTarget, assertInstanceOf(AcquireResult.Ready.class, ordinary.poll()).target());
            assertInstanceOf(AcquireResult.Ended.class, detached.poll());
            ordinary.close();
        }
    }

    @Test
    void racingWorldsBuildIndependentlyAndAdoptTheFirstPublishedTarget() throws Exception {
        var id = hash(63);
        var asset = content(id);
        var winner = readyResult(target());
        var duplicate = readyResult(target());
        var rejected = new AtomicInteger();
        try (var cache = new ModelRenderTargetCache(scheduler, ignored -> rejected.incrementAndGet(), failure -> {
            throw new AssertionError(failure);
        })) {
            var oldWorld = new String("owner");
            var newWorld = new String("owner");
            var first = cache.getOrStart(request(id), asset, key(), (work, done) -> done.accept(winner, null),
                current(), oldWorld, WorkPriority.BACKGROUND);
            var second = cache.getOrStart(request(id), asset, key(), (work, done) -> done.accept(duplicate, null),
                current(), newWorld, WorkPriority.BACKGROUND);
            assertEquals(2, cache.loadingCount());
            cache.tick();
            assertSame(assertInstanceOf(AcquireResult.Ready.class, first.poll()).target(),
                assertInstanceOf(AcquireResult.Ready.class, second.poll()).target());
            assertEquals(1, rejected.get());
            first.close();
            second.close();
        }
    }

    @Test
    void lastExplicitReleaseEvictsEachTargetEvenWithAFullCompletionQueue() throws Exception {
        try (var cache = new ModelRenderTargetCache(scheduler, ModelRenderTarget::close, failure -> {
            throw new AssertionError(failure);
        }, HostTexturePublisher.production(), () -> 2, () -> 0)) {
            var assets = new ArrayList<ModelContent>();
            var uses = new ArrayList<ResourceLease>();
            for (int i = 0; i < 8; i++) {
                var asset = content(hash(130 + i));
                assets.add(asset);
                var ready = readyResult(target());
                uses.add(cache.getOrStart(request(asset.modelId()), asset, key(),
                    (work, done) -> done.accept(ready, null), current(), OWNER, WorkPriority.BACKGROUND));
            }
            for (int i = 0; i < 4; i++)
                cache.tick();
            var overflow = new ArrayList<ResourceLease>();
            for (int i = 0; i < 10; i++) {
                var asset = content(hash(160 + i));
                overflow.add(cache.getOrStart(request(asset.modelId()), asset, key(),
                    (work, done) -> done.accept(ModelRenderTargetLoader.LoadResult.Missing.INSTANCE, null), current(),
                    OWNER, WorkPriority.BACKGROUND));
            }
            for (var use : uses) {
                assertInstanceOf(AcquireResult.Ready.class, use.poll());
                use.close();
            }
            for (var asset : assets)
                assertTrue(cache.findReady(request(asset.modelId()), asset, key(), current()).isEmpty());
            cache.tick();
            assertEquals(8, cache.loadingCount());
            overflow.forEach(ResourceLease::close);
        }
    }

    @Test
    void inFlightOverflowIsDisposedByTheOwnerTick() {
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            var interests = new ArrayList<ResourceLease>();
            for (var marker = 0; marker < ModelRenderTargetCache.MAX_BACKGROUND_IN_FLIGHT; marker++) {
                var hash = wideHash(marker + 1);
                interests.add(cache.getOrStart(request(hash), content(hash), key(),
                    FlightTestLoads.pending((ignored, dispatch) -> new CompletableFuture<>()), current(), OWNER,
                    WorkPriority.BACKGROUND));
            }
            var overflowHash = wideHash(ModelRenderTargetCache.MAX_IN_FLIGHT + 1);
            var overflow = cache.getOrStart(request(overflowHash), content(overflowHash), key(),
                FlightTestLoads.pending((ignored, dispatch) -> new CompletableFuture<>()), current(), OWNER,
                WorkPriority.BACKGROUND);

            assertInstanceOf(AcquireResult.Pending.class, overflow.poll());
            cache.tick();
            assertInstanceOf(AcquireResult.Failed.class, overflow.poll());
            Reference.reachabilityFence(interests);
        }
    }

    @Test
    void localInterestPromotesOneQueuedFlightAndKeepsIndependentLeases() throws Exception {
        var blockerEntered = new CountDownLatch(1);
        var unblockBackground = new CountDownLatch(1);
        scheduler.backgroundExecutor().execute(() -> {
            blockerEntered.countDown();
            await(unblockBackground);
        });
        assertTrue(blockerEntered.await(5, TimeUnit.SECONDS));
        var id = hash(101);
        var content = content(id);
        var loaded = target();
        var admissions = new AtomicInteger();
        var productions = new AtomicInteger();
        var executionThread = new AtomicReference<Thread>();
        var context = new AtomicReference<ClientResourceScheduler.Dispatch>();
        ModelRenderTargetCache.Loader loader = FlightTestLoads.pending((cancelled, dispatch) -> {
            admissions.incrementAndGet();
            context.set(dispatch);
            return CompletableFuture.supplyAsync(() -> {
                productions.incrementAndGet();
                executionThread.set(Thread.currentThread());
                return readyResult(loaded);
            }, dispatch);
        });
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            var background =
                cache.getOrStart(request(id), content, key(), loader, current(), OWNER, WorkPriority.BACKGROUND);
            assertEquals(0, productions.get());
            var local =
                cache.getOrStart(request(id), content, key(), loader, current(), OWNER, WorkPriority.LOCAL_PLAYER);
            var repeated =
                cache.getOrStart(request(id), content, key(), loader, current(), OWNER, WorkPriority.LOCAL_PLAYER);
            var completed = new CountDownLatch(1);
            scheduler.dispatch(WorkPriority.LOCAL_PLAYER).execute(completed::countDown);
            assertTrue(completed.await(5, TimeUnit.SECONDS));
            assertEquals(1, unblockBackground.getCount());
            assertEquals(Thread.NORM_PRIORITY, executionThread.get().getPriority());
            assertEquals(1, admissions.get());
            assertEquals(1, productions.get());
            assertNotSame(background, local);
            repeated.close();
            cache.tick();
            assertEquals(WorkPriority.LOCAL_PLAYER, context.get().priority());
            assertSame(loaded, assertInstanceOf(AcquireResult.Ready.class, background.poll()).target());
            assertSame(loaded, assertInstanceOf(AcquireResult.Ready.class, local.poll()).target());
            local.close();
            cache.tick();
            assertEquals(WorkPriority.LOCAL_PLAYER, context.get().priority());
            assertSame(loaded, assertInstanceOf(AcquireResult.Ready.class, background.poll()).target());
            var another = cache.findReady(request(id), content, key(), current()).orElseThrow();
            assertNotSame(background, another);
            background.close();
            cache.tick();
            assertSame(loaded, assertInstanceOf(AcquireResult.Ready.class, another.poll()).target());
            another.close();
        } finally {
            unblockBackground.countDown();
        }
    }

    @Test
    void cacheCloseTerminatesCapacityFailureAndRejectsQueuedOrLateCandidatesOnce() throws Exception {
        var rejections = new AtomicInteger();
        var cache = new ModelRenderTargetCache(scheduler, ignored -> rejections.incrementAndGet(), failure -> {
            throw new AssertionError(failure);
        });
        var interests = new ArrayList<ResourceLease>();
        var late = new CancelResistantFuture<ModelRenderTargetLoader.LoadResult>();
        var lateId = hash(120);
        var lateLease = cache.getOrStart(request(lateId), content(lateId), key(),
            FlightTestLoads.pending((cancelled, dispatch) -> late), current(), OWNER, WorkPriority.LOCAL_PLAYER);
        var queuedTarget = target();
        var queuedId = hash(121);
        var queuedLease = cache.getOrStart(request(queuedId), content(queuedId), key(),
            FlightTestLoads.pending((cancelled, dispatch) -> ready(queuedTarget)), current(), OWNER,
            WorkPriority.LOCAL_PLAYER);
        addPending(cache, interests, 1000, ModelRenderTargetCache.MAX_BACKGROUND_IN_FLIGHT, WorkPriority.BACKGROUND);
        var overflow = cache.getOrStart(request(hash(122)), content(hash(122)), key(),
            FlightTestLoads.pending((cancelled, dispatch) -> new CompletableFuture<>()), current(), OWNER,
            WorkPriority.LOCAL_PLAYER);

        try (cache) {
            assertFalse(!(overflow.poll() instanceof AcquireResult.Pending));
        }
        assertInstanceOf(AcquireResult.Failed.class, overflow.poll());
        assertInstanceOf(AcquireResult.Failed.class, queuedLease.poll());
        assertInstanceOf(AcquireResult.Failed.class, lateLease.poll());
        assertEquals(1, rejections.get());
        late.complete(readyResult(target()));
        cache.close();
        assertEquals(2, rejections.get());
        assertEquals(0, cache.loadingCount());
        Reference.reachabilityFence(interests);
    }

    @ParameterizedTest
    @CsvSource({"session,false", "close,false", "session,true", "close,true"})
    void cancellationBeforeLoaderReturnRejectsItsReadyCandidateWithoutReplacingTheTerminal(String retirement,
        boolean required) throws Exception {
        var rejections = new AtomicInteger();
        var violations = new AtomicInteger();
        var host = new ArrayDeque<Runnable>();
        var id = hash(129);
        var content = content(id);
        var candidate = readyResult(target());
        try (var cache = new ModelRenderTargetCache(scheduler, ignored -> rejections.incrementAndGet(),
            ignored -> violations.incrementAndGet())) {
            ModelRenderTargetCache.Loader loader = FlightTestLoads.pending((cancelled, dispatch) -> {
                switch (retirement) {
                    case "session" -> cache.clearSession(OWNER);
                    case "close" -> cache.close();
                    default -> throw new AssertionError("Unknown test retirement: " + retirement);
                }
                assertTrue(cancelled.getAsBoolean());
                return CompletableFuture.completedFuture(candidate);
            });
            var lease = required
                ? cache.getOrStartRequiredAsync(request(id), content, key(), loader, current(), OWNER, host::add)
                : cache.getOrStart(request(id), content, key(), loader, current(), OWNER, WorkPriority.LOCAL_PLAYER);

            var cancelled = assertInstanceOf(AcquireResult.Failed.class, lease.poll());
            assertEquals(ResourceFailure.Kind.TRANSIENT, cancelled.failure().kind());
            assertInstanceOf(CancellationException.class, cancelled.failure().cause());
            assertEquals(1, rejections.get());
            assertTrue(host.isEmpty());
            cache.tick();
            cache.tick();
            assertSame(cancelled, lease.poll());
            assertEquals(1, rejections.get());
            assertEquals(0, violations.get());
            assertEquals(0, cache.loadingCount());
            lease.close();
        }
        assertEquals(1, rejections.get());
        assertEquals(0, violations.get());
    }

    private static void addPending(ModelRenderTargetCache cache, List<ResourceLease> interests, int start, int count,
        WorkPriority priority) {
        for (var marker = start; marker < start + count; marker++) {
            var id = wideHash(marker);
            interests.add(cache.getOrStart(request(id), content(id), key(),
                FlightTestLoads.pending((cancelled, dispatch) -> new CompletableFuture<>()), current(), OWNER,
                priority));
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }

    @Test
    void cancellationRejectsAQueuedCandidateBeforeReadyCommit() throws Exception {
        var hash = hash(5);
        var content = content(hash);
        var pending = new CountingFuture<ModelRenderTargetLoader.LoadResult>();
        var loaded = target();
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            var lease = cache.getOrStart(request(hash), content, key(),
                FlightTestLoads.pending((context, dispatch) -> pending), current(), OWNER, WorkPriority.BACKGROUND);

            pending.complete(readyResult(loaded));
            lease.cancelPending();
            cache.tick();

            assertEquals(0, pending.cancelCalls.get());
            assertInstanceOf(AcquireResult.Ended.class, lease.poll());
        }
    }

    @Test
    void cancelledOldFlightCannotOverwriteSameKeyReplacementAba() throws Exception {
        var hash = hash(6);
        var content = content(hash);
        var oldPending = new CancelResistantFuture<ModelRenderTargetLoader.LoadResult>();
        var replacementPending = new CompletableFuture<ModelRenderTargetLoader.LoadResult>();
        var oldTarget = target();
        var replacementTarget = target();
        var rejected = new AtomicInteger();
        var loads = new AtomicInteger();
        try (var cache = new ModelRenderTargetCache(scheduler, ignored -> rejected.incrementAndGet(), failure -> {
            throw new AssertionError(failure);
        })) {
            var old = cache.getOrStart(request(hash), content, key(), FlightTestLoads.pending((ignored, dispatch) -> {
                loads.incrementAndGet();
                return oldPending;
            }), current(), OWNER, WorkPriority.BACKGROUND);
            old.cancelPending();
            cache.tick();
            var replacement =
                cache.getOrStart(request(hash), content, key(), FlightTestLoads.pending((ignored, dispatch) -> {
                    loads.incrementAndGet();
                    return replacementPending;
                }), current(), OWNER, WorkPriority.BACKGROUND);

            oldPending.complete(readyResult(oldTarget));
            assertEquals(1, rejected.get());
            assertInstanceOf(AcquireResult.Pending.class, replacement.poll());
            replacementPending.complete(readyResult(replacementTarget));
            cache.tick();

            assertEquals(2, loads.get());
            assertSame(replacementTarget, assertInstanceOf(AcquireResult.Ready.class, replacement.poll()).target());
        }
    }

    @Test
    void offlineLeaseKeepsTheProbeFailureAndOnlyAbsenceYieldsMissing() {
        var id = hash(13);
        var source = content(id);
        var failures = java.util.List.of(new java.io.IOException("unreadable cache"),
            com.elfmcys.ysm.format.AssetLoadException.content("invalid cached chunk"),
            new java.util.concurrent.CancellationException("withdrawn probe"), new OutOfMemoryError("probe"));
        for (var cause : failures) {
            try (var cache = new ModelRenderTargetCache(scheduler);
                var lease = cache.getOrStartOffline(request(id), source, key(),
                    FlightTestLoads.pending((ignore, dispatch) -> CompletableFuture.failedFuture(cause)), current(),
                    OWNER, WorkPriority.BACKGROUND)) {
                cache.tick();
                assertSame(cause, assertInstanceOf(AcquireResult.Failed.class, lease.poll()).failure().cause());
            }
        }
        try (var cache = new ModelRenderTargetCache(scheduler);
            var lease = cache.getOrStartOffline(request(id), source, key(),
                FlightTestLoads.pending((ignore, dispatch) -> CompletableFuture
                    .completedFuture(ModelRenderTargetLoader.LoadResult.Missing.INSTANCE)),
                current(), OWNER, WorkPriority.BACKGROUND)) {
            cache.tick();
            assertInstanceOf(AcquireResult.Missing.class, lease.poll());
        }
    }

    @Test
    void onlineInterestJoinsOfflineWorkAndPromotesItsDispatch() {
        var id = hash(7);
        var asset = content(id);
        var pending = new CompletableFuture<ModelRenderTargetLoader.LoadResult>();
        var dispatchSeen = new AtomicReference<ClientResourceScheduler.Dispatch>();
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            var offline =
                cache.getOrStartOffline(request(id), asset, key(), FlightTestLoads.pending((stopped, dispatch) -> {
                    dispatchSeen.set(dispatch);
                    return pending;
                }), current(), OWNER, WorkPriority.BACKGROUND);
            var online = cache.getOrStart(request(id), asset, key(), FlightTestLoads.pending((stopped, dispatch) -> {
                throw new AssertionError("Duplicated producer");
            }), current(), OWNER, WorkPriority.LOCAL_PLAYER);
            assertEquals(WorkPriority.LOCAL_PLAYER, dispatchSeen.get().priority());
            online.close();
            assertFalse(pending.isCancelled());
            assertInstanceOf(AcquireResult.Pending.class, offline.poll());
            offline.close();
            assertTrue(pending.isCancelled());
        }
    }

    @Test
    void authorityChangePreservesTheHeldReadyValueWithoutCacheRetirement() throws Exception {
        var hash = hash(8);
        var content = content(hash);
        var loaded = target();
        var current = new AtomicReference<>(content.representation().identity());
        ModelRenderTargetCache.CurrentLookup lookup = (identity, key, request) -> identity.equals(current.get());
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            var lease = cache.getOrStart(request(hash), content, key(),
                FlightTestLoads.pending((ignored, dispatch) -> ready(loaded)), lookup, OWNER, WorkPriority.BACKGROUND);
            cache.tick();

            current.set(new ModelFileIdentity(hash, Hash256.parse(hash(80).toString().substring(5))));

            assertFalse(lease.isCurrent(request(hash)));
            assertSame(loaded, assertInstanceOf(AcquireResult.Ready.class, lease.poll()).target());
            try (var retained =
                cache.findReady(request(hash), content, key(), (identity, k, req) -> true).orElseThrow()) {
                assertSame(loaded, assertInstanceOf(AcquireResult.Ready.class, retained.poll()).target());
            }
        }
    }

    @Test
    void invalidLoaderOutcomeFailsFlightWithoutRetainedFailureHit() {
        var hash = hash(9);
        var content = content(hash);
        var reports = new AtomicInteger();
        var loads = new AtomicInteger();
        try (var cache = new ModelRenderTargetCache(scheduler, ignored -> {
        }, ignored -> reports.incrementAndGet())) {
            var first = cache.getOrStart(request(hash), content, key(), FlightTestLoads.pending((ignored, dispatch) -> {
                loads.incrementAndGet();
                return null;
            }), current(), OWNER, WorkPriority.BACKGROUND);
            cache.tick();
            assertInstanceOf(IllegalStateException.class,
                assertInstanceOf(AcquireResult.Failed.class, first.poll()).failure().cause());

            var retry = cache.getOrStart(request(hash), content, key(), FlightTestLoads.pending((ignored, dispatch) -> {
                loads.incrementAndGet();
                return failed(ResourceFailure.Kind.TRANSIENT, new CancellationException("retry"));
            }), current(), OWNER, WorkPriority.BACKGROUND);
            cache.tick();
            assertInstanceOf(AcquireResult.Failed.class, retry.poll());
            assertEquals(2, loads.get());
            assertEquals(1, reports.get());
        }
    }

    @Test
    void closedHandleObservesEnded() throws Exception {
        var hash = hash(10);
        var loaded = target();
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            var lease = cache.getOrStart(request(hash), content(hash), key(),
                FlightTestLoads.pending((ignored, dispatch) -> ready(loaded)), current(), OWNER,
                WorkPriority.BACKGROUND);
            lease.close();
            assertInstanceOf(AcquireResult.Ended.class, lease.poll());
            assertFalse(lease.isCurrent(request(hash)));
        }
    }

    @Test
    void ordinaryTerminalWaitsForTheOwnerTickBeforeExposure() throws Exception {
        var loaded = target();
        var id = hash(11);
        var content = content(id);
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            var lease = cache.getOrStart(request(id), content, key(),
                FlightTestLoads.pending((ignored, dispatch) -> ready(loaded)), current(), OWNER,
                WorkPriority.BACKGROUND);

            assertInstanceOf(AcquireResult.Pending.class, lease.poll());
            assertTrue(cache.findReady(request(id), content, key(), current()).isEmpty());

            cache.tick();
            assertTrue(hasReady(cache, request(id), content, key(), current()));
            assertSame(loaded, assertInstanceOf(AcquireResult.Ready.class, lease.poll()).target());
        }
    }

    @Test
    void requiredBootstrapPublishesOnTheOwnerWithoutWaitingForTick() throws Exception {
        var loaded = target();
        var id = hash(12);
        var content = content(id);
        var admissions = new AtomicInteger();
        var hostTasks = new ArrayDeque<Runnable>();
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            var lease = cache.getOrStartRequiredAsync(request(id), content, key(),
                FlightTestLoads.pending((ignored, dispatch) -> {
                    admissions.incrementAndGet();
                    return CompletableFuture.completedFuture(readyResult(loaded));
                }), current(), OWNER, hostTasks::add);

            assertEquals(1, admissions.get());
            assertInstanceOf(AcquireResult.Pending.class, lease.poll());
            assertTrue(cache.findReady(request(id), content, key(), current()).isEmpty());
            hostTasks.remove().run();
            assertSame(loaded, assertInstanceOf(AcquireResult.Ready.class, lease.poll()).target());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"close", "session", "release"})
    void requiredCandidateWaitingOnTheHostIsDisposedByRetirementWithoutHostProgress(String retirement)
        throws Exception {
        var rejections = new AtomicInteger();
        var violations = new AtomicInteger();
        var host = new ArrayDeque<Runnable>();
        var id = hash(131);
        var content = content(id);
        var loaded = target();
        try (var cache = new ModelRenderTargetCache(scheduler, ignored -> rejections.incrementAndGet(),
            ignored -> violations.incrementAndGet())) {
            var lease = cache.getOrStartRequiredAsync(request(id), content, key(),
                FlightTestLoads.pending((cancelled, dispatch) -> ready(loaded)), current(), OWNER, host::add);

            assertEquals(1, host.size());
            assertEquals(0, rejections.get());
            assertInstanceOf(AcquireResult.Pending.class, lease.poll());
            switch (retirement) {
                case "close" -> cache.close();
                case "session" -> cache.clearSession(OWNER);
                case "release" -> {
                    lease.close();
                    cache.tick();
                }
                default -> throw new AssertionError("Unknown test retirement: " + retirement);
            }
            var cancelled = lease.poll();
            if (retirement.equals("release"))
                assertInstanceOf(AcquireResult.Ended.class, cancelled);
            else
                assertEquals(ResourceFailure.Kind.TRANSIENT,
                    assertInstanceOf(AcquireResult.Failed.class, cancelled).failure().kind());
            assertEquals(1, rejections.get());
            assertEquals(1, host.size());
            host.remove().run();
            assertEquals(cancelled, lease.poll());
            assertEquals(1, rejections.get());
            assertEquals(0, violations.get());
            if (retirement.equals("close")) {
                assertThrows(IllegalStateException.class,
                    () -> cache.findReady(request(id), content, key(), current()));
            } else {
                assertTrue(cache.findReady(request(id), content, key(), current()).isEmpty());
            }
            lease.close();
        }
        assertEquals(1, rejections.get());
        assertEquals(0, violations.get());
    }

    @Test
    void hostPublicationFailureRejectsTheCandidateWithoutChangingReady() throws Exception {
        ImageSource source = () -> {
            throw new AssertionError("Injected decoder owns this test boundary");
        };
        var image = new NativeImage(1, 1, false);
        var prepared = new PreparedTextureSet(new PBRImageSources(source, null, null), "test/",
            ModelResourceFailures.none(), "local:sample", 1, ignored -> image);
        prepared.prepare(() -> false);
        var attempts = new AtomicInteger();
        var cache = new ModelRenderTargetCache(scheduler, ModelRenderTarget::close, ignored -> {
        }, ignored -> {
            attempts.incrementAndGet();
            throw new IOException("host failed");
        }, () -> 4, () -> 0);
        var candidate = new ModelRenderTargetLoader.ModelCandidate(closeableTarget(), prepared);
        var id = hash(50);
        var content = content(id);
        try (cache) {
            var lease = cache.getOrStart(request(id), content, key(),
                FlightTestLoads.pending((ignored, dispatch) -> CompletableFuture
                    .completedFuture(new ModelRenderTargetLoader.LoadResult.Ready(candidate))),
                current(), OWNER, WorkPriority.BACKGROUND);

            cache.tick();

            assertEquals(1, attempts.get());
            assertTrue(cache.findReady(request(id), content, key(), current()).isEmpty());
            assertInstanceOf(AcquireResult.Failed.class, lease.poll());
            assertThrows(IllegalStateException.class, () -> image.getPixelRGBA(0, 0));
        }
    }

    @Test
    void hostBindingIsAdoptedBeforeTheCandidateBecomesReady() throws Exception {
        ImageSource source = () -> {
            throw new AssertionError("Injected decoder owns this test boundary");
        };
        var image = new NativeImage(1, 1, false);
        var prepared = new PreparedTextureSet(new PBRImageSources(source, null, null), "test/",
            ModelResourceFailures.none(), "local:sample", 1, ignored -> image);
        prepared.prepare(() -> false);
        @SuppressWarnings("removal")
        var id = new ResourceLocation("ysm", "test/model");
        var textureManager = new TextureManager(null);
        HostTexturePublisher publisher = candidateTextures -> {
            candidateTextures.transfer().closeUnregistered();
            return new HostTexturePublisher.PublishedTextureBinding(id, textureManager);
        };
        var cache = new ModelRenderTargetCache(scheduler, ModelRenderTarget::close, ignored -> {
        }, publisher, () -> 4, () -> 0);
        var candidate = new ModelRenderTargetLoader.ModelCandidate(closeableTarget(), prepared);
        try (cache) {
            var lease = cache.getOrStart(request(hash(51)), content(hash(51)), key(),
                FlightTestLoads.pending((ignored, dispatch) -> CompletableFuture
                    .completedFuture(new ModelRenderTargetLoader.LoadResult.Ready(candidate))),
                current(), OWNER, WorkPriority.BACKGROUND);

            assertInstanceOf(AcquireResult.Pending.class, lease.poll());
            cache.tick();
            var target = assertInstanceOf(AcquireResult.Ready.class, lease.poll()).target();
            assertEquals(id, target.textureId());
            assertThrows(IllegalStateException.class, () -> image.getPixelRGBA(0, 0));
        }
    }

    @Test
    void identicalRepresentationInAnotherRegionDoesNotJoinTheOldPendingWork(
        @org.junit.jupiter.api.io.TempDir java.nio.file.Path root) throws Exception {
        var original = content(hash(81));
        var local = bound(original, root.resolve("local"));
        var global = bound(original, root.resolve("global"));
        var oldWork = new CompletableFuture<ModelRenderTargetLoader.LoadResult>();
        var newWork = new CompletableFuture<ModelRenderTargetLoader.LoadResult>();
        var loads = new AtomicInteger();
        try (var cache = new ModelRenderTargetCache(scheduler)) {
            var oldLease =
                cache.getOrStart(request(hash(81)), local, key(), FlightTestLoads.pending((ignored, dispatch) -> {
                    loads.incrementAndGet();
                    return oldWork;
                }), current(), OWNER, WorkPriority.BACKGROUND);
            var newLease =
                cache.getOrStart(request(hash(81)), global, key(), FlightTestLoads.pending((ignored, dispatch) -> {
                    loads.incrementAndGet();
                    return newWork;
                }), current(), OWNER, WorkPriority.BACKGROUND);
            assertEquals(2, loads.get());
            var newTarget = target();
            newWork.complete(readyResult(newTarget));
            cache.tick();
            assertSame(newTarget, assertInstanceOf(AcquireResult.Ready.class, newLease.poll()).target());
            assertInstanceOf(AcquireResult.Pending.class, oldLease.poll());
            var oldTarget = target();
            oldWork.complete(readyResult(oldTarget));
            cache.tick();
            assertSame(oldTarget, assertInstanceOf(AcquireResult.Ready.class, oldLease.poll()).target());
            oldLease.close();
            newLease.close();
        }
    }

    private static ModelContent bound(ModelContent source, java.nio.file.Path root) {
        var binding = ContentStorageBinding.remote(new CacheRegion(root));
        return new ModelContent() {
            @Override
            public ModelRepresentation representation() {
                return source.representation();
            }

            @Override
            public ChunkDataSource chunks() {
                return source.chunks();
            }

            @Override
            public ContentStorageBinding storageBinding() {
                return binding;
            }
        };
    }

    private static ModelRenderTargetCache.CurrentLookup current() {
        return (content, key, request) -> true;
    }

    private static CompletableFuture<ModelRenderTargetLoader.LoadResult> ready(ModelRenderTarget target) {
        return CompletableFuture.completedFuture(readyResult(target));
    }

    private static ModelRenderTargetLoader.LoadResult.Ready readyResult(ModelRenderTarget target) {
        return new ModelRenderTargetLoader.LoadResult.Ready(ModelRenderTargetLoader.ModelCandidate.testing(target));
    }

    private static CompletableFuture<ModelRenderTargetLoader.LoadResult> failed(ResourceFailure.Kind kind,
        Throwable cause) {
        return CompletableFuture
            .completedFuture(new ModelRenderTargetLoader.LoadResult.Failed(new ResourceFailure(kind, cause)));
    }

    private static ResourceRequest request(ModelId modelId) {
        return new ResourceRequest(modelId, "player", "default", PROFILE);
    }

    private static RenderTargetKey key() {
        return new RenderTargetKey("player", "default", PROFILE);
    }

    private static ModelId hash(int marker) {
        var bytes = new byte[Hash256.SIZE];
        bytes[0] = (byte)marker;
        return ModelId.fromHash(new Hash256(bytes));
    }

    private static ModelId wideHash(int marker) {
        var bytes = new byte[Hash256.SIZE];
        ByteBuffer.wrap(bytes).putInt(marker);
        return ModelId.fromHash(new Hash256(bytes));
    }

    private static ModelRenderTarget target() throws InstantiationException {
        return closeableTarget();
    }

    private static ModelRenderTarget closeableTarget() throws InstantiationException {
        var assets = new CommonAsset(Map.of(),
            TargetSoundResources.empty(new ModelFileIdentity(hash(99), new Hash256(new byte[Hash256.SIZE]))));
        return new ModelRenderTarget(hash(99), "test", new RenderTargetResources() {}, assets,
            com.elfmcys.ysm.expression.aot.TestExpressionModules
                .store(com.elfmcys.ysm.expression.aot.TestExpressionModules.create(), Map.of()),
            (ModelInfoView)UnsafeUtil.getUnsafe().allocateInstance(ModelInfoView.class));
    }

    private static ModelContent content(ModelId modelId) {
        var representation = representation(new ModelFileIdentity(modelId,
            Hash256.parse(hash(NEXT_CONTAINER_ID.getAndIncrement()).toString().substring(5))));
        return new ModelContent() {
            @Override
            public ModelId modelId() {
                return modelId;
            }

            @Override
            public ModelRepresentation representation() {
                return representation;
            }

            @Override
            public ModelFileView modelFile() {
                return null;
            }

            @Override
            public ChunkDataSource chunks() {
                return null;
            }
        };
    }

    private static boolean hasReady(ModelRenderTargetCache cache, ResourceRequest request, ModelContent content,
        RenderTargetKey key, ModelRenderTargetCache.CurrentLookup currentLookup) {
        var found = cache.findReady(request, content, key, currentLookup);
        if (found.isEmpty()) {
            return false;
        }
        found.get().close();
        return true;
    }

    private static ModelRepresentation representation(ModelFileIdentity identity) {
        try {
            var value = (ModelRepresentation)UnsafeUtil.getUnsafe().allocateInstance(ModelRepresentation.class);
            var field = ModelRepresentation.class.getDeclaredField("identity");
            UnsafeUtil.getUnsafe().putObject(value, UnsafeUtil.getUnsafe().objectFieldOffset(field), identity);
            return value;
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    private static class CountingFuture<T> extends CompletableFuture<T> {
        protected final AtomicInteger cancelCalls = new AtomicInteger();

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            cancelCalls.incrementAndGet();
            return super.cancel(mayInterruptIfRunning);
        }
    }

    private static final class CancelResistantFuture<T> extends CountingFuture<T> {
        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            cancelCalls.incrementAndGet();
            return false;
        }
    }
}
