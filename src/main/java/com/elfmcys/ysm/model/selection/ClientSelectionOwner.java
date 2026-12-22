package com.elfmcys.ysm.model.selection;

import com.elfmcys.ysm.capability.PlayerAnimatableCapability;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot.SelectionResolution;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.domain.TextureId;
import com.elfmcys.ysm.model.storage.NamedRoamingSnapshot;
import com.elfmcys.ysm.model.storage.PlayerPreferences;
import com.elfmcys.ysm.model.storage.StorageQuery;
import com.elfmcys.ysm.model.storage.StorageWriteBuffer;
import com.elfmcys.ysm.natives.storage.StorageDeliveryException;
import com.elfmcys.ysm.network.protocol.NegotiatedSessionPolicy;
import com.elfmcys.ysm.network.protocol.RoamingDictionary;
import java.util.*;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jetbrains.annotations.Nullable;

/** One connection owns all intent numbers, producer scopes, install feedback and preference adoptions. */
public final class ClientSelectionOwner implements AutoCloseable {
    private static final SelectionTarget INTRINSIC = new SelectionTarget(null, "");
    private static final long WAIT_MILLIS = 30_000;
    private final Host host;
    private final PlayerPreferences store;
    private final PlayerPreferenceSession roaming;
    private final LocalPlayerStateReporter reporter;
    private final SelectionTransportPort transport;
    private final LongSupplier clock;
    private final SwitchCooldown cooldown = new SwitchCooldown();
    private final Supplier<TraceContext> trace;
    private final Set<ModelId> favourites = new HashSet<>();
    private final Set<ModelId> staging = new HashSet<>();
    private final Map<ModelId, Boolean> favouriteEdits = new HashMap<>();
    private StorageQuery<PlayerPreferences.Favourite> favouritePage;
    private PlayerPreferences.LocalSelection rememberedLocal;
    private Kind localRestoreKind;
    private CatalogSnapshot observedLocalCatalog;
    private UUID account;
    private Object authority;
    private long lastIntentId;
    private long playerInstanceId;
    private long lastSentActiveIntentId;
    private Intent pending;
    private CurrentSelection current;
    private Object committedMember;
    private Object binding;
    private Player appliedPlayer;
    private boolean installWaiting;
    private long installationStarted;
    private boolean closed;

    public record CurrentSelection(SelectionTarget target, long intentId, RoamingDictionary dictionary,
        PlayerPreferenceSession.Scope operation) {
    }

    public enum FailureStage {
        PREPARATION, REJECTED, INSTALLATION, TIMEOUT
    }

    public interface Player {
        void waitForAsyncUpdate();

        void selectModel(ModelId model, String texture, Object operation);

        boolean installedForSelection(Object operation);

        boolean matchesSelection(SelectionTarget target);

        /** Only the original, still usable main installation may confirm its own request. */
        boolean resetRequested(long generation);

        Throwable modelLoadFailure();

        void forceWorldIntrinsic();

        void revokeAssignment();

        int entityId();

        PlayerAnimatableCapability.RoamingSnapshot roamingSnapshot(PublishedModelId model);
    }

    public interface Host {
        Object authority();

        @Nullable
        NegotiatedSessionPolicy businessPolicy();

        boolean canSwitchModel();

        boolean local();

        /** The adopted Local catalog, shared with member and field qualification. */
        CatalogSnapshot localCatalog();

        UUID account();

        Player player();

        long playerInstanceId();

        /** Stable member identity including its container, available before remote metadata activation. */
        Object member(SelectionTarget target);

        /** Terminal denial by policy, activation or the current device. Missing metadata alone is not a denial. */
        @Nullable
        String selectionDenial(SelectionTarget target);

        /** After selectionDenial clears, null until the published member has metadata. Rejected textures throw. */
        List<String> fields(SelectionTarget target);

        boolean fullReady(SelectionTarget target);

        boolean localContent(SelectionTarget target);

        PlayerPreferences.LocalSelection localFallback();

        void failure(SelectionTarget target, FailureStage stage, Throwable failure);

        String describeSelection(SelectionTarget target);

        void roamingOverflow(SelectionTarget target, int total, int synchronizedCount);

        void readFailure(Throwable failure);

        void writeFailure(Throwable failure);

        void clearCompleted(boolean saved);
    }

    private enum Kind {
        USER, MODEL_CARD, DIRECTIVE, CLEAR, AUTHORITY_DEFAULT, RESTORE, RESTORE_MISSING, RESTORE_FAILED,
        RESTORE_UNAVAILABLE, RESTORE_REPLACEMENT;

        boolean user() {
            return this == USER || this == MODEL_CARD;
        }

        boolean respondsToAuthority() {
            return this == DIRECTIVE || this == AUTHORITY_DEFAULT;
        }

        boolean restoresLocal() {
            return switch (this) {
                case RESTORE, RESTORE_MISSING, RESTORE_FAILED, RESTORE_UNAVAILABLE, RESTORE_REPLACEMENT -> true;
                default -> false;
            };
        }
    }

    private record ResetSource(Player player, CurrentSelection selection, long generation) {
    }

    private static final class Intent {
        final SelectionTarget requested;
        SelectionTarget target;
        Object member;
        final long started;
        final long id;
        Kind kind;
        final @Nullable SwitchCooldown.Base cooldownBase;
        final @Nullable ResetSource reset;
        List<String> layout;
        RoamingDictionary dictionary;
        StorageQuery<String> textureRead;
        StorageWriteBuffer.Operation<NamedRoamingSnapshot> query;
        String denial;
        boolean preparationFailed;
        boolean feedbackEnded;

        Intent(SelectionTarget target, Object member, long started, long id, Kind kind,
            @Nullable SwitchCooldown.Base cooldownBase, @Nullable ResetSource reset) {
            this.requested = target;
            this.target = target;
            this.member = member;
            this.started = started;
            this.id = id;
            this.kind = kind;
            this.cooldownBase = cooldownBase;
            this.reset = reset;
        }

        void resetPreparation() {
            if (query != null)
                query.cancel();
            query = null;
            if (textureRead != null)
                textureRead.close();
            textureRead = null;
            layout = null;
            dictionary = null;
            preparationFailed = false;
        }
    }

    public ClientSelectionOwner(Host host, PlayerPreferences store, SelectionTransportPort transport,
        LongSupplier clock) {
        this(host, store, transport, clock, StorageTrace::current);
    }

    public ClientSelectionOwner(Host host, PlayerPreferences store, SelectionTransportPort transport,
        LongSupplier clock, Supplier<TraceContext> trace) {
        this.host = host;
        this.store = store;
        this.transport = transport;
        this.clock = clock;
        this.trace = trace;
        roaming = new PlayerPreferenceSession(store, store.writes(), host::writeFailure, host::readFailure, trace);
        reporter = new LocalPlayerStateReporter(transport, trace);
    }

    public @Nullable CurrentSelection currentSelection() {
        return current;
    }

    public SelectionTarget authority() {
        if (pending != null && pending.kind.respondsToAuthority())
            return pending.target;
        return current == null ? INTRINSIC : current.target();
    }

    public PlayerPreferenceSession roaming() {
        return roaming;
    }

    public boolean canSwitchModel() {
        return host.canSwitchModel();
    }

    public boolean permitsSelectionOf(SelectionTarget target) {
        return canRequest(target) && host.selectionDenial(target) == null;
    }

    private boolean canRequest(SelectionTarget target) {
        return !closed && host.authority() != null && host.account() != null && host.player() != null
            && (host.local() || host.playerInstanceId() > 0)
            && (target.identity().isIntrinsicDefault() ? target.texture().isEmpty() : canSwitchModel())
            && host.member(target) != null;
    }

    public boolean isWaitingForSelectionOrInstall() {
        return pending != null && !pending.feedbackEnded && !pending.preparationFailed || installWaiting;
    }

    public boolean waitingForInstallation() {
        return installWaiting;
    }

    public void reportAnimation(Player source, @Nullable Object operation, String animation) {
        if (host.businessPolicy() != null && isInstalledProducer(source, operation))
            reporter.setAnimation(animation);
    }

    public boolean isInstalledProducer(Player source, @Nullable Object operation) {
        return current != null && current.operation() == operation && authority == host.authority()
            && Objects.equals(account, host.account()) && source == host.player()
            && source.installedForSelection(operation);
    }

    public void businessRetired() {
        var player = closed || host.local() ? null : host.player();
        // The same world player keeps a managed assignment when just the protocol retires.
        if (player != null && appliedPlayer == player)
            appliedPlayer = null;
        bind();
        if (player != null)
            assignWorldIntrinsic(player);
    }

    public void select(SelectionTarget target) {
        bind();
        begin(target, Kind.USER);
    }

    /**
     * <p>
     * Ensures: true admits a new active selection independent of the page. The installed request survives cancellation
     * and is checked again at commit.
     *
     * <p>
     * Execution: on the client thread, outside the frame read window.
     */
    public boolean confirmReset(Player player, @Nullable Object operation, long generation) {
        if (pending != null || installWaiting || current == null || current.operation() != operation
            || player != host.player())
            return false;
        var source = new ResetSource(player, current, generation);
        player.waitForAsyncUpdate();
        if (pending != null || !eligibleReset(source) || !permitsSelectionOf(current.target())
            || host.member(current.target()) != committedMember)
            return false;
        return startIntent(current.target(), committedMember, Kind.USER, source);
    }

    private boolean eligibleReset(ResetSource source) {
        // A compatible texture change keeps both the producer and the timeline, but replaces the selection.
        return !installWaiting && current == source.selection()
            && (host.local() || playerInstanceId == host.playerInstanceId())
            && isInstalledProducer(source.player(), current.operation())
            && source.player().matchesSelection(current.target())
            && source.player().resetRequested(source.generation());
    }

    public void selectModel(ModelId model, String defaultTexture) {
        bind();
        begin(new SelectionTarget(Objects.requireNonNull(model),
            TextureId.fitsSelection(defaultTexture) ? defaultTexture : ""), Kind.MODEL_CARD);
    }

    public void directive(SelectionTarget target, long instanceId, long observedSelectionIntentId) {
        acceptDirective(target, Kind.DIRECTIVE, instanceId, observedSelectionIntentId);
    }

    private void begin(SelectionTarget target, Kind kind) {
        if (closed || account == null || authority == null || !canRequest(target))
            return;
        var denial = host.selectionDenial(target);
        if (denial != null) {
            host.failure(target, FailureStage.PREPARATION, new IllegalStateException(denial));
            return;
        }
        var member = host.member(target);
        if (kind != Kind.CLEAR) {
            if (pending != null && pending.reset == null && !pending.kind.respondsToAuthority()
                && target.equals(pending.requested) && (kind == Kind.MODEL_CARD) == (pending.kind == Kind.MODEL_CARD)
                && pending.member == member) {
                if (kind == Kind.USER && pending.kind.restoresLocal())
                    pending.kind = Kind.USER;
                return;
            }
            if (kind != Kind.MODEL_CARD && keepInstalling(target, member, kind)) {
                cancelPending();
                rememberExplicitTexture(kind, target);
                return;
            }
        }
        startIntent(target, member, kind, null);
    }

    private boolean startIntent(SelectionTarget target, Object member, Kind kind, @Nullable ResetSource reset) {
        boolean textureOnly = textureOnly(target, member, kind);
        if (kind != Kind.MODEL_CARD && !textureOnly && lastIntentId == Long.MAX_VALUE) {
            host.failure(target, FailureStage.REJECTED,
                new IllegalStateException("Selection intent identifiers exhausted"));
            return false;
        }
        cancelPending();
        var now = clock.getAsLong();
        var cooldownBase = target.identity().isIntrinsicDefault() ? null : cooldown.request(now);
        // A model card may resolve to a texture delta and reuse the current producer.
        long id = kind == Kind.MODEL_CARD ? 0 : (textureOnly ? current.intentId() : ++lastIntentId);
        pending = new Intent(target, member, now, id, kind, cooldownBase, reset);
        if (kind == Kind.MODEL_CARD) {
            try (var ignored = StorageTrace.use(trace.get())) {
                pending.textureRead = store.readTexture(account, target.modelId());
            }
        }
        return true;
    }

    private boolean keepInstalling(SelectionTarget target, Object member, Kind kind) {
        return installWaiting && target.equals(current.target()) && committedMember == member
            && !(host.local() && kind.user() && !localSelection(target).equals(rememberedLocal));
    }

    private boolean textureOnly(SelectionTarget target, Object member, Kind kind) {
        return kind.user() && current != null && committedMember == member
            && target.identity().equals(current.target().identity())
            && !target.texture().equals(current.target().texture());
    }

    public void clear(PublishedModelId identity) {
        bind();
        if (closed || account == null || authority == null)
            return;
        if (current != null && current.target().identity().equals(identity)) {
            begin(current.target(), Kind.CLEAR);
        } else {
            clearStored(identity);
        }
    }

    private void clearStored(PublishedModelId identity) {
        roaming.clearStored(account, identity, host::clearCompleted);
    }

    public void forceDefault(int entityId, long instanceId, long observedSelectionIntentId) {
        var player = host.player();
        if (player != null && player.entityId() == entityId)
            acceptDirective(INTRINSIC, Kind.AUTHORITY_DEFAULT, instanceId, observedSelectionIntentId);
    }

    private void acceptDirective(SelectionTarget target, Kind kind, long instanceId, long observedSelectionIntentId) {
        if (instanceId <= 0 || instanceId != host.playerInstanceId())
            return;
        bind();
        if (closed || authority == null || host.businessPolicy() == null
            || observedSelectionIntentId < lastSentActiveIntentId)
            return;
        var player = host.player();
        cancelPending();
        // A retained holder keeps its visuals, while the server has already retired its producer.
        roaming.retire();
        reporter.retire();
        current = null;
        committedMember = null;
        installWaiting = false;
        if (lastIntentId == Long.MAX_VALUE) {
            host.failure(target, FailureStage.REJECTED,
                new IllegalStateException("Selection intent identifiers exhausted"));
        } else {
            cooldown.reset();
            pending = new Intent(target, null, clock.getAsLong(), ++lastIntentId, kind, null, null);
        }
        if (kind == Kind.AUTHORITY_DEFAULT && player != null) {
            var accepted = pending;
            player.waitForAsyncUpdate();
            if (pending == accepted && player == host.player())
                assignWorldIntrinsic(player);
        }
    }

    private static void assignWorldIntrinsic(Player player) {
        // Retire the old assignment too, so the next ordinary frame cannot readmit it.
        player.selectModel(null, "", new Object());
        player.forceWorldIntrinsic();
    }

    public void tick() {
        if (closed)
            return;
        bind();
        roaming.tick();
        if (authority == null || account == null)
            return;
        readFavourites();
        var player = host.player();
        if (player == null)
            return;
        if (host.local())
            restoreLocal();
        if (pending != null)
            advance(pending, player);
        if (current == null)
            return;
        if (appliedPlayer != player) {
            player.selectModel(current.target().modelId(), current.target().texture(), current.operation());
            appliedPlayer = player;
            if (!installWaiting)
                installationStarted = clock.getAsLong();
            installWaiting = true;
        }
        if (installWaiting) {
            var denial = host.selectionDenial(current.target());
            if (denial != null) {
                // The entity retains its assignment and can recover independently without sending another request.
                installWaiting = false;
                host.failure(current.target(), FailureStage.INSTALLATION, new IllegalStateException(denial));
            } else if (player.installedForSelection(current.operation()) && player.matchesSelection(current.target()))
                installWaiting = false;
            else if (player.modelLoadFailure() != null) {
                installWaiting = false;
                host.failure(current.target(), FailureStage.INSTALLATION, player.modelLoadFailure());
            } else if (clock.getAsLong() - installationStarted >= WAIT_MILLIS) {
                installWaiting = false;
                host.failure(current.target(), FailureStage.TIMEOUT,
                    new IllegalStateException("Selection installation timed out"));
            }
        }
        if (host.businessPolicy() != null)
            reporter.tick(player.entityId(), current, player);
    }

    /** A device change can alter Local recovery even when the catalog and member are unchanged. */
    public void textureLimitChanged() {
        observedLocalCatalog = null;
    }

    private void restoreLocal() {
        if (rememberedLocal == null || pending != null && !pending.kind.restoresLocal())
            return;
        var catalog = host.localCatalog();
        if (catalog == observedLocalCatalog)
            return;
        observedLocalCatalog = catalog;
        var kind = localRestoreKind;
        var target = INTRINSIC;
        if (rememberedLocal.identity() instanceof PublishedModelId.Model saved) {
            var resolution = catalog.resolveSelection(saved.hash(), rememberedLocal.location());
            if (resolution instanceof SelectionResolution.Current)
                target = new SelectionTarget(saved.hash(), rememberedLocal.texture());
            else if (resolution instanceof SelectionResolution.Replacement replacement) {
                target = SelectionTarget.recovered(replacement.record(), rememberedLocal.texture());
                kind = Kind.RESTORE_REPLACEMENT;
            } else
                kind = Kind.RESTORE_UNAVAILABLE;
        }
        var member = host.member(target);
        if (!target.identity().isIntrinsicDefault() && !usableLocalTarget(target, member)) {
            target = INTRINSIC;
            kind = Kind.RESTORE_UNAVAILABLE;
            member = host.member(target);
        }
        if (pending != null && pending.kind == kind && pending.member == member && pending.target.equals(target))
            return;
        cancelPending();
        if (current != null && current.target().equals(target) && committedMember == member && member != null)
            return;
        begin(target, kind);
    }

    private boolean usableLocalTarget(SelectionTarget target, @Nullable Object member) {
        if (member == null || !canSwitchModel() || host.selectionDenial(target) != null)
            return false;
        try {
            return host.fields(target) != null;
        } catch (IllegalArgumentException missingTargetOrTexture) {
            return false;
        }
    }

    private PlayerPreferences.LocalSelection localSelection(SelectionTarget target) {
        var location =
            target.modelId() == null ? null : host.localCatalog().byModelId().get(target.modelId()).location();
        return new PlayerPreferences.LocalSelection(target.identity(), target.texture(), location);
    }

    private void advance(Intent intent, Player player) {
        var directiveResponse = intent.kind.respondsToAuthority();
        if (!directiveResponse && !qualified(intent)) {
            cancelPending();
            return;
        }
        if (denied(intent, player))
            return;
        var available = !directiveResponse || prepareDirective(intent);
        var elapsed = clock.getAsLong() - intent.started;
        if (elapsed >= WAIT_MILLIS && !intent.feedbackEnded && !intent.preparationFailed) {
            var failure = new IllegalStateException("Selection preparation timed out");
            if (!directiveResponse) {
                failPreparation(intent, FailureStage.TIMEOUT, failure);
                return;
            }
            intent.feedbackEnded = true;
            host.failure(intent.target, FailureStage.TIMEOUT, failure);
        }
        if (!available)
            return;
        if (intent.dictionary == null) {
            try {
                // The roaming layout belongs to the model even when its requested texture cannot be used locally.
                var dictionaryTarget =
                    (directiveResponse || intent.kind == Kind.MODEL_CARD) && !intent.target.texture().isEmpty()
                        ? new SelectionTarget(intent.target.modelId(), "") : intent.target;
                var fields = host.fields(dictionaryTarget);
                if (fields == null)
                    return;
                intent.layout = List.copyOf(fields);
                intent.dictionary = RoamingDictionary.declarations(intent.layout);
            } catch (RuntimeException invalid) {
                if (directiveResponse) {
                    intent.preparationFailed = true;
                    assignWorldIntrinsic(player);
                    host.failure(intent.target, FailureStage.PREPARATION, invalid);
                } else {
                    failPreparation(intent, FailureStage.PREPARATION, invalid);
                }
                return;
            }
        }
        boolean persistable = true;
        String temporaryReason = null;
        NamedRoamingSnapshot initial = null;
        NamedRoamingSnapshot wireInitial = null;
        var scope = roaming.scope();
        var layout = intent.layout;
        if (intent.kind != Kind.CLEAR && (scope == null || !scope.identity().equals(intent.target.identity()))) {
            if (intent.query == null) {
                try (var ignored = StorageTrace.use(trace.get())) {
                    intent.query = store.restoreRoaming(account, intent.target.identity(), Set.copyOf(layout),
                        host.describeSelection(intent.target));
                }
            }
            try {
                var result = intent.query.poll();
                if (result == null)
                    return;
                persistable = result.succeeded() && result.rows().size() == 1;
                if (persistable)
                    initial = result.rows().get(0);
                else
                    temporaryReason = result.succeeded() ? "INVALID_RESULT" : result.failure().name();
            } catch (StorageDeliveryException failure) {
                persistable = false;
                temporaryReason = "DELIVERY_FAILED";
            }
        }
        if (!resolveTexturePreference(intent))
            return;
        if (intent.kind == Kind.MODEL_CARD && keepInstalling(intent.target, intent.member, intent.kind)) {
            cancelPending();
            return;
        }
        boolean textureOnly = textureOnly(intent.target, intent.member, intent.kind);
        if (!textureOnly && intent.id == 0 && lastIntentId == Long.MAX_VALUE) {
            failPreparation(intent, FailureStage.REJECTED,
                new IllegalStateException("Selection intent identifiers exhausted"));
            return;
        }
        // The storage read can use the time already owed to the previous switch.
        if (intent.cooldownBase != null && intent.cooldownBase.present()
            && intent.cooldownBase.waiting(clock.getAsLong(), host.localContent(intent.target))
            && !host.fullReady(intent.target))
            return;
        player.waitForAsyncUpdate();
        if (!qualified(intent) || player != host.player() || intent.reset != null && !eligibleReset(intent.reset)) {
            if (!directiveResponse && pending == intent)
                cancelPending();
            return;
        }
        if (denied(intent, player))
            return;
        if (!directiveResponse && clock.getAsLong() - intent.started >= WAIT_MILLIS) {
            failPreparation(intent, FailureStage.TIMEOUT, new IllegalStateException("Selection preparation timed out"));
            return;
        }
        var saved = host.local() && (intent.kind.user() || intent.kind == Kind.RESTORE_REPLACEMENT)
            ? localSelection(intent.target) : null;
        if (textureOnly) {
            current =
                new CurrentSelection(intent.target, current.intentId(), current.dictionary(), current.operation());
        } else {
            if (intent.kind == Kind.CLEAR) {
                clearStored(intent.target.identity());
            } else if (scope != null && scope.identity().equals(intent.target.identity())) {
                var memory = roaming.snapshot(scope);
                initial = memory.retain(Set.copyOf(layout));
                persistable = roaming.persistable(scope);
            }
            if (initial == null)
                initial = new NamedRoamingSnapshot(layout.toArray(String[]::new), new float[layout.size()]);
            long id = intent.id == 0 ? ++lastIntentId : intent.id;
            var operation = roaming.select(account, binding, intent.target.identity(), id, initial, persistable);
            current = new CurrentSelection(intent.target, id, intent.dictionary, operation);
            wireInitial = initial;
            if (layout.size() > intent.dictionary.size()) {
                host.roamingOverflow(intent.target, layout.size(), intent.dictionary.size());
                wireInitial = initial.retain(Set.of(intent.dictionary.names()));
            }
            reporter.selectionCommitted(host.businessPolicy(), current, wireInitial);
        }
        pending = null;
        committedMember = intent.member;
        appliedPlayer = player;
        installWaiting = true;
        installationStarted = directiveResponse ? clock.getAsLong() : intent.started;
        if (intent.cooldownBase != null)
            cooldown.admit(clock.getAsLong());
        player.selectModel(intent.target.modelId(), intent.target.texture(), current.operation());
        var diagnostic = trace.get();
        if (diagnostic != null) {
            if (textureOnly && diagnostic.enabled(TraceCategory.ANIMATION)) {
                diagnostic.info(TraceCategory.ANIMATION, "Selection texture entity=" + player.entityId() + " intent="
                    + current.intentId() + " texture=" + intent.target.texture() + " result=committed");
            } else if (!textureOnly && diagnostic.enabled(TraceCategory.ENTITY)) {
                diagnostic.info(TraceCategory.ENTITY,
                    "Selection entity=" + player.entityId() + " model=" + intent.target.identity() + " intent="
                        + current.intentId() + " source=" + intent.kind + " result=committed");
            }
            if (temporaryReason != null && diagnostic.enabled(TraceCategory.ANIMATION))
                diagnostic.info(TraceCategory.ANIMATION,
                    "Roaming baseline entity=" + player.entityId() + " model=" + host.describeSelection(intent.target)
                        + " intent=" + current.intentId() + " result=temporary_zero persistable=false reason="
                        + temporaryReason);
        }
        if (saved != null) {
            rememberedLocal = saved;
            localRestoreKind = Kind.RESTORE;
            observedLocalCatalog = host.localCatalog();
            roaming.writeLocalSelection(account, rememberedLocal);
        }
        rememberExplicitTexture(intent.kind, intent.target);
        if (host.businessPolicy() == null)
            return;
        boolean sent =
            textureOnly ? transport.texture(player.entityId(), current.intentId(), current.target().texture())
                : transport.selection(player.entityId(), playerInstanceId, current.target(), current.intentId(),
                    current.dictionary(), wireInitial, directiveResponse);
        if (sent && !textureOnly && !directiveResponse) {
            lastSentActiveIntentId = current.intentId();
        } else if (!sent) {
            com.elfmcys.ysm.YesSteveModel.LOGGER.debug("Committed selection transmission failed");
        }
    }

    private boolean resolveTexturePreference(Intent intent) {
        var query = intent.textureRead;
        if (query == null)
            return true;
        var completion = query.poll();
        if (completion == null)
            return false;
        query.close();
        intent.textureRead = null;
        var result = completion.result();
        if (completion.failure() != null) {
            host.readFailure(completion.failure());
        } else if (result != null && !result.succeeded()) {
            host.readFailure(new IllegalStateException("Texture preference read failed: " + result.failure()));
        } else if (result != null && !result.rows().isEmpty()) {
            var preferred = new SelectionTarget(intent.requested.modelId(), result.rows().get(0));
            if (usableCardTexture(preferred)) {
                intent.target = preferred;
                return true;
            }
        }
        if (!intent.requested.texture().isEmpty() && !usableCardTexture(intent.requested))
            intent.target = new SelectionTarget(intent.requested.modelId(), "");
        return true;
    }

    private boolean usableCardTexture(SelectionTarget target) {
        try {
            return host.fields(target) != null;
        } catch (IllegalArgumentException missingTexture) {
            return false;
        }
    }

    private void rememberExplicitTexture(Kind kind, SelectionTarget target) {
        if (kind == Kind.USER && target.modelId() != null && !target.texture().isEmpty())
            roaming.writeTexture(account, target.modelId(), target.texture());
    }

    private void failPreparation(Intent intent, FailureStage stage, RuntimeException failure) {
        cancelPending();
        host.failure(intent.target, stage, failure);
        if (intent.kind == Kind.RESTORE_REPLACEMENT && (current == null || !current.target().equals(INTRINSIC)))
            begin(INTRINSIC, Kind.RESTORE_UNAVAILABLE);
    }

    private boolean denied(Intent intent, Player player) {
        var denial = host.selectionDenial(intent.target);
        if (denial == null) {
            intent.denial = null;
            return false;
        }
        if (!intent.kind.respondsToAuthority()) {
            failPreparation(intent, FailureStage.PREPARATION, new IllegalStateException(denial));
        } else if (!denial.equals(intent.denial)) {
            // The assignment survives for recovery, but a terminal refusal ends its wait and timeout feedback.
            intent.denial = denial;
            intent.feedbackEnded = true;
            intent.resetPreparation();
            assignWorldIntrinsic(player);
            host.failure(intent.target, FailureStage.PREPARATION, new IllegalStateException(denial));
        }
        return true;
    }

    private boolean prepareDirective(Intent intent) {
        var member = host.member(intent.target);
        if (member != intent.member) {
            intent.resetPreparation();
            intent.member = member;
        }
        return member != null && !intent.preparationFailed;
    }

    private boolean qualified(Intent intent) {
        return !closed && pending == intent && authority == host.authority() && Objects.equals(account, host.account())
            && (host.local() || playerInstanceId == host.playerInstanceId())
            && (!intent.kind.restoresLocal() || host.local() && observedLocalCatalog == host.localCatalog())
            && (intent.kind.respondsToAuthority() || intent.target.identity().isIntrinsicDefault() || canSwitchModel())
            && host.member(intent.target) == intent.member;
    }

    private void bind() {
        if (closed)
            return;
        var nextAuthority = host.authority();
        var nextAccount = host.account();
        var nextPlayerInstance = host.local() ? 0 : host.playerInstanceId();
        if (authority == nextAuthority && Objects.equals(account, nextAccount)) {
            if (playerInstanceId != nextPlayerInstance) {
                roaming.retire();
                retireSelection();
                playerInstanceId = nextPlayerInstance;
            }
            return;
        }
        retireBinding();
        if (authority != nextAuthority)
            lastIntentId = 0;
        binding = new Object();
        authority = nextAuthority;
        account = nextAccount;
        playerInstanceId = nextPlayerInstance;
        if (account == null || authority == null)
            return;
        favouritePage = pageFavourites("");
        if (host.local()) {
            roaming.restoreLocalSelection(account, host.localFallback(), (value, source) -> {
                rememberedLocal = value;
                localRestoreKind = switch (source) {
                    case RECORD -> Kind.RESTORE;
                    case MISSING -> Kind.RESTORE_MISSING;
                    case FAILED -> Kind.RESTORE_FAILED;
                };
            });
        }
    }

    public boolean favourite(ModelId id) {
        return favourites.contains(id);
    }

    public void favourite(ModelId id, boolean selected) {
        bind();
        if (account == null || authority == null || closed)
            return;
        boolean changed = selected ? favourites.add(id) : favourites.remove(id);
        if (favouritePage != null)
            favouriteEdits.put(id, selected);
        roaming.writeFavourite(account, id, selected);
        if (changed) {
            var diagnostic = trace.get();
            if (diagnostic != null && diagnostic.enabled(TraceCategory.ENTITY))
                diagnostic.info(TraceCategory.ENTITY,
                    "Favourite player=" + account + " model=" + id + " selected=" + selected + " result=committed");
        }
    }

    private static void setFavourite(Set<ModelId> values, ModelId id, boolean selected) {
        if (selected)
            values.add(id);
        else
            values.remove(id);
    }

    private void readFavourites() {
        if (favouritePage == null)
            return;
        var completion = favouritePage.poll();
        if (completion == null)
            return;
        favouritePage.close();
        favouritePage = null;
        var result = completion.result();
        if (completion.failure() != null || result == null || !result.succeeded()) {
            favourites.clear();
            host.readFailure(completion.failure() != null ? completion.failure()
                : new IllegalStateException("Favourite read failed: " + result));
        } else if (!result.rows().isEmpty()) {
            for (var row : result.rows())
                setFavourite(staging, row.identity(), row.selected());
            favouritePage = pageFavourites(result.rows().get(result.rows().size() - 1).identity().toString());
            return;
        } else {
            favouriteEdits.forEach((id, selected) -> setFavourite(staging, id, selected));
            favourites.clear();
            favourites.addAll(staging);
        }
        staging.clear();
        favouriteEdits.clear();
    }

    private StorageQuery<PlayerPreferences.Favourite> pageFavourites(String afterIdentity) {
        try (var ignored = StorageTrace.use(trace.get())) {
            return store.pageFavourites(account, afterIdentity);
        }
    }

    private void cancelPending() {
        if (pending != null)
            pending.resetPreparation();
        pending = null;
    }

    private void retireBinding() {
        retireSelection();
        if (favouritePage != null)
            favouritePage.close();
        favouritePage = null;
        staging.clear();
        favourites.clear();
        favouriteEdits.clear();
        roaming.retireAccount();
        rememberedLocal = null;
        localRestoreKind = null;
        observedLocalCatalog = null;
    }

    private void retireSelection() {
        var previous = appliedPlayer;
        cancelPending();
        cooldown.reset();
        reporter.retire();
        current = null;
        committedMember = null;
        appliedPlayer = null;
        lastSentActiveIntentId = 0;
        installWaiting = false;
        if (previous != null)
            previous.revokeAssignment();
    }

    @Override
    public void close() {
        closed = true;
        retireBinding();
        account = null;
        authority = null;
        binding = null;
    }
}
