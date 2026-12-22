package com.elfmcys.ysm.model.session.client;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.model.catalog.ReloadableModelCatalog;

import com.elfmcys.ysm.model.catalog.client.entry.ClientCatalogEntry;
import com.elfmcys.ysm.model.catalog.client.entry.ClientFailedCatalogEntry;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogIndexSnapshot;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.domain.ModelPackDescriptor;

import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind;
import com.elfmcys.ysm.util.ModelIdUtil;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

/**
 * Client-side presentation adapter over its main-thread Catalog owner.
 *
 * <p>
 * Execution: current projection reads use the client owner or the published animation/GUI read window. The local index
 * also serves cross-frame activation workers and retains independent publication.
 *
 * <p>
 * Seam: consumes [shared-fact windows](docs/architecture/integration/overview.md#共享事实读写窗口).
 */
public final class ClientCatalogProjection implements AutoCloseable {
    private final ReloadableModelCatalog owner;

    private ClientCatalogSnapshot catalog = ClientCatalogSnapshot.empty();
    private ClientModelSession session;
    private final Map<ModelId, ClientModelSession.MemberIncarnation> localMembers = new LinkedHashMap<>();
    private Consumer<CatalogChange> listener = ignored -> {
    };

    public ClientCatalogProjection(ReloadableModelCatalog owner) {
        this.owner = Objects.requireNonNull(owner, "owner");
    }

    public void setListener(Consumer<CatalogChange> listener) {
        this.listener = Objects.requireNonNull(listener, "listener");
    }

    public CompletableFuture<LocalCatalogState> initialize() {
        return CompletableFuture.completedFuture(localState());
    }

    public ClientCatalogSnapshot snapshot() {
        return catalog;
    }

    public com.elfmcys.ysm.model.catalog.CatalogScanProgress scanProgress() {
        return owner.scanProgress();
    }

    public LocalCatalogState localState() {
        var local = owner.currentCandidate();
        return new LocalCatalogState(local.index(), local.snapshot());
    }

    public boolean contains(ModelId modelId) {
        return snapshot().catalog().byModelId().containsKey(modelId);
    }

    public Optional<String> findRenderTarget(ModelId modelId, RenderTargetKind kind, ResourceLocation entityType) {
        return findRenderTarget(PublishedModelId.model(modelId), kind, entityType);
    }

    public Optional<String> findRenderTarget(PublishedModelId modelId, RenderTargetKind kind,
        ResourceLocation entityType) {
        var entry = snapshot().find(modelId).orElse(null);
        if (entry == null) {
            return Optional.empty();
        }
        for (var target : entry.displayRepresentation().view().getRenderTargets()) {
            if (target.kind() == kind && !target.getTextureNames().isEmpty()
                && ModelIdUtil.getEntityIdMatch(target.matches().toArray(String[]::new)).contains(entityType)) {
                return Optional.of(target.id());
            }
        }
        return Optional.empty();
    }

    public Optional<PublishedModelId> resolvePath(String path) {
        return com.elfmcys.ysm.model.catalog.source.ModelSelector.resolve(path, snapshot().catalog().byLocation())
            .found();
    }

    public String displayPath(ModelId modelId) {
        return snapshot().find(modelId).map(ClientCatalogEntry::displayPath).orElse(modelId.toString());
    }

    public String displayPath(PublishedModelId modelId) {
        return modelId instanceof PublishedModelId.Model model ? displayPath(model.hash()) : "default";
    }

    public CatalogIndexSnapshot localIndex() {
        return owner.index();
    }

    public ClientModelSession.MemberIncarnation member(ModelId id) {
        if (usesLocalCatalog(session))
            return localMembers.get(id);
        return session.member(id);
    }

    public long previewReload() {
        return owner.reloadGeneration();
    }

    /** Adopts the current scope or a remote publication in the client write window. Null denotes the main menu. */
    public void adopt(@Nullable ClientModelSession nextSession) {
        if (usesLocalCatalog(nextSession)) {
            adoptLocalPublication(nextSession);
            return;
        }
        retireLocalMembers();
        session = nextSession;
        var activation = nextSession.activationSnapshot().orElse(null);
        var failed = activation == null ? List.<ClientFailedCatalogEntry>of()
            : activation.failures().stream().map(value -> new ClientFailedCatalogEntry(value.publication().modelId(),
                value.publication().path(), value.publication().access(), value.failure().message())).toList();
        publish(new ClientCatalogSnapshot(nextSession.catalog(), failed, nextSession.remoteSnapshot().orElse(null)));
    }

    /** Adopts a process catalog publication after the client catalog tick. */
    public void adoptLocalPublication() {
        if (usesLocalCatalog(session))
            adoptLocalPublication(session);
    }

    /** Invalidate page observations without retiring members, rebuilding content or touching remote activation. */
    public void textureLimitChanged() {
        publish(catalog.refreshPresentation());
    }

    private static boolean usesLocalCatalog(@Nullable ClientModelSession session) {
        return session == null || session.state() == ClientModelSession.State.LOCAL;
    }

    private void adoptLocalPublication(@Nullable ClientModelSession nextSession) {
        var previous = catalog.catalog();
        var published = owner.current();
        if (session != nextSession) {
            retireLocalMembers();
            session = nextSession;
        } else if (previous == published) {
            return;
        }
        localMembers.entrySet().removeIf(entry -> {
            var old = previous.byModelId().get(entry.getKey());
            var next = published.byModelId().get(entry.getKey());
            if (old != null && next != null && old.binding().content() == next.binding().content())
                return false;
            entry.getValue().retire();
            return true;
        });
        published.byModelId().keySet()
            .forEach(id -> localMembers.computeIfAbsent(id, ignored -> new ClientModelSession.MemberIncarnation()));
        if (previous != published)
            publish(new ClientCatalogSnapshot(published));
    }

    private void publish(ClientCatalogSnapshot next) {
        var previous = catalog;
        catalog = next;
        try {
            listener.accept(new CatalogChange(previous, next));
        } catch (Throwable failure) {
            YesSteveModel.LOGGER.error("Client catalog observer failed after publication", failure);
        }
    }

    @Override
    public void close() {
        retireLocalMembers();
        session = null;
        catalog = ClientCatalogSnapshot.empty();
    }

    private void retireLocalMembers() {
        localMembers.values().forEach(ClientModelSession.MemberIncarnation::retire);
        localMembers.clear();
    }

    public record LocalCatalogState(CatalogIndexSnapshot index, CatalogSnapshot snapshot) {
        public LocalCatalogState {
            Objects.requireNonNull(index, "index");
            Objects.requireNonNull(snapshot, "snapshot");
        }

        public Map<ModelId, ManagedContainer> models() {
            var result = new LinkedHashMap<ModelId, ManagedContainer>();
            snapshot.byModelId()
                .forEach((modelId, record) -> result.put(modelId, (ManagedContainer)record.binding().content()));
            return Map.copyOf(result);
        }

        public List<ModelPackDescriptor> packs() {
            return snapshot.packs();
        }
    }

    public record CatalogChange(ClientCatalogSnapshot previous, ClientCatalogSnapshot current) {
    }
}
