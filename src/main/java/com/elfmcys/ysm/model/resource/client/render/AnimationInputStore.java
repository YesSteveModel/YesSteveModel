package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.compatibility.AbiVersion;
import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.diagnostics.TraceCounter;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.format.schema.baked.asset.BakedAnimationSet;
import com.elfmcys.ysm.format.schema.baked.asset.BakedAssetConstant;
import com.elfmcys.ysm.format.schema.baked.asset.BakedAssetView;
import com.elfmcys.ysm.format.schema.baked.asset.BakedAssetWriter;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.BakeIndexStore;
import com.elfmcys.ysm.model.storage.CacheReadFailure;
import com.elfmcys.ysm.model.storage.DerivedStorageWork;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.*;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Region-owned unbound animation inputs with independent memory and optional persistent production. */
public final class AnimationInputStore {
    private static final TraceCounter RETIRED = TraceCounter.info(TraceCategory.RESOURCE, 197, "anim-input-evict");
    private static final String UNBOUND = "unbound";
    private static final String PURPOSE = BakedAssetConstant.PROFILE;
    private final AtomicSharedCache cache;
    private final BakeIndexStore index;
    private final DerivedStorageWork work;
    private final int maximumMemoryEntries;
    private final LinkedHashMap<String, BakedAnimationSet> memory = new LinkedHashMap<>(16, 0.75f, true);

    public AnimationInputStore(Path cacheRoot, AtomicSharedCache cache) {
        this(cacheRoot, cache, 16);
    }

    public AnimationInputStore(Path cacheRoot, AtomicSharedCache cache, int maximumMemoryEntries) {
        Objects.requireNonNull(cacheRoot);
        this.cache = Objects.requireNonNull(cache);
        this.index = cache.bakeIndex();
        this.work = cache.derivedWork();
        if (maximumMemoryEntries <= 0)
            throw new IllegalArgumentException("Animation input memory limit must be positive");
        this.maximumMemoryEntries = maximumMemoryEntries;
    }

    public static Request prepare(Hash256 containerId, String targetId, ExpressionSet set, ModelDataProto definition) {
        return new Request(AnimationInputIdentity.create(containerId, targetId, set), definition);
    }

    public Result acquire(Request request) throws IOException {
        return acquire(request, () -> false);
    }

    public Result acquire(Request request, BooleanSupplier cancelled) throws IOException {
        return acquire(request, cancelled, request.identity().targetId());
    }

    /** Each result retains its own input source; eviction only releases this store's reference. */
    public Result acquire(Request request, BooleanSupplier cancelled, String modelPath) throws IOException {
        requireActive(cancelled);
        var identity = request.identity();
        var trace = ResourceTrace.current();
        var cached = memoryGet(identity.key());
        if (cached != null) {
            ResourceTrace.info(trace, "animation_set_reuse", identity.key(), "resident");
            return new Result(identity, cached, Source.MEMORY);
        }
        var disk = readValid(request, trace, modelPath);
        if (disk != null) {
            var winner = remember(identity, disk);
            return new Result(identity, winner, winner == disk ? Source.DISK : Source.MEMORY);
        }

        final BakedAnimationSet resident;
        try {
            resident = BakedAnimationSet.resident(request.definition());
            requireActive(cancelled);
        } catch (CancellationException cancellation) {
            ResourceTrace.info(trace, "animation_set_prepare", identity.key(), "cancelled");
            throw cancellation;
        } catch (IOException | RuntimeException | Error failure) {
            ResourceTrace.info(trace, "animation_set_prepare", identity.key(), "failed");
            throw failure;
        }
        var winner = remember(identity, resident);
        if (winner != resident)
            return new Result(identity, winner, Source.MEMORY);
        ResourceTrace.info(trace, "animation_set_prepare", identity.key(), "success");
        persist(identity, resident, trace);
        return new Result(identity, resident, Source.COLD);
    }

    private void persist(AnimationInputIdentity identity, BakedAnimationSet animations, TraceContext trace) {
        // Persistence owns only immutable inputs, never an execution resource or its cancellation.
        var job = work.submit(gate -> {
            boolean committed = false;
            try (var staging = cache.reserve(Pool.BAKE); var writer = new BakedAssetWriter()) {
                writer.setData(identity.containerId(), identity.targetId(), identity.fingerprint(), animations);
                writer.write(staging.file());
                ResourceTrace.info(trace, "animation_set_stage", identity.key(), "success");
                staging.publish(candidate -> true, replacement -> gate.commit(() -> {
                    replacement.run();
                    index.publish(indexKey(identity), staging.location());
                }));
                committed = true;
                ResourceTrace.info(trace, "animation_set_write", identity.key(), "committed");
            } catch (IOException | RuntimeException | Error failure) {
                ResourceTrace.info(trace, committed ? "animation_set_stage_close" : "animation_set_write",
                    identity.key(), "failed");
                throw failure;
            }
        });
        if (job == null)
            ResourceTrace.info(trace, "animation_set_write", identity.key(), "rejected");
    }

    public Path path(AnimationInputIdentity identity) throws IOException {
        var file = index.find(indexKey(identity)).orElseThrow(() -> new NoSuchFileException("Animation input miss"));
        return cache.path(Pool.BAKE, file.fileId());
    }

    public static BakeKey indexKey(AnimationInputIdentity identity) {
        return new BakeKey(partition(identity.containerId()), identity.key(), AbiVersion.CACHE_ANIMATION, PURPOSE,
            UNBOUND, UNBOUND, UNBOUND);
    }

    private static Partition partition(Hash256 containerId) {
        return new Partition(BakeKind.ANIMATION, AbiVersion.CACHE_ANIMATION, containerId, UNBOUND, PURPOSE);
    }

    public void awaitPersistence() throws InterruptedException {
        work.awaitIdle();
    }

    public synchronized void clearMemory() {
        int size = memory.size();
        var trace = ResourceTrace.current();
        var sample = size != 0 && trace.enabled(TraceCategory.RESOURCE) ? memory.keySet().iterator().next() : null;
        memory.clear();
        if (sample != null)
            trace.count(RETIRED, size, sample);
    }

    private BakedAnimationSet readValid(Request request, TraceContext trace, String modelPath) throws IOException {
        var identity = request.identity();
        Path path = null;
        try {
            path = path(identity);
            var source = path;
            final BakedAnimationSet animations;
            try (var channel = cache.openRead(path)) {
                var view = new BakedAssetView(channel);
                requireIdentity(view, request.identity());
                animations = view.animationSet(() -> cache.openRead(source));
            }
            ResourceTrace.info(trace, "animation_set_load", identity.key(), "success");
            return animations;
        } catch (IOException invalid) {
            if (path == null && invalid instanceof NoSuchFileException) {
                ResourceTrace.info(trace, "animation_set_load", identity.key(), "miss");
            } else {
                if (!CacheReadFailure.recoverable(invalid))
                    throw invalid;
                trace.error(TraceCategory.RESOURCE, "Rebuilding cached animations for " + modelPath + " ("
                    + identity.targetId() + "/" + identity.set().id() + ")", invalid);
            }
            return null;
        } catch (CancellationException cancelled) {
            ResourceTrace.info(trace, "animation_set_load", identity.key(), "cancelled");
            throw cancelled;
        } catch (RuntimeException | Error failure) {
            ResourceTrace.info(trace, "animation_set_load", identity.key(), "failed");
            throw failure;
        }
    }

    private static void requireIdentity(BakedAssetView view, AnimationInputIdentity identity) throws IOException {
        if (!view.matches(identity.containerId(), identity.targetId(), identity.fingerprint()))
            throw new IOException("Animation input identity mismatch");
    }

    private synchronized BakedAnimationSet memoryGet(String key) {
        return memory.get(key);
    }

    private synchronized BakedAnimationSet remember(AnimationInputIdentity identity, BakedAnimationSet value) {
        var winner = memory.putIfAbsent(identity.key(), value);
        if (winner != null)
            return winner;
        while (memory.size() > maximumMemoryEntries)
            evict(memory.keySet().iterator().next());
        return value;
    }

    private void evict(String key) {
        memory.remove(key);
        ResourceTrace.info(ResourceTrace.current(), "anim-input-evict", key, "retired");
    }

    private static void requireActive(BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean())
            throw new CancellationException("Animation input acquisition cancelled");
    }

    public record Request(AnimationInputIdentity identity, ModelDataProto definition) {
        public Request {
            Objects.requireNonNull(identity);
            Objects.requireNonNull(definition);
        }
    }

    public record Result(AnimationInputIdentity identity, BakedAnimationSet animations, Source source) {
    }

    public enum Source {
        MEMORY, DISK, COLD
    }

}
