package com.elfmcys.ysm.capability;

import com.elfmcys.ysm.diagnostics.SyncTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.expression.host.EventArguments;
import com.elfmcys.ysm.info.roulette.forms.ConfigActionRoute;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.selection.ClientSelectionOwner;
import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.network.NetworkTrace;
import com.elfmcys.ysm.network.protocol.ExpressionProtocol;
import com.elfmcys.ysm.network.protocol.MessageDirection;
import com.elfmcys.ysm.network.protocol.RoamingValues;
import com.elfmcys.ysm.network.protocol.SelectionCodec;
import com.elfmcys.ysm.proto.network.ConfigActionEventProto;
import com.elfmcys.ysm.proto.network.EntityStateProto;
import com.elfmcys.ysm.proto.network.EntityStateSyncProto;
import com.elfmcys.ysm.proto.network.EntityTrackProto;
import com.elfmcys.ysm.proto.network.PlayerFlagsProto;
import com.elfmcys.ysm.proto.network.SelectionChangeProto;
import com.elfmcys.ysm.proto.network.SelectionStateSyncProto;
import com.elfmcys.ysm.util.CleanupFailures;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.Int2FloatOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.Connection;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;
import org.jetbrains.annotations.Nullable;
import us.hebi.quickbuf.ProtoMessage;

/** Owns live remote selections and pre-spawn assignments admitted by one client connection. */
@OnlyIn(Dist.CLIENT)
public final class ClientPlayerStateOwner implements AutoCloseable {
    private final ClientSelectionOwner selection;
    private final RemoteSyncBudget syncBudget = new RemoteSyncBudget();
    private final Map<Entity, PlayerAnimatableCapability> remoteSelections = new IdentityHashMap<>();
    private final Int2ObjectOpenHashMap<EntityPairing> entityPairings = new Int2ObjectOpenHashMap<>();
    private final Cache<Integer, PendingSelection> pendingSelections =
        CacheBuilder.newBuilder().expireAfterAccess(30, TimeUnit.SECONDS).build();
    private @Nullable Connection connection;
    private @Nullable ClientLevel level;
    private @Nullable ClientLevel unloadedLevel;

    public ClientPlayerStateOwner(Connection connection, ClientSelectionOwner selection) {
        this.connection = connection;
        this.selection = selection;
    }

    private static @Nullable ClientLevel connectionLevel(Connection owner) {
        return owner.getPacketListener() instanceof ClientPacketListener listener ? listener.getLevel() : null;
    }

    private @Nullable ClientLevel adoptLevel() {
        if (connection == null)
            return null;
        var current = connectionLevel(connection);
        if (unloadedLevel != null && current == unloadedLevel)
            return null;
        unloadedLevel = null;
        if (current != level) {
            releaseLevel();
            level = current;
        }
        return level;
    }

    private void subject(int id, boolean includeLocal, ProtoMessage<?> message, @Nullable TraceContext trace,
        Consumer<PlayerAnimatableCapability> apply) {
        var current = adoptLevel();
        if (current == null || !(current.getEntity(id) instanceof Player player) || !player.isAddedToWorld()) {
            dropped(trace, message, "missing-subject");
            return;
        }
        if (!includeLocal && player instanceof LocalPlayer)
            return;
        var capability = player.getCapability(PlayerAnimatableCapabilityProvider.CAP).orElse(null);
        if (capability == null) {
            dropped(trace, message, "missing-capability");
            return;
        }
        apply.accept(capability);
    }

    public void selection(SelectionChangeProto message, CommittedSelection selected, @Nullable TraceContext trace) {
        receiveSelection(message.selectionUnsafe().entityId(), message, selected, null, trace);
    }

    private void receiveSelection(int id, ProtoMessage<?> message, CommittedSelection selected,
        @Nullable EntityTrackProto track, @Nullable TraceContext trace) {
        var current = adoptLevel();
        if (current == null) {
            dropped(trace, message, "missing-level");
            return;
        }
        var entity = current.getEntity(id);
        if (entity instanceof LocalPlayer) {
            return;
        }
        if (entity == null || !entity.isAddedToWorld()) {
            var disabled = track == null ? null : Boolean.valueOf(track.flagsUnsafe().disabled());
            pendingSelections.asMap().compute(id, (key, previous) -> new PendingSelection(selected,
                disabled != null ? disabled : previous == null ? null : previous.disabled(), trace));
            return;
        }
        if (!(entity instanceof Player player)) {
            dropped(trace, message, "missing-subject");
            return;
        }
        var cap = player.getCapability(PlayerAnimatableCapabilityProvider.CAP).orElse(null);
        if (cap == null) {
            dropped(trace, message, "missing-capability");
            return;
        }
        cap.joined();
        if (track != null)
            applyTrack(cap, track, selected, trace);
        else
            applySelection(cap, selected, cap.stateTrace(trace));
    }

    private static boolean isForcedDefault(CommittedSelection selected) {
        return selected.intentId() == 0 && selected.model().isIntrinsicDefault();
    }

    private void applySelection(PlayerAnimatableCapability cap, CommittedSelection selected,
        @Nullable TraceContext trace) {
        cap.waitForAsyncUpdate();
        var previous = cap.remoteSelection();
        boolean sameSelection = cap.ownsRemoteSelection(syncBudget) && previous != null
            && previous.intentId() == selected.intentId() && previous.model().equals(selected.model())
            && Arrays.equals(previous.dictionary().names(), selected.dictionary().names());
        var operation = sameSelection ? cap.remoteSelectionOperation() : new Object();
        remoteSelections.put(cap.getEntity(), cap);
        cap.acceptRemoteSelection(selected, operation, syncBudget, trace);
        if (isForcedDefault(selected))
            cap.forceWorldIntrinsic();
        if (!sameSelection && trace != null && trace.enabled(TraceCategory.ENTITY))
            trace.info(TraceCategory.ENTITY,
                "remote-selection subject=" + cap.entityId() + " model=" + selected.model() + " intent="
                    + selected.intentId() + " result=accepted"
                    + (isForcedDefault(selected) ? " reason=server-default" : ""));
        PlayerStateTrace.texture(trace, cap.entityId(), selected);
    }

    public void selectionState(SelectionStateSyncProto message, @Nullable TraceContext trace) {
        subject(message.entityId(), false, message, trace, cap -> applySelectionState(cap, message, trace));
    }

    void applySelectionState(PlayerAnimatableCapability cap, SelectionStateSyncProto message,
        @Nullable TraceContext trace) {
        var subjectTrace = cap.stateTrace(trace);
        var selected = cap.remoteSelection();
        if (!cap.ownsRemoteSelection(syncBudget) || selected == null || selected.intentId() != message.intentId()) {
            dropped(trace, message, "selection-or-intent");
            if (message.hasSync())
                SyncTrace.remote(subjectTrace, SyncTrace.Stage.DROP, 1, cap.entityId(), message.intentId(),
                    "selection-or-intent");
            else if (message.hasState() && message.state().hasRoaming())
                PlayerStateTrace.dropped(subjectTrace, cap.entityId(), message.intentId(), 1, "selection-or-intent");
            return;
        }
        if (!message.hasState()) {
            cap.acceptRemoteSync(EventArguments.sync(new FloatArrayList(message.sync().arguments())));
            return;
        }
        var delta = message.state();
        final RoamingValues values;
        try {
            values = delta.hasRoaming() ? SelectionCodec.read(delta.roamingUnsafe(), selected.dictionary()) : null;
        } catch (IllegalArgumentException invalid) {
            dropped(trace, message, "invalid-state");
            PlayerStateTrace.dropped(subjectTrace, cap.entityId(), message.intentId(), 1, "invalid-state");
            return;
        }
        if (values != null)
            cap.updateRemoteRoamingVars(values);
        if (delta.hasTextureId()) {
            selected.texture(delta.textureIdUnsafe());
            var hash = selected.model() instanceof PublishedModelId.Model model ? model.hash() : null;
            cap.selectModel(hash, selected.texture(), cap.remoteSelectionOperation());
            PlayerStateTrace.texture(subjectTrace, cap.entityId(), selected);
        }
        if (delta.hasAnimation()) {
            selected.animation(delta.animationUnsafe().hasStopped() ? "" : delta.animationUnsafe().animationId());
            PlayerStateTrace.wheel(subjectTrace, cap.entityId(), selected, "accepted");
            cap.applyRemoteAnimation(selected, subjectTrace);
        }
    }

    public void entityState(EntityStateSyncProto message, @Nullable TraceContext trace) {
        subject(message.entityId(), true, message, trace,
            cap -> applyEntity(cap, message.stateUnsafe(), cap.stateTrace(trace)));
    }

    static void applyEntity(PlayerAnimatableCapability cap, EntityStateProto state, @Nullable TraceContext trace) {
        cap.waitForAsyncUpdate();
        cap.getStateTracker().updateProtocolState(state.hasGameplay() ? state.gameplayUnsafe() : null,
            state.hasEffects() ? state.effectsUnsafe() : null, true, trace);
    }

    public void track(EntityTrackProto message, CommittedSelection selected, @Nullable TraceContext trace) {
        receiveSelection(message.selectionUnsafe().entityId(), message, selected, message, trace);
    }

    void applyTrack(PlayerAnimatableCapability cap, EntityTrackProto message, CommittedSelection selected,
        @Nullable TraceContext trace) {
        var subjectTrace = cap.stateTrace(trace);
        applySelection(cap, selected, subjectTrace);
        applyEntity(cap, message.stateUnsafe(), subjectTrace);
        cap.setDisabled(message.flagsUnsafe().disabled());
    }

    public void flags(PlayerFlagsProto message, @Nullable TraceContext trace) {
        subject(message.entityId(), true, message, trace, cap -> cap.setDisabled(message.stateUnsafe().disabled()));
    }

    public void forceDefault(int entityId, long instanceId, long observedSelectionIntentId) {
        if (connection != null)
            selection.forceDefault(entityId, instanceId, observedSelectionIntentId);
    }

    public void directive(SelectionTarget target, long instanceId, long observedSelectionIntentId) {
        if (connection == null)
            return;
        selection.directive(target, instanceId, observedSelectionIntentId);
    }

    public void configAction(ConfigActionEventProto message, @Nullable TraceContext trace) {
        subject(message.subject().entityId(), true, message, trace, cap -> {
            cap.waitForAsyncUpdate();
            var runtime = cap.getExpressionRuntime();
            var target = cap.getModelRenderTarget();
            if (runtime.metadata().isEmpty() || target == null) {
                dropped(trace, message, "missing-config-target");
                return;
            }
            if (!ExpressionProtocol.matches(message.identity(), target.sharedSemantics())) {
                dropped(trace, message, "config-target-mismatch");
                return;
            }
            var action = message.action();
            var route = new ConfigActionRoute(action.buttonId(), action.formIndex());
            var generation = runtime.generation();
            if (action.hasBoolValue())
                cap.writeConfigBoolean(generation, route, action.boolValue());
            else if (action.hasF32Value())
                cap.writeConfigFloat(generation, route, action.f32Value());
            else if (action.hasLabelIndex())
                cap.executeConfigLabel(generation, route, action.labelName(), action.labelIndex());
        });
    }

    public void openEntityPairing(Connection source, int entityId, long pairingId, boolean attachExisting) {
        var current = connection == source ? adoptLevel() : null;
        if (current == null)
            return;
        var previous = entityPairings.get(entityId);
        if (previous != null && previous.id == pairingId)
            return;
        if (!attachExisting) {
            entityPairings.put(entityId, new EntityPairing(pairingId, null));
            return;
        }
        var subject = current.getEntity(entityId);
        if (subject != null && !(subject instanceof Player) && subject.isAddedToWorld())
            entityPairings.put(entityId, new EntityPairing(pairingId, subject));
        else
            entityPairings.remove(entityId);
    }

    public boolean entityModel(int entityId, long pairingId, boolean projectile, boolean revoked,
        @Nullable ModelId modelId, Int2FloatOpenHashMap variables) {
        return applyModel(entityId, pairingId, entity -> {
            if ((entity instanceof Projectile) != projectile)
                return;
            if (revoked) {
                revokeModel(entity);
                return;
            }
            entity.getCapability(ClientLazyCapabilityProvider.CAP).ifPresent(capability -> {
                if (projectile) {
                    var provider = capability.getProjectileAnimatableCapabilityProvider();
                    if (provider != null)
                        provider.initialize().assignModel(modelId, variables);
                } else {
                    capability.getVehicleAnimatableCapabilityProvider().initialize().assignModel(modelId, variables);
                }
            });
        });
    }

    private static void revokeModel(Entity entity) {
        if (entity instanceof Projectile)
            entity.getCapability(ProjectileAnimatableCapabilityProvider.CAP)
                .filter(ProjectileAnimatableCapability::isAssigned)
                .ifPresent(ProjectileAnimatableCapability::revokeModel);
        else
            entity.getCapability(VehicleAnimatableCapabilityProvider.CAP)
                .filter(VehicleAnimatableCapability::isAssigned).ifPresent(VehicleAnimatableCapability::revokeModel);
    }

    boolean applyModel(int entityId, long pairingId, Consumer<Entity> action) {
        var current = adoptLevel();
        if (current == null)
            return false;
        var pairing = entityPairings.get(entityId);
        if (pairing == null || pairing.id != pairingId)
            return false;
        var subject = pairing.subject;
        if (subject == null) {
            pairing.pending = action;
        } else {
            if (current.getEntity(entityId) != subject || !subject.isAddedToWorld()) {
                entityPairings.remove(entityId);
                return false;
            }
            action.accept(subject);
        }
        return true;
    }

    public void joined(ClientLevel joinedLevel, Entity entity) {
        if (adoptLevel() != joinedLevel || joinedLevel.getEntity(entity.getId()) != entity)
            return;
        var pairing = entityPairings.get(entity.getId());
        if (pairing != null) {
            if (entity instanceof Player || pairing.subject != null && pairing.subject != entity) {
                entityPairings.remove(entity.getId());
            } else if (pairing.subject == null) {
                pairing.subject = entity;
                var action = pairing.pending;
                pairing.pending = null;
                if (action != null)
                    action.accept(entity);
            }
        }
        var pending = pendingSelections.asMap().remove(entity.getId());
        if (pending == null || !(entity instanceof Player player))
            return;
        if (player instanceof LocalPlayer)
            return;
        player.getCapability(PlayerAnimatableCapabilityProvider.CAP).ifPresent(cap -> {
            cap.joined();
            if (pending.disabled() != null)
                cap.setDisabled(pending.disabled());
            applySelection(cap, pending.selected(), cap.stateTrace(pending.trace()));
        });
    }

    public void joinCancelled(ClientLevel joinedLevel, int entityId) {
        if (adoptLevel() == joinedLevel) {
            entityPairings.remove(entityId);
            pendingSelections.invalidate(entityId);
        }
    }

    public void entityRemoved(ClientLevel departingLevel, int entityId) {
        if (departingLevel == level)
            entityPairings.remove(entityId);
    }

    public void left(ClientLevel departingLevel, Entity entity) {
        if (departingLevel != level)
            return;
        var pairing = entityPairings.get(entity.getId());
        if (pairing != null && pairing.subject == entity)
            entityPairings.remove(entity.getId());
        if (departingLevel.getEntity(entity.getId()) == entity)
            pendingSelections.invalidate(entity.getId());
        var cap = remoteSelections.remove(entity);
        if (cap != null)
            cap.clearRemoteSelection(syncBudget);
    }

    public void unload(ClientLevel departing) {
        // A level unload event can precede the packet listener replacing its level reference.
        if (connection != null && connectionLevel(connection) == departing)
            unloadedLevel = departing;
        if (level == departing)
            releaseLevel();
    }

    private void releaseLevel() {
        level = null;
        pendingSelections.invalidateAll();
        Throwable failure = null;
        for (var pairing : entityPairings.values()) {
            var subject = pairing.subject;
            if (subject == null || !subject.isAddedToWorld())
                continue;
            try {
                revokeModel(subject);
            } catch (RuntimeException | Error cleanupFailure) {
                failure = CleanupFailures.merge(failure, cleanupFailure);
            }
        }
        entityPairings.clear();
        for (var cap : remoteSelections.values()) {
            try {
                cap.clearRemoteSelection(syncBudget);
            } catch (RuntimeException | Error cleanupFailure) {
                failure = CleanupFailures.merge(failure, cleanupFailure);
            }
        }
        remoteSelections.clear();
        if (failure instanceof RuntimeException runtime)
            throw runtime;
        if (failure instanceof Error error)
            throw error;
    }

    @Override
    public void close() {
        if (connection == null)
            return;
        connection = null;
        unloadedLevel = null;
        syncBudget.close();
        releaseLevel();
    }

    private static void dropped(@Nullable TraceContext trace, ProtoMessage<?> message, String reason) {
        NetworkTrace.dropped(trace, MessageDirection.SERVER_TO_CLIENT, message, reason);
    }

    private record PendingSelection(CommittedSelection selected, @Nullable Boolean disabled,
        @Nullable TraceContext trace) {
    }

    private static final class EntityPairing {
        private final long id;
        private @Nullable Entity subject;
        private @Nullable Consumer<Entity> pending;

        private EntityPairing(long id, @Nullable Entity subject) {
            this.id = id;
            this.subject = subject;
        }
    }
}
