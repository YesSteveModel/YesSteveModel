package com.elfmcys.ysm.model.session.client;

import java.util.function.Supplier;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.session.client.state.ActivationFailure;
import com.elfmcys.ysm.model.session.client.state.ActivationSnapshot;
import com.elfmcys.ysm.model.session.client.state.RemotePublicationSnapshot;
import com.elfmcys.ysm.network.protocol.ProtocolVersion;
import com.elfmcys.ysm.network.protocol.NegotiatedSessionPolicy;
import com.elfmcys.ysm.network.protocol.PlayerStateReportPolicy;
import com.elfmcys.ysm.network.session.SessionMode;
import com.elfmcys.ysm.version.VersionCompatibility;
import org.jetbrains.annotations.Nullable;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Owns business admission, remote publication and content activation for one connection chosen by the adapter.
 *
 * <p>
 * <b>Invariant:</b> ACTIVE means that remote authority exists; individual content can remain Pending or Failed. Catalog
 * queries expose Ready content plus the intrinsic default. Publication, activation and render-target installation are
 * separate transitions.
 *
 * <p>
 * <b>Execution:</b> The client main thread owns writes. Frame readers borrow state until their join. The adapter must
 * reject a retired connection before calling them; this object has no Minecraft connection identity. Previously
 * returned immutable snapshots remain values after replacement or close.
 *
 * <p>
 * <b>Seam:</b> [remote publication and activation](docs/architecture/model-management/sessions/overview.md#目录权威与内容激活).
 */
public final class ClientModelSession {
    private final Supplier<CatalogSnapshot> localCatalog;
    private final CatalogSnapshot intrinsicDefault;
    private final boolean explicitLocal;
    private State state;
    private RemotePublicationSnapshot remote;
    private ActivationSnapshot activation;
    private @Nullable Map<ModelId, Boolean> declinedPermissions;
    private boolean declinedPermissionsRetired;
    private String offeredTransportVersion;
    private Boolean offeredSyncRoaming;
    private NegotiatedSessionPolicy businessPolicy;
    private boolean canSwitchModel = true;
    private boolean declined;
    private final LinkedHashMap<ModelFileIdentity, PreviewRevision> previews = new LinkedHashMap<>();
    // Only connection-governed uses are indexed, so every registration shares the session's permission source.
    private final Map<ModelId, Set<WorldModelUse>> worldModelUses = new HashMap<>();

    private final ConcurrentLinkedQueue<PreviewRevision> absentPreviews = new ConcurrentLinkedQueue<>();

    public ClientModelSession(SessionMode requestedMode, boolean channelPresent,
        Supplier<CatalogSnapshot> localCatalog) {
        Objects.requireNonNull(localCatalog, "localCatalog");
        explicitLocal = requestedMode == SessionMode.LOCAL;
        state = explicitLocal || !channelPresent ? State.LOCAL : State.NEGOTIATING;
        this.localCatalog = localCatalog;
        intrinsicDefault = localCatalog.get().intrinsicDefaultOnly();
    }

    public State state() {
        return state;
    }

    public Optional<Response> onServerHello(String transportVersion, boolean syncRoaming) {
        if (state == State.CLOSED) {
            return Optional.empty();
        }
        if (explicitLocal) {
            if (declined || declinedPermissionsRetired) {
                return Optional.empty();
            }
            declined = true;
            return Optional.of(new Response(false));
        }
        if (!VersionCompatibility.isCompatible(ProtocolVersion.TRANSPORT_VERSION, transportVersion, String::equals)) {
            failProtocol();
            return Optional.empty();
        }
        if (offeredTransportVersion != null
            && (!offeredTransportVersion.equals(transportVersion) || offeredSyncRoaming != syncRoaming)) {
            failProtocol();
            return Optional.empty();
        }
        if (state != State.NEGOTIATING) {
            return Optional.empty();
        }
        if (offeredTransportVersion == null) {
            offeredTransportVersion = transportVersion;
            offeredSyncRoaming = syncRoaming;
        }
        return Optional.of(new Response(true));
    }

    /** The connection adapter calls this after handing ACCEPT to the physical connection. */
    public void commitAcceptedSession() {
        requireState(State.NEGOTIATING);
        if (offeredSyncRoaming == null)
            throw new IllegalStateException("ACCEPT completed without an accepted hello");
        if (businessPolicy == null)
            businessPolicy = new NegotiatedSessionPolicy(PlayerStateReportPolicy.gameServer(offeredSyncRoaming));
    }

    public boolean businessActive() {
        return businessPolicy != null;
    }

    public @Nullable NegotiatedSessionPolicy businessPolicy() {
        return businessPolicy;
    }

    public boolean canSwitchModel() {
        return canSwitchModel;
    }

    public void serverFlags(boolean allowed) {
        if (businessActive())
            canSwitchModel = allowed;
    }

    public Set<ModelId> grants() {
        return remote == null ? Set.of() : remote.grants();
    }

    /** Applies only complete DECLINE permissions. The local catalog remains independent of this view. */
    public boolean applyRuntimePermissions(RemoteRuntimePermissions publication) {
        var previous = declinedPermissions;
        if (state != State.LOCAL || !declined || declinedPermissionsRetired || publication.full() != (previous == null))
            return false;
        var next = previous == null ? new LinkedHashMap<ModelId, Boolean>() : new LinkedHashMap<>(previous);
        if (!next.keySet().containsAll(publication.removals()))
            return false;
        next.keySet().removeAll(publication.removals());
        next.putAll(publication.entries());
        if (next.size() > RemoteRuntimePermissions.MAX_MODELS)
            return false;
        declinedPermissions = Map.copyOf(next);
        revokeDeniedWorldModelUses();
        return true;
    }

    /** Permission for an ordinary world model in the entity's current use. */
    public RuntimePermission worldRuntimePermission(ModelId modelId, boolean serverAssigned) {
        return switch (state) {
            case LOCAL -> !serverAssigned ? RuntimePermission.ALLOWED
                : declinedPermissionsRetired ? RuntimePermission.DENIED : declinedPermissions == null
                    ? RuntimePermission.PENDING : permission(declinedPermissions.get(modelId));
            case NEGOTIATING -> RuntimePermission.PENDING;
            case ACTIVE -> {
                var member = remote.entries().get(modelId);
                yield member == null ? RuntimePermission.ABSENT : permission(member.runtimeContentAllowed());
            }
            case INTRINSIC_DEFAULT_ONLY, CLOSED -> RuntimePermission.DENIED;
        };
    }

    private static RuntimePermission permission(@Nullable Boolean allowed) {
        return allowed == null ? RuntimePermission.ABSENT
            : allowed ? RuntimePermission.ALLOWED : RuntimePermission.DENIED;
    }

    public enum RuntimePermission {
        PENDING, ABSENT, ALLOWED, DENIED
    }

    /**
     * Registers one connection-governed ordinary world installation and the request that can invalidate it. In LOCAL
     * only a negotiated DECLINE governs server-assigned use, while ACTIVE also governs the local player's use. The
     * caller owns retirement of the use in the client write window, after frame readers join.
     */
    public @Nullable WorldModelUse trackWorldModelUse(ModelId installed, @Nullable ModelId requested,
        boolean serverAssigned) {
        if (state != State.ACTIVE
            && !(state == State.LOCAL && serverAssigned && declined && !declinedPermissionsRetired))
            return null;
        var use = new WorldModelUse(installed);
        indexWorldModelUse(installed, use);
        use.updateRequested(requested);
        return use;
    }

    private void indexWorldModelUse(ModelId model, WorldModelUse use) {
        worldModelUses.computeIfAbsent(model, ignored -> new HashSet<>()).add(use);
        if (worldRuntimePermission(model, true) == RuntimePermission.DENIED)
            use.status.revoked = true;
    }

    private void untrackWorldModelUse(ModelId model, WorldModelUse use) {
        var uses = worldModelUses.get(model);
        if (uses != null && uses.remove(use) && uses.isEmpty())
            worldModelUses.remove(model);
    }

    private void retireWorldModelUses() {
        worldModelUses.values().forEach(uses -> uses.forEach(use -> use.status.revoked = true));
        worldModelUses.clear();
    }

    private void revokeDeniedWorldModelUses() {
        worldModelUses.forEach((model, uses) -> {
            if (worldRuntimePermission(model, true) == RuntimePermission.DENIED)
                uses.forEach(use -> use.status.revoked = true);
        });
    }

    /** A one-way indication of denial that can outlive the registration without retaining its connection. */
    public static final class WorldUseStatus {
        private boolean revoked;

        private WorldUseStatus() {}

        public boolean revoked() {
            return revoked;
        }
    }

    /** A denial ends this use even if a later publication omits or reauthorizes the model. */
    public final class WorldModelUse implements AutoCloseable {
        private final ModelId installed;
        private @Nullable ModelId requested;
        private final WorldUseStatus status = new WorldUseStatus();
        private boolean closed;

        private WorldModelUse(ModelId installed) {
            this.installed = installed;
        }

        public boolean revoked() {
            return status.revoked();
        }

        public WorldUseStatus status() {
            return status;
        }

        public void updateRequested(@Nullable ModelId model) {
            if (closed || revoked() || Objects.equals(requested, model))
                return;
            if (requested != null && !installed.equals(requested))
                untrackWorldModelUse(requested, this);
            requested = model;
            if (model != null && !installed.equals(model))
                indexWorldModelUse(model, this);
        }

        @Override
        public void close() {
            if (closed)
                return;
            closed = true;
            untrackWorldModelUse(installed, this);
            if (requested != null && !installed.equals(requested))
                untrackWorldModelUse(requested, this);
        }
    }

    /** Evaluates and adopts a complete publication in this session's write window. */
    public CatalogResult applyCatalogPublication(RemoteCatalogPublication publication,
        Map<String, Hash256> expectedAnimations) {
        var full = publication.full();
        if (state != State.ACTIVE && !(full && state == State.NEGOTIATING && businessActive())) {
            return new CatalogResult(CatalogStatus.INVALID, 0,
                new IllegalArgumentException("Publication is out of order for " + state));
        }

        final RemoteCatalogPublication.Candidate candidate;
        try {
            candidate = publication.applyTo(full ? null : remote);
            if (!candidate.animations().equals(expectedAnimations))
                throw new IllegalArgumentException("Default animation contract mismatch");
        } catch (IllegalArgumentException invalid) {
            return new CatalogResult(CatalogStatus.INVALID, 0, invalid);
        }

        final RemotePublicationSnapshot snapshot;
        try {
            snapshot = candidate.snapshot();
        } catch (IllegalArgumentException invalid) {
            return new CatalogResult(full ? CatalogStatus.INVALID : CatalogStatus.BASELINE_DRIFT, 0, invalid);
        }
        if (full)
            publishFull(snapshot);
        else
            publishPublication(snapshot);
        return new CatalogResult(CatalogStatus.APPLIED, candidate.missingRemovals(), null);
    }

    public enum CatalogStatus {
        APPLIED, BASELINE_DRIFT, INVALID
    }

    public record CatalogResult(CatalogStatus status, int missingRemovals, @Nullable IllegalArgumentException cause) {
    }

    /**
     * Commits all remote collections together and starts their content as Pending. An ACTIVE session instead applies
     * the publication replacement rules.
     *
     * @param snapshot the non-null, validated publication
     * @throws IllegalStateException if ACCEPT has not been sent or the state is invalid
     */
    public void publishFull(RemotePublicationSnapshot snapshot) {
        if (state == State.ACTIVE) {
            publishPublication(snapshot);
            return;
        }
        requireState(State.NEGOTIATING);
        if (!businessActive()) {
            throw new IllegalStateException("Full publication arrived before ACCEPT was sent");
        }
        remote = Objects.requireNonNull(snapshot, "snapshot");
        activation = ActivationSnapshot.pending(snapshot);
        state = State.ACTIVE;
        reconcilePreviews(snapshot);
    }

    /**
     * Replaces authority and preserves activation only for unchanged exact content tuples. Grant changes affect new
     * use; this transition does not close leases already held by consumers.
     *
     * @param snapshot the non-null, fully assembled replacement publication
     * @throws IllegalStateException if the session is not ACTIVE
     */
    public void publishPublication(RemotePublicationSnapshot snapshot) {
        requireState(State.ACTIVE);
        Objects.requireNonNull(snapshot, "snapshot");
        var states = new LinkedHashMap<ModelId, ActivationSnapshot.State>();
        snapshot.entries().forEach((modelId, entry) -> {
            var previousEntry = remote.entries().get(modelId);
            var previous = activation.entries().get(modelId);
            if (entry.sameContent(previousEntry) && previous != null) {
                if (previous instanceof ActivationSnapshot.Ready ready) {
                    states.put(modelId, ready.rebind(entry));
                } else if (previous instanceof ActivationSnapshot.Failed failed) {
                    states.put(modelId, new ActivationSnapshot.Failed(entry, failed.failure()));
                } else {
                    states.put(modelId, new ActivationSnapshot.Pending(entry));
                }
            } else {
                states.put(modelId, new ActivationSnapshot.Pending(entry));
            }
        });
        remote = snapshot;
        activation = new ActivationSnapshot(snapshot, states);
        revokeDeniedWorldModelUses();
        reconcilePreviews(snapshot);
    }

    private void reconcilePreviews(RemotePublicationSnapshot snapshot) {
        previews.entrySet().removeIf(member -> {
            var next = snapshot.entries().get(member.getKey().modelId());
            if (next != null && next.identity().equals(member.getKey()))
                return false;
            member.getValue().member.retire();
            return true;
        });
        snapshot.entries().values().forEach(entry -> previews.computeIfAbsent(entry.identity(),
            key -> new PreviewRevision(key, new MemberIncarnation())));
    }

    public MemberIncarnation member(ModelId id) {
        var entry = remote == null ? null : remote.entries().get(id);
        return entry == null ? null : previews.get(entry.identity()).member;
    }

    public boolean previewAbsent(ModelFileIdentity identity) {
        var revision = previews.get(identity);
        return revision != null && revision.absent;
    }

    public Optional<PreviewRevision> observePreview(ModelFileIdentity identity) {
        return Optional.ofNullable(previews.get(identity));
    }

    public boolean completePreviewAbsent(PreviewRevision revision) {
        if (!previewObservationCurrent(revision))
            return false;
        revision.absent = true;
        return true;
    }

    public boolean previewObservationCurrent(PreviewRevision revision) {
        return revision != null && previews.get(revision.identity) == revision;
    }

    public void invalidatePreview(ModelFileIdentity identity) {
        var previous = previews.get(identity);
        if (previous != null) {
            previous.superseded = true;
            previews.put(identity, new PreviewRevision(identity, previous.member));
        }
    }

    /** Carries a standalone ABSENT or deterministic decode rejection into the session write window. */
    public void submitPreviewAbsent(PreviewRevision revision) {
        if (revision.current() && revision.reported.compareAndSet(false, true))
            absentPreviews.add(revision);
    }

    public void drainPreviewObservations() {
        for (var count = 0; count < 32; count++) {
            var next = absentPreviews.poll();
            if (next == null)
                return;
            completePreviewAbsent(next);
        }
    }

    private void retirePreviews() {
        previews.values().forEach(revision -> revision.member.retire());
        previews.clear();
        absentPreviews.clear();
    }

    /** Identity token detached from its session. Readable by asynchronous image consumers. */
    public static final class MemberIncarnation {
        private volatile boolean retired;

        void retire() {
            retired = true;
        }

        public boolean current() {
            return !retired;
        }
    }

    public static final class PreviewRevision {
        private final ModelFileIdentity identity;
        private final MemberIncarnation member;
        private final AtomicBoolean reported = new AtomicBoolean();
        private volatile boolean superseded;
        private boolean absent;

        private PreviewRevision(ModelFileIdentity identity, MemberIncarnation member) {
            this.identity = identity;
            this.member = member;
        }

        public boolean current() {
            return !superseded && member.current();
        }

        public MemberIncarnation member() {
            return member;
        }

    }

    /**
     * Publishes a terminal activation result for the current publication. A Ready entry establishes content readiness,
     * not a baked target or an installed entity model.
     *
     * @param snapshot the non-null terminal result whose entries belong to the current publication
     * @throws IllegalStateException if the session is not ACTIVE
     * @throws IllegalArgumentException if the result is incomplete or belongs to another publication
     */
    public void publishActivation(ActivationSnapshot snapshot) {
        requireState(State.ACTIVE);
        Objects.requireNonNull(snapshot, "snapshot");
        if (!snapshot.terminal() || !snapshot.publication().entries().equals(remote.entries())) {
            throw new IllegalArgumentException("Activation does not belong to the current publication owner");
        }
        var states = new LinkedHashMap<ModelId, ActivationSnapshot.State>();
        remote.entries().forEach((modelId, entry) -> {
            var entryState = snapshot.entries().get(modelId);
            if (entryState instanceof ActivationSnapshot.Ready ready) {
                states.put(modelId, new ActivationSnapshot.Ready(entry, ready.record()));
            } else if (entryState instanceof ActivationSnapshot.Failed failed) {
                states.put(modelId, new ActivationSnapshot.Failed(entry, failed.failure()));
            } else {
                throw new IllegalArgumentException("Initial activation is not terminal");
            }
        });
        activation = new ActivationSnapshot(remote, states);
    }

    public Set<ModelId> retryTransient(ModelId modelId) {
        requireState(State.ACTIVE);
        var states = new LinkedHashMap<>(activation.entries());
        var retries = new LinkedHashSet<ModelId>();
        for (var entry : activation.entries().entrySet()) {
            if (modelId != null && !modelId.equals(entry.getKey())) {
                continue;
            }
            if (entry.getValue() instanceof ActivationSnapshot.Failed failed
                && failed.failure().kind() == ActivationFailure.Kind.TRANSIENT_ACCESS) {
                states.put(entry.getKey(), new ActivationSnapshot.Pending(failed.publication()));
                retries.add(entry.getKey());
            }
        }
        if (!retries.isEmpty()) {
            activation = new ActivationSnapshot(remote, states);
        }
        return Set.copyOf(retries);
    }

    /**
     * Retires directory authority and enters intrinsic-default-only mode. An admitted business session can still
     * exchange player state with the server.
     */
    public void failCompleteTransfer() {
        if (state != State.CLOSED && state != State.LOCAL) {
            remote = null;
            activation = null;
            retireWorldModelUses();
            retirePreviews();
            if (!businessActive()) {
                offeredTransportVersion = null;
                offeredSyncRoaming = null;
            }
            state = State.INTRINSIC_DEFAULT_ONLY;
        }
    }

    public void failProtocol() {
        retireBusiness();
        if (state == State.LOCAL) {
            declinedPermissions = null;
            declinedPermissionsRetired = true;
            retireWorldModelUses();
        }
        failCompleteTransfer();
    }

    private void retireBusiness() {
        businessPolicy = null;
        canSwitchModel = true;
    }

    public CatalogSnapshot catalog() {
        return switch (state) {
            case LOCAL -> localCatalog.get();
            case ACTIVE -> activation.readyCatalog().withIntrinsicDefaultFrom(intrinsicDefault);
            case NEGOTIATING, INTRINSIC_DEFAULT_ONLY -> defaultOnly();
            case CLOSED -> CatalogSnapshot.empty();
        };
    }

    private CatalogSnapshot defaultOnly() {
        return CatalogSnapshot.empty().withIntrinsicDefaultFrom(intrinsicDefault);
    }

    public Optional<RemotePublicationSnapshot> remoteSnapshot() {
        return state == State.ACTIVE ? Optional.of(remote) : Optional.empty();
    }

    public Optional<ActivationSnapshot> activationSnapshot() {
        return state == State.ACTIVE ? Optional.of(activation) : Optional.empty();
    }

    public void close() {
        retireBusiness();
        retirePreviews();
        remote = null;
        activation = null;
        retireWorldModelUses();
        declinedPermissions = null;
        offeredTransportVersion = null;
        offeredSyncRoaming = null;
        state = State.CLOSED;
    }

    private void requireState(State expected) {
        if (state != expected) {
            throw new IllegalStateException("Expected " + expected + " but was " + state);
        }
    }

    public enum State {
        LOCAL, NEGOTIATING, ACTIVE, INTRINSIC_DEFAULT_ONLY, CLOSED
    }

    public record Response(boolean accepted) {
    }
}
