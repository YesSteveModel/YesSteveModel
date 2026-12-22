package com.elfmcys.ysm.model.session.client;

import com.elfmcys.ysm.format.parser.RawCompileResult;
import com.elfmcys.ysm.model.catalog.content.ConvertedContainerAdmission;
import com.elfmcys.ysm.model.storage.ConvertedScope;
import com.elfmcys.ysm.model.storage.ConvertedSourceIndexStore;
import com.elfmcys.ysm.model.storage.ConvertedSourceIndex;
import com.elfmcys.ysm.model.storage.ConvertedObjectStore;
import com.elfmcys.ysm.model.resource.RuntimeContentStore;
import com.elfmcys.ysm.buffer.UniBuffer;
import java.util.Optional;
import com.elfmcys.ysm.network.session.SessionMode;

import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.catalog.source.ModelSourceKind;
import com.elfmcys.ysm.model.domain.CatalogRootIdentity;
import com.elfmcys.ysm.model.catalog.source.ModelSourceDiscovery;
import com.elfmcys.ysm.model.catalog.source.ModelSourceKey;
import com.elfmcys.ysm.model.storage.CacheRegion;
import com.elfmcys.ysm.model.storage.ContentStorageBinding;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.buffer.BufferStorage;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.container.AssetContainerConstant;
import com.elfmcys.ysm.format.container.AssetContainerReader;
import com.elfmcys.ysm.format.container.AssetContainerView;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.schema.model.ModelFileIdentityReader;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.session.client.ClientCatalogProjection;
import com.elfmcys.ysm.model.session.client.ClientCatalogSnapshot;
import com.elfmcys.ysm.model.catalog.content.CatalogContentBinding;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexEntry;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexSnapshot;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.HierarchyPath;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.domain.ModelScanReport;
import com.elfmcys.ysm.model.resource.client.remote.RemoteChunkFetcher;
import com.elfmcys.ysm.model.session.client.RemoteMetadataFetcher;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelStore;
import com.elfmcys.ysm.model.resource.client.ModelTextureLimit;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import com.elfmcys.ysm.testutil.SelectionCatalogFixture;
import com.elfmcys.ysm.model.session.client.state.ActivationFailure;
import com.elfmcys.ysm.model.session.client.state.ActivationSnapshot;
import com.elfmcys.ysm.model.session.client.state.PublicationEntry;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.util.BufferHash;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class RemoteCatalogActivationTest {
    @Test
    void namedIdentityRequiresExactLocalRepresentation() throws Exception {
        var manifest = Objects.requireNonNull(getClass().getResource("/assets/ysm/builtin/misc/1_alex/ysm.json"));
        var source = Path.of(manifest.toURI()).getParent();
        var namedSource = Files.createDirectories(temp.resolve("named-source"));
        try (var paths = Files.walk(source)) {
            for (var path : paths.toList()) {
                var destination = namedSource.resolve(source.relativize(path));
                if (Files.isDirectory(path))
                    Files.createDirectories(destination);
                else
                    Files.copy(path, destination);
            }
        }
        var declaration =
            com.google.gson.JsonParser.parseString(Files.readString(namedSource.resolve("ysm.json"))).getAsJsonObject();
        declaration.addProperty("owner", "fixture");
        declaration.addProperty("name", "named");
        Files.writeString(namedSource.resolve("ysm.json"), declaration.toString());
        final Path exact;
        try (var directory = new Directory(namedSource)) {
            exact = ModelParser.parse(directory, Files.createDirectories(temp.resolve("named-output")),
                DefaultAnimationFilter.keepAll());
        }
        var expected = indexEntry(exact).identity();
        var repacked = Files.copy(exact, temp.resolve("repacked.mxc"));
        var bytes = Files.readAllBytes(repacked);
        bytes[AssetContainerConstant.HEAD.length] ^= 1;
        final AssetContainerView view;
        try (var channel = FileChannel.open(exact)) {
            view = AssetContainerReader.read(channel);
        }
        var verification = view.getChunkInfo("verification");
        System.arraycopy(BufferHash.blake3(ArrayBuffer.borrow(bytes, 0, verification.offset())), 0, bytes,
            verification.offset(), 32);
        Files.write(repacked, bytes);
        var calls = new AtomicInteger();
        var fetcher = metadata(requested -> {
            calls.incrementAndGet();
            return CompletableFuture.failedFuture(AssetLoadException.access("exact remote representation unavailable"));
        });
        try (var owner = new RemoteCatalogActivation(
            () -> new CatalogIndexSnapshot(List.of(indexEntry(repacked)), List.of(), ModelScanReport.empty()),
            CatalogSnapshot.empty(), store(temp.resolve("named-miss")), fetcher, Runnable::run)) {
            assertTrue(activate(owner, publication(expected.modelId(), expected.containerId(), "named")).readyCatalog()
                .byModelId().isEmpty());
            assertEquals(1, calls.get());
        }
        try (var owner = new RemoteCatalogActivation(
            () -> new CatalogIndexSnapshot(List.of(indexEntry(exact)), List.of(), ModelScanReport.empty()),
            CatalogSnapshot.empty(), store(temp.resolve("named-exact")), fetcher, Runnable::run)) {
            assertTrue(
                activate(owner, publication(expected.modelId(), expected.containerId(), "named")).failures().isEmpty());
            assertEquals(1, calls.get());
        }
    }

    @Test
    void deviceRefusalStopsAtTheSelectedRepresentationAtEveryActivationLevel() throws Exception {
        var file = SelectionCatalogFixture.writeModel(temp.resolve("large"), null, 8193);
        var indexEntry = indexEntry(file);
        var wide = ManagedContainer.openIndexed(indexEntry);
        var id = wide.modelId();
        assertTrue(id.isHash());
        var healthy = new PublicationEntry(identity, new HierarchyPath("local:healthy"), CatalogAccess.PUBLIC, true);
        var wideRecord = record(wide, "local-source");
        var healthyRecord = record(content, "healthy");
        ModelTextureLimit.publish(8192);
        try (var metadata = wide.representation()) {
            for (var level : Level.values()) {
                var published = level == Level.ACTIVE_HASH || level == Level.INDEX_HASH
                    ? new ModelFileIdentity(id, hash(88)) : indexEntry.identity();
                var entry =
                    new PublicationEntry(published, new HierarchyPath("global:wide"), CatalogAccess.PUBLIC, true);
                var publication = new RemotePublicationSnapshot(List.of(entry, healthy), Set.of(), List.of(), Map.of());
                var active = level == Level.ACTIVE_EXACT || level == Level.ACTIVE_HASH
                    ? SelectionCatalogFixture.snapshot(wideRecord, healthyRecord)
                    : SelectionCatalogFixture.snapshot(healthyRecord);
                var local = level == Level.INDEX_EXACT || level == Level.INDEX_HASH
                    ? new CatalogIndexSnapshot(List.of(indexEntry), List.of(), ModelScanReport.empty())
                    : CatalogIndexSnapshot.empty();
                var cache = store(temp.resolve(level.name()));
                if (level == Level.CACHE)
                    try (var bytes = prefix(wide)) {
                        cache.commitMetadataPrefix(published, bytes).representation().close();
                    }
                var probes = new AtomicInteger();
                var fetches = new AtomicInteger();
                var store = new RemoteMetadataStore() {
                    public Optional<? extends ModelContent> probeMetadata(ModelFileIdentity key, String path)
                        throws IOException {
                        probes.incrementAndGet();
                        return cache.probeMetadata(key, path);
                    }

                    public ModelContent commitMetadataPrefix(ModelFileIdentity key, UniBuffer bytes, String path)
                        throws IOException {
                        return cache.commitMetadataPrefix(key, bytes, path);
                    }
                };
                try (var owner = new RemoteCatalogActivation(() -> local, active, store, metadata(key -> {
                    fetches.incrementAndGet();
                    assertEquals(published, key);
                    return CompletableFuture.completedFuture(prefix(wide));
                }), Runnable::run)) {
                    var result = activate(owner, publication);
                    assertTrue(result.failures().isEmpty(), level.name());
                    var projection = new ClientCatalogSnapshot(result.readyCatalog(), List.of(), publication);
                    var selected = projection.find(id).orElseThrow();
                    assertEquals("global:wide", selected.displayPath());
                    assertEquals(indexEntry.identity(), selected.displayRepresentation().identity());
                    assertTrue(projection.permitsRuntimeContent(id));
                    assertFalse(projection.permitsRendering(id));
                    assertTrue(projection.permitsRendering(healthy.modelId()));
                    ModelTextureLimit.publish(16384);
                    assertTrue(projection.permitsRendering(id));
                    ModelTextureLimit.publish(8192);
                    for (int tick = 0; tick < 20; tick++) {
                        assertFalse(projection.permitsRendering(id));
                        assertNull(owner.poll());
                    }
                    assertEquals(level == Level.CACHE || level == Level.SERVER ? 1 : 0, probes.get(), level.name());
                    assertEquals(level == Level.SERVER ? 1 : 0, fetches.get(), level.name());
                    if (level == Level.CACHE || level == Level.SERVER)
                        cache.probeMetadata(published).orElseThrow().representation().close();
                    if (selected.content() != wide)
                        selected.displayRepresentation().close();
                }
            }
        } finally {
            ModelTextureLimit.publish(0);
        }
    }

    private enum Level {
        ACTIVE_EXACT, INDEX_EXACT, ACTIVE_HASH, INDEX_HASH, CACHE, SERVER
    }

    @Test
    void lateActivationAndReadyReuseObserveCurrentPolicyAndDeviceWithoutAnotherFetch() throws Exception {
        var session = new ClientModelSession(SessionMode.AUTO, true, CatalogSnapshot::empty);
        session.onServerHello(ProtocolVersion.TRANSPORT_VERSION, false);
        session.commitAcceptedSession();
        var id = identity.modelId();
        var before = publication(id, identity.containerId(), "assigned");
        session.publishFull(before);
        var member = session.member(id);
        var after = new RemotePublicationSnapshot(
            List.of(new PublicationEntry(identity, before.entries().get(id).path(), CatalogAccess.AUTHORIZED, false)),
            Set.of(), List.of(), Map.of());
        var transfer = new CompletableFuture<BufferStorage>();
        var requests = new AtomicInteger();
        try (var owner = new RemoteCatalogActivation(CatalogIndexSnapshot::empty, CatalogSnapshot.empty(),
            store(temp.resolve("policy")), metadata(key -> {
                requests.incrementAndGet();
                return transfer;
            }), Runnable::run)) {
            owner.activate(session.activationSnapshot().orElseThrow());
            assertNull(owner.poll());
            session.publishPublication(after);
            owner.activate(session.activationSnapshot().orElseThrow());
            assertTrue(transfer.complete(prefix()));
            ModelTextureLimit.publish(1);
            session.publishActivation(finish(owner));
            var denied = new ClientCatalogSnapshot(session.catalog(), List.of(), after);
            var ready = denied.find(id).orElseThrow();
            assertTrue(ready.authorizationRequired());
            assertFalse(denied.permitsRuntimeContent(id));
            assertFalse(denied.permitsRendering(id));
            session.publishPublication(before);
            owner.activate(session.activationSnapshot().orElseThrow());
            session.publishActivation(finish(owner));
            var restored = new ClientCatalogSnapshot(session.catalog(), List.of(), before);
            assertFalse(restored.find(id).orElseThrow().authorizationRequired());
            assertSame(ready.content(), restored.find(id).orElseThrow().content());
            assertTrue(restored.permitsRuntimeContent(id));
            assertFalse(restored.permitsRendering(id));
            assertTrue(session.retryTransient(id).isEmpty());
            ModelTextureLimit.publish(0);
            assertTrue(restored.permitsRendering(id));
            assertEquals(1, requests.get());
            assertSame(member, session.member(id));
            session.close();
            assertTrue(session.activationSnapshot().isEmpty());
            var next = new ClientModelSession(SessionMode.AUTO, true, CatalogSnapshot::empty);
            next.onServerHello(ProtocolVersion.TRANSPORT_VERSION, false);
            next.commitAcceptedSession();
            next.publishFull(before);
            assertNotSame(member, next.member(id));
            assertTrue(next.catalog().byModelId().isEmpty());
            assertInstanceOf(ActivationSnapshot.Pending.class,
                next.activationSnapshot().orElseThrow().entries().get(id));
            next.close();
        } finally {
            session.close();
            ModelTextureLimit.publish(0);
        }
    }

    @Test
    void accessOnlyPublicationPreservesAcceptedMetadataAction() throws Exception {
        var beforeEntry =
            new PublicationEntry(identity, new HierarchyPath("local:restricted"), CatalogAccess.AUTHORIZED, true);
        var afterEntry = new PublicationEntry(identity, beforeEntry.path(), beforeEntry.access(), false);
        var before = new RemotePublicationSnapshot(List.of(beforeEntry), Set.of(), List.of(), Map.of());
        var after = new RemotePublicationSnapshot(List.of(afterEntry), Set.of(), List.of(), Map.of());
        var action = new CompletableFuture<Void>();
        var receives = new AtomicReference<RemoteMetadataFetcher.MetadataReceiver>();
        var attempts = new AtomicInteger();
        RemoteMetadataFetcher fetcher = (identities, receiver) -> {
            attempts.incrementAndGet();
            receives.set(receiver);
            return action;
        };
        try (var owner = new RemoteCatalogActivation(CatalogIndexSnapshot::empty, CatalogSnapshot.empty(),
            store(temp.resolve("access-only")), fetcher, Runnable::run)) {
            owner.activate(ActivationSnapshot.pending(before));
            assertNull(owner.poll());
            owner.activate(ActivationSnapshot.pending(after));
            assertFalse(action.isCancelled());
            assertEquals(1, attempts.get());
            try (var bytes = prefix()) {
                receives.get().accept(identity, bytes);
            }
            action.complete(null);
            var result = finish(owner);
            assertTrue(result.failures().isEmpty());
            var ready = assertInstanceOf(ActivationSnapshot.Ready.class, result.entries().get(identity.modelId()));
            assertFalse(ready.publication().runtimeContentAllowed());
            assertEquals(com.elfmcys.ysm.model.catalog.client.entry.ClientCatalogEntry.Origin.SERVER,
                new com.elfmcys.ysm.model.session.client.ClientCatalogSnapshot(
                    new CatalogSnapshot(Map.of(identity.modelId(), ready.record()), List.of(), ModelScanReport.empty()))
                    .find(identity.modelId()).orElseThrow().origin());
            assertEquals(identity, ready.record().binding().content().representation().identity());
        }
    }

    @TempDir
    static Path fixtureRoot;

    @TempDir
    Path temp;

    private static Path fixture;
    private static ModelFileIdentity identity;
    private static ManagedContainer content;

    @BeforeAll
    static void createFixture() throws Exception {
        var manifest = RemoteCatalogActivationTest.class.getResource("/assets/ysm/builtin/misc/1_alex/ysm.json");
        var source = Path.of(Objects.requireNonNull(manifest).toURI()).getParent();
        try (var vfs = new Directory(source)) {
            fixture = ModelParser.parse(vfs, Files.createDirectories(fixtureRoot.resolve("model")),
                DefaultAnimationFilter.keepAll());
        }
        try (var channel = FileChannel.open(fixture, StandardOpenOption.READ)) {
            identity = ModelFileIdentityReader.read(channel);
        }
        content = ManagedContainer.openIndexed(indexEntry(fixture));
    }

    @Test
    void remoteStartTransitionKeepsIntrinsicDefaultVisible() {
        var intrinsic = new CatalogRecord(new CatalogLocation(CatalogRootKind.BUILTIN, new ModelPath("default")),
            new CatalogContentBinding(identity.modelId(), content));
        var local =
            new CatalogSnapshot(Map.of(identity.modelId(), intrinsic), intrinsic, List.of(), ModelScanReport.empty());
        var session = new ClientModelSession(SessionMode.AUTO, true, () -> local);
        assertTrue(session.catalog().byModelId().isEmpty());
        var retained = session.catalog().intrinsicDefault();
        assertSame(intrinsic, retained);
        assertEquals(CatalogRootKind.BUILTIN, retained.location().rootKind());
        assertEquals(new ModelPath("default"), retained.location().path());
        assertSame(content, retained.binding().content());
    }

    @Test
    void activeAndLocalExactHitsSkipNetwork() throws Exception {
        var publication = publication(identity.modelId(), identity.containerId(), "remote");
        var fetches = new AtomicInteger();
        RemoteMetadataFetcher fetcher = metadata(requestedIdentity -> {
            fetches.incrementAndGet();
            return CompletableFuture.failedFuture(AssetLoadException.access("unexpected network fetch"));
        });
        var store = store(temp.resolve("active"));
        var activeRecord = record(content, "local");
        var active = new CatalogSnapshot(Map.of(identity.modelId(), activeRecord), List.of(), ModelScanReport.empty());
        var activeResult =
            activate(new RemoteCatalogActivation(CatalogIndexSnapshot::empty, active, store, fetcher, Runnable::run),
                publication);
        assertEquals(Set.of(identity.modelId()), activeResult.readyCatalog().byModelId().keySet());

        var index = new CatalogIndexSnapshot(List.of(indexEntry(fixture)), List.of(), ModelScanReport.empty());
        var localResult = activate(new RemoteCatalogActivation(() -> index, CatalogSnapshot.empty(),
            store(temp.resolve("local")), fetcher, Runnable::run), publication);
        assertEquals(Set.of(identity.modelId()), localResult.readyCatalog().byModelId().keySet());
        assertEquals(0, fetches.get());
    }

    @Test
    void sameModelLocalContainerSkipsNetworkAndPreservesBothIdentities() throws Exception {
        var localFile = repacked("same-model-local.mxc", (byte)'L');
        var sourceRoot = new CatalogRootIdentity(CatalogRootKind.MODELS, temp);
        var sourceKey =
            new ModelSourceKey(sourceRoot, new ModelPath("same-model-local.mxc"), ModelSourceKind.DIRECT_CONTAINER);
        var region =
            com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new CacheRegion(temp.resolve("local-cache")));
        var source = ModelSourceDiscovery.observe(sourceKey, localFile);
        var binding = ContentStorageBinding.local(region);
        var rawEntry = indexEntry(localFile);
        var localEntry = new CatalogIndexEntry(rawEntry.identity(), rawEntry.location(), rawEntry.backingFile(),
            binding, null, source);
        assertEquals(identity.modelId(), localEntry.modelId());
        assertNotEquals(identity.containerId(), localEntry.containerId());
        var fetches = new AtomicInteger();
        var result = activate(new RemoteCatalogActivation(
            () -> new CatalogIndexSnapshot(List.of(localEntry), List.of(), ModelScanReport.empty()),
            CatalogSnapshot.empty(), store(temp.resolve("same-model-local")), metadata(requestedIdentity -> {
                fetches.incrementAndGet();
                return CompletableFuture.failedFuture(AssetLoadException.access("local reuse must skip network"));
            }), Runnable::run),
            new RemotePublicationSnapshot(List.of(new PublicationEntry(identity,
                new HierarchyPath("global:published/path.mxc"), CatalogAccess.AUTHORIZED, false)), Set.of(), List.of(),
                Map.of()));

        var ready = assertInstanceOf(ActivationSnapshot.Ready.class, result.entries().get(identity.modelId()));
        assertEquals(identity, ready.publication().identity());
        assertEquals(localEntry.identity(), ready.record().binding().content().representation().identity());
        assertSame(binding, ready.record().binding().content().storageBinding());
        assertEquals("global:published/path.mxc", ready.record().location().value());
        assertEquals(source, ready.record().source());
        assertEquals("global:published/path.mxc", ready.record().entry().path().value());
        assertEquals(CatalogAccess.AUTHORIZED, ready.record().entry().access());
        assertEquals(com.elfmcys.ysm.model.catalog.client.entry.ClientCatalogEntry.Origin.MODELS,
            new ClientCatalogSnapshot(result.readyCatalog()).find(identity.modelId()).orElseThrow().origin());
        assertFalse(ready.publication().runtimeContentAllowed());
        assertEquals(0, fetches.get());
    }

    @Test
    void hashSubstitutionRevokesOnlyTheCorruptedConvertedInstanceOnConsumption() throws Exception {
        var requested = indexEntry(repacked("requested.mxc", (byte)'R')).identity();
        var path = new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("converted"));
        try (var region = new CacheRegion(temp.resolve("converted-region"))) {
            var scope = ConvertedScope.of(temp.resolve("data"), "activation");
            var indexes = new ConvertedSourceIndexStore(scope, region.cache());
            var old = produceConverted(region, scope, indexes, path, "models/first");
            var sibling = produceConverted(region, scope, indexes, path, "models/second");
            var binding = ContentStorageBinding.local(region).withConverted(old, indexes);
            var candidate = new CatalogIndexEntry(old.identity(), path, old.file(), binding, old, null);
            var index = new CatalogIndexSnapshot(List.of(candidate), List.of(), ModelScanReport.empty());
            try (var owner = new RemoteCatalogActivation(() -> index, CatalogSnapshot.empty(),
                store(temp.resolve("remote")), (ignored, receiver) -> {
                    throw new AssertionError("Local hash substitute must skip transport");
                }, Runnable::run)) {
                var state = activate(owner, publication(requested.modelId(), requested.containerId(), "published"));
                var local = state.readyCatalog().byModelId().get(requested.modelId()).binding().content();
                try (var representation = local.representation()) {
                    assertEquals(old.identity(), representation.identity());
                    assertNotEquals(requested, representation.identity());
                    var chunk = local.modelFile().getFileView().getAssetView().getChunkTable().values().stream()
                        .filter(value -> value.hash() != null && value.size() > 0).findFirst().orElseThrow();
                    var bytes = Files.readAllBytes(old.file());
                    bytes[chunk.offset()] ^= 1;
                    Files.write(old.file(), bytes);
                    var failures = new ArrayList<IOException>();
                    var runtime = new RuntimeContentStore(failures::add);
                    var exact = runtime.exact(local);
                    var error = assertThrows(AssetLoadException.class,
                        () -> exact.chunks().readStoredVerified(chunk, BufferType.ARRAY));
                    assertEquals(AssetLoadException.Reason.CONTENT, error.reason());
                    assertTrue(indexes.find(old.rawRelativePath()).isPresent());
                    runtime.tick();
                    assertTrue(indexes.find(old.rawRelativePath()).isEmpty());
                    assertEquals(sibling.location(), indexes.find(sibling.rawRelativePath()).orElseThrow().location());
                    assertEquals(1, failures.size());
                    assertTrue(failures.get(0).getMessage().contains(path.value()));
                    assertSame(error, failures.get(0).getCause());
                    assertTrue(Files.isRegularFile(old.file()));
                }
            }
        }
    }

    private static ConvertedSourceIndex produceConverted(CacheRegion region, ConvertedScope scope,
        ConvertedSourceIndexStore indexes, CatalogLocation location, String source) throws Exception {
        var objects = new ConvertedObjectStore(region.cache());
        try (var stage = objects.stage()) {
            stage.file().writeBytes(Files.readAllBytes(fixture));
            var stored = ConvertedContainerAdmission.commit(new RawCompileResult(identity.modelId(), stage.path()),
                location, stage);
            return indexes
                .publish(new ConvertedSourceIndex(stored.identity(), source, scope.version(), stored.location(),
                    stored.file(), java.util.Optional.empty(), java.util.List.of(), stored.metadataDigest()));
        }
    }

    @Test
    void exactLocalPrecedesActiveLocalWithAnotherContainer() throws Exception {
        var repacked = ManagedContainer.openIndexed(indexEntry(repacked("active-local.mxc", (byte)'A')));
        var active = new CatalogSnapshot(Map.of(identity.modelId(), record(repacked, "active")), List.of(),
            ModelScanReport.empty());
        var exact = indexEntry(fixture);
        var result = activate(new RemoteCatalogActivation(
            () -> new CatalogIndexSnapshot(List.of(exact), List.of(), ModelScanReport.empty()), active,
            store(temp.resolve("exact-before-active")), metadata(requestedIdentity -> {
                return CompletableFuture.failedFuture(AssetLoadException.access("exact local hit must skip network"));
            }), Runnable::run), publication(identity.modelId(), identity.containerId(), "remote"));

        var ready = assertInstanceOf(ActivationSnapshot.Ready.class, result.entries().get(identity.modelId()));
        assertEquals(identity, ready.record().binding().content().representation().identity());
    }

    @Test
    void activeLocalPrecedesOtherNonExactIndexCandidates() throws Exception {
        var activeContent = ManagedContainer.openIndexed(indexEntry(repacked("active-first.mxc", (byte)'A')));
        var indexed = indexEntry(repacked("indexed-second.mxc", (byte)'B'));
        var active = new CatalogSnapshot(Map.of(identity.modelId(), record(activeContent, "active")), List.of(),
            ModelScanReport.empty());
        var result = activate(new RemoteCatalogActivation(
            () -> new CatalogIndexSnapshot(List.of(indexed), List.of(), ModelScanReport.empty()), active,
            store(temp.resolve("active-before-index")), metadata(requestedIdentity -> {
                return CompletableFuture.failedFuture(AssetLoadException.access("active local hit must skip network"));
            }), Runnable::run), publication(identity.modelId(), identity.containerId(), "remote"));

        var ready = assertInstanceOf(ActivationSnapshot.Ready.class, result.entries().get(identity.modelId()));
        assertSame(activeContent, ready.record().binding().content());
    }

    @Test
    void cacheHitAndColdServerMissBothBecomeReady() throws Exception {
        var publication = publication(identity.modelId(), identity.containerId(), "remote");
        var cachedStore = store(temp.resolve("cached"));
        try (var prefix = prefix()) {
            cachedStore.commitMetadataPrefix(identity, prefix);
        }
        var cached = activate(new RemoteCatalogActivation(CatalogIndexSnapshot::empty, CatalogSnapshot.empty(),
            cachedStore, metadata(requestedIdentity -> {
                return CompletableFuture.failedFuture(AssetLoadException.access("cache hit must skip network"));
            }), Runnable::run), publication);
        assertTrue(cached.failures().isEmpty());

        var fetches = new AtomicInteger();
        var coldStore = store(temp.resolve("cold"));
        var cold = activate(new RemoteCatalogActivation(CatalogIndexSnapshot::empty, CatalogSnapshot.empty(), coldStore,
            metadata(requestedIdentity -> {
                fetches.incrementAndGet();
                return CompletableFuture.completedFuture(prefix());
            }), Runnable::run), publication);
        assertTrue(cold.failures().isEmpty());
        assertEquals(1, fetches.get());
        assertTrue(coldStore.probeMetadata(identity).isPresent());
    }

    @Test
    void nonExactRemoteCacheIsNeverReusedByModelId() throws Exception {
        var repackedContent = ManagedContainer.openIndexed(indexEntry(repacked("server-exact.mxc", (byte)'S')));
        var requested = repackedContent.representation().identity();
        var store = store(temp.resolve("remote-non-exact"));
        try (var cachedPrefix = prefix()) {
            store.commitMetadataPrefix(identity, cachedPrefix);
        }
        var fetches = new AtomicInteger();
        var result = activate(new RemoteCatalogActivation(CatalogIndexSnapshot::empty, CatalogSnapshot.empty(), store,
            metadata(ignored -> {
                fetches.incrementAndGet();
                return CompletableFuture.completedFuture(prefix(repackedContent));
            }), Runnable::run), publication(requested.modelId(), requested.containerId(), "remote"));

        var ready = assertInstanceOf(ActivationSnapshot.Ready.class, result.entries().get(requested.modelId()));
        assertEquals(requested, ready.record().binding().content().representation().identity());
        assertEquals(1, fetches.get());
    }

    @Test
    void invalidLocalCandidateFallsThroughToTheNextStableCandidate() throws Exception {
        var broken = temp.resolve("broken.mxc");
        Files.copy(fixture, broken);
        var bytes = Files.readAllBytes(broken);
        bytes[bytes.length - 1] ^= 1;
        Files.write(broken, bytes);
        var valid = Files.copy(fixture, temp.resolve("valid-after-broken.mxc"));
        var index = new CatalogIndexSnapshot(List.of(indexEntry(broken), indexEntry(valid)), List.of(),
            ModelScanReport.empty());
        var fetches = new AtomicInteger();
        var result = activate(new RemoteCatalogActivation(() -> index, CatalogSnapshot.empty(),
            store(temp.resolve("fallback")), metadata(requestedIdentity -> {
                fetches.incrementAndGet();
                return CompletableFuture
                    .failedFuture(AssetLoadException.access("second local candidate must skip network"));
            }), Runnable::run), publication(identity.modelId(), identity.containerId(), "remote"));

        assertTrue(result.failures().isEmpty());
        assertEquals(0, fetches.get());
    }

    @Test
    void workerUsesTheIndexPublishedAtAdmission() throws Exception {
        var queue = new ArrayDeque<Runnable>();
        var index = new AtomicReference<>(CatalogIndexSnapshot.empty());
        var fetches = new AtomicInteger();
        var owner = new RemoteCatalogActivation(index::get, CatalogSnapshot.empty(),
            store(temp.resolve("latest-index")), metadata(requestedIdentity -> {
                fetches.incrementAndGet();
                return CompletableFuture.failedFuture(AssetLoadException.access("local hit must skip network"));
            }), queue::add);
        index.set(new CatalogIndexSnapshot(List.of(indexEntry(fixture)), List.of(), ModelScanReport.empty()));
        owner.activate(ActivationSnapshot.pending(publication(identity.modelId(), identity.containerId(), "remote")));
        index.set(CatalogIndexSnapshot.empty());
        queue.remove().run();

        assertTrue(finish(owner).failures().isEmpty());
        assertEquals(0, fetches.get());
        owner.close();
    }

    @Test
    void closeRejectsPendingCompletionAndFreshOwnerStartsClean() throws Exception {
        var queue = new ArrayDeque<Runnable>();
        var publication = publication(identity.modelId(), identity.containerId(), "remote");
        var staleOwner = new RemoteCatalogActivation(CatalogIndexSnapshot::empty, CatalogSnapshot.empty(),
            store(temp.resolve("stale-owner")),
            metadata(requestedIdentity -> CompletableFuture.completedFuture(prefix())), queue::add);
        staleOwner.activate(ActivationSnapshot.pending(publication));

        staleOwner.close();
        queue.remove().run();

        assertNull(staleOwner.poll());
        var fresh = new RemoteCatalogActivation(
            () -> new CatalogIndexSnapshot(List.of(indexEntry(fixture)), List.of(), ModelScanReport.empty()),
            CatalogSnapshot.empty(), store(temp.resolve("fresh-owner")), metadata(requestedIdentity -> {
                return CompletableFuture.failedFuture(AssetLoadException.access("fresh local hit must skip network"));
            }), Runnable::run);
        assertTrue(activate(fresh, publication).failures().isEmpty());
        fresh.close();
    }

    @Test
    void retiringDuringAndAfterProbeDisposesTheExclusiveCandidate() throws Exception {
        for (var closeInsideProbe : List.of(true, false)) {
            var candidate = ManagedContainer.openIndexed(indexEntry(fixture));
            var owner = new AtomicReference<RemoteCatalogActivation>();
            RemoteMetadataStore metadata = new RemoteMetadataStore() {
                public Optional<ManagedContainer> probeMetadata(ModelFileIdentity requested, String modelPath) {
                    if (closeInsideProbe)
                        owner.get().close();
                    return Optional.of(candidate);
                }

                public ManagedContainer commitMetadataPrefix(ModelFileIdentity requested, UniBuffer prefix,
                    String modelPath) {
                    throw new AssertionError("A local metadata hit must skip transfer");
                }
            };
            var workers = new ArrayDeque<Runnable>();
            try (var activation = new RemoteCatalogActivation(CatalogIndexSnapshot::empty, CatalogSnapshot.empty(),
                metadata, (ids, receiver) -> {
                    throw new AssertionError("A local metadata hit must skip transport");
                }, workers::add)) {
                owner.set(activation);
                activation.activate(
                    ActivationSnapshot.pending(publication(identity.modelId(), identity.containerId(), "late")));
                workers.remove().run();
                if (!closeInsideProbe) {
                    assertTrue(candidate.representation().metadataPrefix().isPresent());
                    activation.close();
                }
                assertThrows(IllegalStateException.class, () -> candidate.representation().metadataPrefix());
                assertNull(activation.poll());
            }
        }
    }

    @Test
    void closeDuringMetadataFetchCannotPublishIntoThePersistentStore() throws Exception {
        var root = temp.resolve("close-during-fetch");
        var store = store(root);
        var fetched = new CompletableFuture<BufferStorage>();
        var owner = new RemoteCatalogActivation(CatalogIndexSnapshot::empty, CatalogSnapshot.empty(), store,
            metadata(requestedIdentity -> fetched), Runnable::run);
        owner.activate(ActivationSnapshot.pending(publication(identity.modelId(), identity.containerId(), "stale")));
        try {
            assertNull(owner.poll());
            store.close();
            owner.close();
            assertTrue(fetched.isCancelled());
            assertNull(owner.poll());
            try (var reopened = store(root)) {
                assertTrue(reopened.probeMetadata(identity).isEmpty());
            }
        } finally {
            owner.close();
        }
    }

    @Test
    void networkTerminalPrecedesTheSingleDependentWorkerAdmission() throws Exception {
        var workers = new ArrayDeque<Runnable>();
        var metadata = new CompletableFuture<BufferStorage>();
        var owner = new RemoteCatalogActivation(CatalogIndexSnapshot::empty, CatalogSnapshot.empty(),
            store(temp.resolve("terminal-before-admission")), metadata(ignored -> metadata), workers::add);

        owner.activate(ActivationSnapshot.pending(publication(identity.modelId(), identity.containerId(), "remote")));
        assertEquals(1, workers.size());
        workers.remove().run();
        assertTrue(workers.isEmpty(), "pending network input must not consume model-worker admission");
        assertNull(owner.poll());

        metadata.complete(prefix());
        assertNull(owner.poll());
        assertEquals(1, workers.size(), "terminal metadata admits exactly one dependent worker task");
        workers.remove().run();

        assertTrue(finish(owner).failures().isEmpty());
        assertTrue(workers.isEmpty());
        owner.close();
    }

    @Test
    void metadataActionFailureStopsUnstartedChildrenAndFailsTheWholeParent() throws Exception {
        var first = new PublicationEntry(new ModelFileIdentity(ModelId.fromHash(hash(40)), hash(50)),
            new HierarchyPath("local:first"), CatalogAccess.PUBLIC, true);
        var second = new PublicationEntry(new ModelFileIdentity(ModelId.fromHash(hash(41)), hash(51)),
            new HierarchyPath("local:second"), CatalogAccess.PUBLIC, true);
        var publication = new RemotePublicationSnapshot(List.of(first, second), Set.of(), List.of(), Map.of());
        var transfers = new ConcurrentHashMap<ModelFileIdentity, CompletableFuture<BufferStorage>>();
        try (var owner = new RemoteCatalogActivation(CatalogIndexSnapshot::empty, CatalogSnapshot.empty(),
            store(temp.resolve("failed")), metadata(requestedIdentity -> {
                var transfer = new CompletableFuture<BufferStorage>();
                transfers.put(requestedIdentity, transfer);
                return transfer;
            }), Runnable::run)) {
            owner.activate(ActivationSnapshot.pending(publication));
            assertNull(owner.poll());
            assertEquals(1, transfers.size(), "framing children start sequentially under one metadata action");
            transfers.values()
                .forEach(transfer -> transfer.completeExceptionally(AssetLoadException.access("offline")));
            var result = finish(owner);
            assertEquals(2, result.failures().size());
            assertTrue(result.readyCatalog().byModelId().isEmpty());
            assertTrue(result.failures().stream()
                .allMatch(value -> value.failure().kind() == ActivationFailure.Kind.TRANSIENT_ACCESS));
        }
    }

    @Test
    void replacementClosesOldTupleOwnerAndRejectsItsCompletion() throws Exception {
        var queue = new ArrayDeque<Runnable>();
        var activeRecord = record(content, "active");
        var active = new CatalogSnapshot(Map.of(identity.modelId(), activeRecord), List.of(), ModelScanReport.empty());
        var owner = new RemoteCatalogActivation(CatalogIndexSnapshot::empty, active, store(temp.resolve("replace")),
            metadata(requestedIdentity -> {
                return CompletableFuture.failedFuture(AssetLoadException.access("active hit must skip network"));
            }), queue::add);
        var before = publication(identity.modelId(), identity.containerId(), "before");
        var after = publication(identity.modelId(), identity.containerId(), "after");

        owner.activate(ActivationSnapshot.pending(before));
        owner.activate(ActivationSnapshot.pending(after));
        while (!queue.isEmpty()) {
            queue.remove().run();
        }

        var ready = finish(owner);
        assertNull(owner.poll());
        assertEquals(new HierarchyPath("local:after"), ready.entries().get(identity.modelId()).publication().path());
        assertTrue(ready.failures().isEmpty());
        owner.close();
    }

    @Test
    void publicationSupersessionRestartsUnchangedPendingMetadataOwners() throws Exception {
        var unchanged =
            new PublicationEntry(identity, new HierarchyPath("local:unchanged"), CatalogAccess.PUBLIC, true);
        var removed = new PublicationEntry(new ModelFileIdentity(ModelId.fromHash(hash(70)), hash(71)),
            new HierarchyPath("local:removed"), CatalogAccess.PUBLIC, true);
        var before = new RemotePublicationSnapshot(List.of(unchanged, removed), Set.of(), List.of(), Map.of());
        var after = new RemotePublicationSnapshot(List.of(unchanged), Set.of(), List.of(), Map.of());
        var firstAction = new CompletableFuture<Void>();
        var attempts = new AtomicInteger();
        RemoteMetadataFetcher fetcher = (identities, receiver) -> {
            if (attempts.incrementAndGet() == 1) {
                return firstAction;
            }
            assertEquals(List.of(identity), identities);
            try (var bytes = prefix()) {
                receiver.accept(identity, bytes);
                return CompletableFuture.completedFuture(null);
            } catch (Exception failure) {
                return CompletableFuture.failedFuture(failure);
            }
        };
        var owner = new RemoteCatalogActivation(CatalogIndexSnapshot::empty, CatalogSnapshot.empty(),
            store(temp.resolve("superseded")), fetcher, Runnable::run);

        owner.activate(ActivationSnapshot.pending(before));
        assertNull(owner.poll());
        owner.activate(ActivationSnapshot.pending(after));
        assertNull(owner.poll());

        assertTrue(firstAction.isCancelled());
        assertEquals(2, attempts.get());
        assertTrue(finish(owner).failures().isEmpty());
        assertNull(owner.poll());
        owner.close();
    }

    @Test
    void explicitTransientRetryCreatesANewTupleOwner() throws Exception {
        var attempts = new AtomicInteger();
        var publication = publication(identity.modelId(), identity.containerId(), "retry");
        var owner = new RemoteCatalogActivation(CatalogIndexSnapshot::empty, CatalogSnapshot.empty(),
            store(temp.resolve("retry")), metadata(requestedIdentity -> {
                if (attempts.incrementAndGet() == 1) {
                    return CompletableFuture.failedFuture(AssetLoadException.access("offline"));
                }
                return CompletableFuture.completedFuture(prefix());
            }), Runnable::run);

        var failed = activate(owner, publication);
        assertEquals(1, failed.failures().size());
        var ready = activate(owner, publication);

        assertTrue(ready.failures().isEmpty());
        assertEquals(2, attempts.get());
        owner.close();
    }

    private static ActivationSnapshot activate(RemoteCatalogActivation owner, RemotePublicationSnapshot publication) {
        owner.activate(ActivationSnapshot.pending(publication));
        return finish(owner);
    }

    private static ActivationSnapshot finish(RemoteCatalogActivation owner) {
        for (int stage = 0; stage < 4; stage++) {
            var result = owner.poll();
            if (result != null)
                return result;
        }
        throw new AssertionError("Synchronous activation did not reach publication");
    }

    private static RemoteModelStore store(Path root) throws IOException {
        return com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new RemoteModelStore(root));
    }

    private static BufferStorage prefix() {
        return prefix(content);
    }

    private static BufferStorage prefix(ManagedContainer source) {
        return source.representation().metadataPrefix().orElseThrow().copy();
    }

    private static RemoteMetadataFetcher
        metadata(Function<ModelFileIdentity, CompletableFuture<BufferStorage>> fetcher) {
        return (identities, receiver) -> {
            var result = new CompletableFuture<Void>();
            var current = new AtomicReference<CompletableFuture<BufferStorage>>();
            class Sequence {
                private int next;

                private void start() {
                    if (result.isDone())
                        return;
                    if (next == identities.size()) {
                        result.complete(null);
                        return;
                    }
                    var identity = identities.get(next++);
                    var transfer = fetcher.apply(identity);
                    current.set(transfer);
                    transfer.whenComplete((bytes, failure) -> {
                        if (failure != null) {
                            result.completeExceptionally(failure);
                            return;
                        }
                        try (bytes) {
                            receiver.accept(identity, bytes);
                            start();
                        } catch (Exception rejected) {
                            result.completeExceptionally(rejected);
                        }
                    });
                }
            }
            result.whenComplete((ignored, failure) -> {
                if (result.isCancelled()) {
                    var transfer = current.get();
                    if (transfer != null)
                        transfer.cancel(false);
                }
            });
            new Sequence().start();
            return result;
        };
    }

    private static RemoteChunkFetcher chunks(ManagedContainer source, AtomicInteger fetches) {
        return (requestedIdentity, chunks, receiver) -> {
            fetches.incrementAndGet();
            try {
                for (var chunk : chunks) {
                    {
                        var bytes = source.chunks().readStoredVerified(chunk, BufferType.ARRAY);
                        receiver.accept(chunk, bytes);
                    }
                }
                return CompletableFuture.completedFuture(null);
            } catch (Exception error) {
                return CompletableFuture.failedFuture(error);
            }
        };
    }

    private static CatalogIndexEntry indexEntry(Path file) {
        final ModelFileIdentity fileIdentity;
        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            fileIdentity = ModelFileIdentityReader.read(channel);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
        return new CatalogIndexEntry(fileIdentity, new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("local")),
            file);
    }

    private Path repacked(String name, byte summaryMarker) throws Exception {
        var target = Files.copy(fixture, temp.resolve(name));
        var bytes = Files.readAllBytes(target);
        var summaryOffset = AssetContainerConstant.HEAD.length;
        if (bytes[summaryOffset] == 0) {
            throw new AssertionError("Fixture must contain a non-empty container summary");
        }
        bytes[summaryOffset] = bytes[summaryOffset] == summaryMarker ? (byte)(summaryMarker ^ 1) : summaryMarker;
        final AssetContainerView view;
        try (var channel = FileChannel.open(fixture, StandardOpenOption.READ)) {
            view = AssetContainerReader.read(channel);
        }
        var verification =
            view.getChunkInfo(com.elfmcys.ysm.format.container.AssetContainerConstant.VERIFICATION_CHUNK_TYPE);
        var containerHash = BufferHash.blake3(ArrayBuffer.borrow(bytes, 0, verification.offset()));
        System.arraycopy(containerHash, 0, bytes, verification.offset(), containerHash.length);
        Files.write(target, bytes);
        return target;
    }

    private static CatalogRecord record(ManagedContainer content, String path) {
        return new CatalogRecord(new CatalogLocation(CatalogRootKind.MODELS, new ModelPath(path)),
            new CatalogContentBinding(content.modelId(), content));
    }

    private static RemotePublicationSnapshot publication(ModelId modelId, Hash256 containerId, String path) {
        return new RemotePublicationSnapshot(List.of(new PublicationEntry(new ModelFileIdentity(modelId, containerId),
            new HierarchyPath("local:" + path), CatalogAccess.PUBLIC, true)), Set.of(), List.of(), Map.of());
    }

    private static Hash256 hash(int marker) {
        var bytes = new byte[Hash256.SIZE];
        bytes[0] = (byte)marker;
        return new Hash256(bytes);
    }
}
