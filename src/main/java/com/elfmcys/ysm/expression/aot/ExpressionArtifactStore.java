package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.compatibility.AbiVersion;
import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.model.storage.BakeIndexStore;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.*;
import com.elfmcys.ysm.expression.host.ExpressionIdentityHash;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;

import dev.semaweave.compilation.ArtifactCodecs;
import dev.semaweave.compilation.ArtifactIdentityMismatchException;
import dev.semaweave.compilation.ArtifactStructuralException;
import dev.semaweave.compilation.CompiledArtifact;
import dev.semaweave.program.ReadOnlyBytes;

import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Objects;
import com.elfmcys.ysm.model.storage.DerivedStorageWork;

/** Bounded memory and atomic local-disk store for independently published AOT artifacts. */
public final class ExpressionArtifactStore {
    private static final int DEFAULT_MEMORY_ENTRIES = 16;

    private final AtomicSharedCache fileAccess;
    private final ArtifactMaterializer materializer;
    private final DerivedStorageWork work;
    private final BakeIndexStore index;
    private final int maximumMemoryEntries;
    private final LinkedHashMap<String, Cached> memory = new LinkedHashMap<>(16, 0.75f, true);

    public ExpressionArtifactStore(Path cacheRoot, AtomicSharedCache cache) {
        this(cacheRoot, cache, DEFAULT_MEMORY_ENTRIES);
    }

    public ExpressionArtifactStore(Path cacheRoot, AtomicSharedCache cache, int maximumMemoryEntries) {
        this(cacheRoot, cache, cache.bakeIndex(), materializer(cache), maximumMemoryEntries);
    }

    public ExpressionArtifactStore(Path cacheRoot, AtomicSharedCache cache, BakeIndexStore index) {
        this(cacheRoot, cache, index, materializer(cache), DEFAULT_MEMORY_ENTRIES);
    }

    ExpressionArtifactStore(Path cacheRoot, AtomicSharedCache cache, ArtifactMaterializer materializer,
        int maximumMemoryEntries) {
        this(cacheRoot, cache, cache.bakeIndex(), materializer, maximumMemoryEntries);
    }

    private ExpressionArtifactStore(Path cacheRoot, AtomicSharedCache cache, BakeIndexStore index,
        ArtifactMaterializer materializer, int maximumMemoryEntries) {
        Objects.requireNonNull(cacheRoot, "cacheRoot");
        fileAccess = Objects.requireNonNull(cache, "cache");
        this.index = Objects.requireNonNull(index);
        this.materializer = Objects.requireNonNull(materializer, "materializer");
        work = cache.derivedWork();
        if (maximumMemoryEntries <= 0) {
            throw new IllegalArgumentException("expression memory cache limits must be positive");
        }
        this.maximumMemoryEntries = maximumMemoryEntries;
    }

    Result find(ExpressionArtifactLookup lookup) throws IOException {
        var identity = ExpressionArtifactIdentity.create(lookup);
        Cached cached;
        synchronized (this) {
            cached = memory.get(lookup.key());
        }
        if (cached != null) {
            traceResult(ResourceTrace.current(), lookup, "aot-cache-lookup", "memory");
            return new Result(identity, cached, Source.MEMORY);
        }
        var indexed = index.find(indexKey(identity));
        if (indexed.isEmpty()) {
            traceResult(ResourceTrace.current(), lookup, "aot-cache-lookup", "miss");
            return null;
        }
        return new Result(identity, new Cached(null, indexed.get().location()), Source.DISK);
    }

    void read(ExpressionArtifactLookup lookup, Result hit) throws IOException {
        if (hit.source() != Source.DISK)
            return;
        var path = fileAccess.path(Pool.BAKE, hit.token().location.fileId());
        try (var channel = fileAccess.openRead(path)) {
            var bytes = AotArtifactEnvelope.read(channel, lookup, hit.identity());
            hit.token().artifact = ArtifactCodecs.v1().decodeTrustedLocal(bytes, hit.identity().expected());
        } catch (NoSuchFileException | AotArtifactEnvelope.Corrupt | ArtifactStructuralException
            | ArtifactIdentityMismatchException failure) {
            throw new CorruptHit(failure);
        }
        traceResult(ResourceTrace.current(), lookup, "aot-cache-load", "disk");
    }

    Result compile(ExpressionArtifactLookup lookup, ArtifactProducer producer) throws IOException {
        var trace = ResourceTrace.current();
        try {
            var produced = producer.produce();
            if (!produced.identity().lookup().fingerprint().equals(lookup.fingerprint())
                || !produced.artifact().manifest().identity().equals(lookup.expected().identity()))
                throw new IllegalStateException("Local expression compiler returned a different identity");
            traceResult(trace, lookup, "aot-compile", "cold");
            return new Result(produced.identity(), new Cached(produced.artifact(), null), Source.COLD);
        } catch (IOException | RuntimeException failure) {
            traceFailure(trace, lookup, "aot-compile", failure);
            throw failure;
        }
    }

    /** Only a generation accepted by the loader and protocol dictionary is reusable. */
    void accept(ExpressionArtifactLookup lookup, Result result) {
        if (result.source() == Source.MEMORY)
            return;
        synchronized (this) {
            if (memory.putIfAbsent(lookup.key(), result.token()) != null)
                return;
            if (memory.size() > maximumMemoryEntries) {
                var eldest = memory.entrySet().iterator();
                eldest.next();
                eldest.remove();
            }
        }
        if (result.source() == Source.COLD)
            publish(ResourceTrace.current(), lookup, result);
    }

    void retireCorruptHit(ExpressionArtifactLookup lookup, Result hit) throws IOException {
        var token = hit.token();
        synchronized (this) {
            memory.remove(lookup.key(), token);
        }
        final Location location;
        synchronized (token) {
            token.retired = true;
            location = token.location;
        }
        if (location != null)
            index.revoke(location);
    }

    private void publish(TraceContext trace, ExpressionArtifactLookup lookup, Result result) {
        var job = work.submit(gate -> {
            try (var staging = fileAccess.reserve(Pool.BAKE)) {
                var encoded = ArtifactCodecs.v1().encode(result.artifact(), ExpressionIdentityHash.SHA_256);
                requireBoundedArtifact(encoded, result.identity());
                materializer.materialize(lookup.key(), staging,
                    candidate -> candidate.size() == (long)AotArtifactEnvelope.HEADER_BYTES + encoded.size(),
                    candidate -> AotArtifactEnvelope.write(candidate, lookup, result.identity(), encoded),
                    replacement -> gate.commit(() -> {
                        var token = result.token();
                        synchronized (token) {
                            if (token.retired)
                                return;
                            replacement.run();
                            index.publish(indexKey(result.identity()), staging.location());
                            token.location = staging.location();
                        }
                        traceResult(trace, lookup, "aot-cache-write", "published");
                    }));
            } catch (IOException | RuntimeException failure) {
                traceResult(trace, lookup, "aot-cache-write", "failed");
                throw failure;
            }
        });
        if (job == null)
            traceResult(trace, lookup, "aot-cache-offer", "declined");
    }

    private static void traceResult(TraceContext trace, ExpressionArtifactLookup lookup, String action, String result) {
        MolangResourceTrace.result(trace, action, lookup.containerId(), lookup.targetId(), lookup.set(), result);
    }

    private static void traceFailure(TraceContext trace, ExpressionArtifactLookup lookup, String action,
        Throwable failure) {
        MolangResourceTrace.failure(trace, action, lookup.containerId(), lookup.targetId(), lookup.set(), failure);
    }

    public void awaitPersistence() throws InterruptedException {
        work.awaitIdle();
    }

    public synchronized void clearMemory() {
        memory.clear();
    }

    Path path(ExpressionArtifactIdentity identity) throws IOException {
        var file = index.find(indexKey(identity))
            .orElseThrow(() -> new java.nio.file.NoSuchFileException("Expression artifact index miss"));
        return fileAccess.path(Pool.BAKE, file.location().fileId());
    }

    private static BakeKey indexKey(ExpressionArtifactIdentity identity) {
        var partition = new Partition(BakeKind.ANIMATION, AbiVersion.CACHE_ANIMATION, identity.containerId(),
            identity.expressionBinding().key(), "aot-only-v2");
        return new BakeKey(partition, identity.lookupKey(), AbiVersion.CACHE_ANIMATION, "",
            dev.semaweave.EngineAbi.current().packageName(),
            identity.expected().identity().artifactFingerprint().value().toString(),
            identity.expressionBinding().environment().fingerprint().value().toString());
    }

    private static ArtifactMaterializer materializer(AtomicSharedCache cache) {
        Objects.requireNonNull(cache, "cache");
        return (key, staging, validator, writer, gate) -> {
            writer.write(staging.file());
            staging.publish(validator, gate);
        };
    }

    private static void requireBoundedArtifact(ReadOnlyBytes artifact, ExpressionArtifactIdentity identity)
        throws AssetLoadException {
        var size = artifact.size();
        var maximum = ArtifactCodecs.v1().maximumEncodedBytes(identity.expected());
        if (size == 0 || size > maximum) {
            throw AssetLoadException.content("Expression artifact exceeds its bounded envelope");
        }
    }

    @FunctionalInterface
    interface ArtifactProducer {
        Produced produce() throws IOException;
    }

    @FunctionalInterface
    interface ArtifactMaterializer {
        void materialize(String key, AtomicSharedCache.Staging target, AtomicSharedCache.CacheValidator validator,
            AtomicSharedCache.CacheWriter writer, AtomicSharedCache.CommitGate gate) throws IOException;
    }

    public enum Source {
        COLD, MEMORY, DISK
    }

    record Produced(ExpressionArtifactIdentity identity, CompiledArtifact artifact) {
        public Produced {
            Objects.requireNonNull(identity, "identity");
            Objects.requireNonNull(artifact, "artifact");
        }
    }

    record Result(ExpressionArtifactIdentity identity, Cached token, Source source) {
        CompiledArtifact artifact() {
            return token.artifact;
        }
    }

    /** A disk result stays private until its decoded generation is accepted. */
    private static final class Cached {
        CompiledArtifact artifact;
        Location location;
        boolean retired;

        Cached(CompiledArtifact artifact, Location location) {
            this.artifact = artifact;
            this.location = location;
        }
    }

    static final class CorruptHit extends IOException {
        CorruptHit(Throwable cause) {
            super("Invalid local expression artifact: " + cause, cause);
        }
    }
}
