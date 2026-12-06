package com.elfmcys.ysm.model.catalog;

import com.elfmcys.ysm.model.session.client.ClientModelSession;
import com.elfmcys.ysm.model.session.client.state.ActivationSnapshot;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import com.elfmcys.ysm.network.session.SessionMode;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.schema.model.ModelFileIdentityReader;
import com.elfmcys.ysm.model.session.client.ClientCatalogProjection;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexEntry;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexSnapshot;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.catalog.source.ModelCatalogSource;
import com.elfmcys.ysm.model.catalog.source.ModelSourceResolver;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.ConvertedObjectStore;
import com.elfmcys.ysm.model.storage.ConvertedScope;
import com.elfmcys.ysm.model.storage.ConvertedSourceIndexStore;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Test-only composition of the process catalog and its owner tick. */
public final class ClientCatalogScenarioHarness implements AutoCloseable {
    private final Path sourceRoot;
    private final AtomicSharedCache cache;
    private final ReloadableModelCatalog catalog;
    private final ClientCatalogProjection manager;

    private ClientModelSession remote;

    public ClientModelSession beginRemote() {
        remote = new ClientModelSession(SessionMode.AUTO, true, catalog::current);
        remote.onServerHello(ProtocolVersion.CURRENT, false);
        remote.commitAcceptedSession();
        manager.adopt(remote);
        return remote;
    }

    public void publishSession(ActivationSnapshot activation) {
        if (remote == null)
            beginRemote();
        remote.publishFull(activation.publication());
        remote.publishActivation(activation);
        manager.adopt(remote);
    }

    public void endRemote() {
        remote.close();
        remote = null;
        manager.adopt(null);
    }

    public static ClientCatalogScenarioHarness open(Path root, Path intrinsicDefault, List<Path> initialSources)
        throws Exception {
        return new ClientCatalogScenarioHarness(root, intrinsicDefault, initialSources);
    }

    private ClientCatalogScenarioHarness(Path root, Path intrinsicDefaultFile, List<Path> initialSources)
        throws Exception {
        sourceRoot = Files.createDirectories(root.resolve("sources"));
        for (var index = 0; index < initialSources.size(); index++) {
            Files.copy(initialSources.get(index), sourceRoot.resolve("initial-" + index + ".mxc"),
                StandardCopyOption.REPLACE_EXISTING);
        }

        var cacheRoot = root.resolve("cache");
        cache = new AtomicSharedCache(cacheRoot);
        ReloadableModelCatalog openedCatalog = null;
        ClientCatalogProjection openedManager = null;
        try {
            var scope = ConvertedScope.of(root, "remote-publication-scenario");
            var resolver = new ModelSourceResolver(new RawModelImporter(DefaultAnimationFilter.keepAll()),
                new ConvertedSourceIndexStore(scope, cache), new ConvertedObjectStore(cache));
            var defaultIdentity = identity(intrinsicDefaultFile);
            var defaultLocation = new CatalogLocation(CatalogRootKind.BUILTIN, new ModelPath("default"));
            var intrinsicDefault = ManagedContainer
                .openIndexed(new CatalogIndexEntry(defaultIdentity, defaultLocation, intrinsicDefaultFile));
            var reconciler =
                new CatalogReconciler(List.of(new ModelCatalogSource(CatalogRootKind.MODELS, sourceRoot, false)),
                    resolver, Set.of(defaultIdentity.modelId()), intrinsicDefault, CatalogIndexSnapshot.empty());
            catalog = new ReloadableModelCatalog(reconciler, reconciler.materializeBuiltins());
            openedCatalog = catalog;
            manager = new ClientCatalogProjection(catalog);
            openedManager = manager;
            manager.adopt(null);
            catalog.activate();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (catalog.busy() && System.nanoTime() < deadline) {
                tickCatalog();
                Thread.sleep(1);
            }
            if (catalog.busy())
                throw new IllegalStateException("Catalog activation did not finish");
        } catch (Exception | Error failure) {
            try (cache; var failedCatalog = openedCatalog; var failedManager = openedManager) {
                throw failure;
            }
        }
    }

    public ClientCatalogProjection manager() {
        return manager;
    }

    public void addSource(Path source, String name) throws Exception {
        Files.copy(source, sourceRoot.resolve(name), StandardCopyOption.REPLACE_EXISTING);
    }

    public CompletableFuture<ReloadResult> reload() throws Exception {
        var result = catalog.reload();
        finish(result);
        return result;
    }

    private void finish(CompletableFuture<ReloadResult> result) throws Exception {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!result.isDone() && System.nanoTime() < deadline) {
            tickCatalog();
            Thread.onSpinWait();
        }
        result.get(1, TimeUnit.SECONDS);
    }

    private void tickCatalog() {
        catalog.tick();
        manager.adoptLocalPublication();
    }

    private static ModelFileIdentity identity(Path file) throws Exception {
        try (var channel = FileChannel.open(file, StandardOpenOption.READ)) {
            return ModelFileIdentityReader.read(channel);
        }
    }

    @Override
    public void close() {
        try {
            manager.close();
        } finally {
            try {
                catalog.close();
            } finally {
                cache.close();
            }
        }
    }
}
