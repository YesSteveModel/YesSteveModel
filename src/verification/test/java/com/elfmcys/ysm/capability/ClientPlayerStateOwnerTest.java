package com.elfmcys.ysm.capability;

import com.electronwill.nightconfig.core.CommentedConfig;
import com.elfmcys.ysm.config.ClientConfig;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import com.elfmcys.ysm.expression.host.EventArguments;
import com.elfmcys.ysm.expression.host.PlayerQueryAccess;
import com.elfmcys.ysm.expression.host.PlayerQueryProjection;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.network.ProtocolBuffer;
import com.elfmcys.ysm.network.protocol.RoamingDictionary;
import com.elfmcys.ysm.network.protocol.RoamingValues;
import com.elfmcys.ysm.network.protocol.SelectionCodec;
import com.elfmcys.ysm.proto.network.EffectStateProto;
import com.elfmcys.ysm.proto.network.EffectStateSetProto;
import com.elfmcys.ysm.proto.network.EntityStateProto;
import com.elfmcys.ysm.proto.network.EntityTrackProto;
import com.elfmcys.ysm.proto.network.GameplayStateProto;
import com.elfmcys.ysm.proto.network.PlayerFlagsStateProto;
import com.elfmcys.ysm.proto.network.RoamingStateProto;
import com.elfmcys.ysm.proto.network.SelectionChangeProto;
import com.elfmcys.ysm.proto.network.SelectionStateProto;
import com.elfmcys.ysm.proto.network.SelectionStateSyncProto;
import com.elfmcys.ysm.proto.network.SyncArgumentsProto;
import com.elfmcys.ysm.util.UnsafeUtil;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.SharedConstants;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.Entity;
import net.minecraftforge.common.ForgeConfigSpec;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ClientPlayerStateOwnerTest {
    private static final int ENTITY_ID = 31;
    private static final ModelId MODEL = ModelId.fromHash(new Hash256(new byte[Hash256.SIZE]));

    private Field clientInstance;
    private Object oldClient;

    @BeforeEach
    void installHeadlessMinecraft() throws Exception {
        SharedConstants.tryDetectVersion();
        var bootstrapped = field(Bootstrap.class, "isBootstrapped");
        var previous = bootstrapped.getBoolean(null);
        bootstrapped.setBoolean(null, true);
        try {
            BuiltInRegistries.REGISTRY.size();
            clientInstance = field(Minecraft.class, "instance");
            oldClient = clientInstance.get(null);
            clientInstance.set(null, allocate(Minecraft.class));
            var loader = ClientPlayerStateOwnerTest.class.getClassLoader();
            Class.forName(ProbeLevel.class.getName(), true, loader);
            Class.forName(ProbePlayer.class.getName(), true, loader);
            Class.forName(ProbeEntity.class.getName(), true, loader);
            Class.forName(LocalPlayer.class.getName(), true, loader);
            Class.forName(ClientPacketListener.class.getName(), true, loader);
        } finally {
            bootstrapped.setBoolean(null, previous);
        }
    }

    @AfterEach
    void restoreMinecraft() throws Exception {
        if (clientInstance != null)
            clientInstance.set(null, oldClient);
    }

    @Test
    void retiringAnOldConnectionReleasesOnlyItsOwnRemoteSelectionAndSyncs() throws Exception {
        try (var a = Fixture.create(); var b = Fixture.create()) {
            a.spawn();
            b.spawn();
            var sameIntentA = a.acceptSelection();
            var sameIntentB = b.acceptSelection();
            a.sendSync();
            b.sendSync();
            var aBudget = budget(a.owner());
            var bBudget = budget(b.owner());
            assertEquals(1, aBudget.pendingSyncs());
            assertEquals(1, bBudget.pendingSyncs());

            a.owner().close();
            a.owner().close();
            a.owner().selectionState(sync(), null);
            b.owner().left(a.level(), a.player());
            b.owner().unload(a.level());

            assertFalse(aBudget.isActive());
            assertEquals(0, aBudget.pendingSyncs());
            assertNull(a.player().state.remoteSelection());
            assertTrue(bBudget.isActive());
            assertEquals(1, bBudget.pendingSyncs());
            assertNotSame(sameIntentA, b.player().state.remoteSelection());
            assertSame(sameIntentB, b.player().state.remoteSelection());
        }
    }

    @Test
    void lateEntityEventsFromAnOldWorldCannotConsumeTheReplacementPendingModel() throws Exception {
        try (var a = Fixture.create(); var b = Fixture.create()) {
            var old = modelSubject();
            var replacement = modelSubject();
            var aApplied = new ArrayList<Entity>();
            var bApplied = new ArrayList<Entity>();
            a.owner().openEntityPairing(a.connection(), ENTITY_ID, 1, false);
            b.owner().openEntityPairing(a.connection(), ENTITY_ID, 1, false);
            assertFalse(b.owner().applyModel(ENTITY_ID, 1, bApplied::add));
            b.owner().openEntityPairing(b.connection(), ENTITY_ID, 1, false);
            assertTrue(a.owner().applyModel(ENTITY_ID, 1, aApplied::add));
            assertTrue(b.owner().applyModel(ENTITY_ID, 1, bApplied::add));
            a.owner().close();

            a.level().spawned = old;
            a.owner().joined(a.level(), old);
            b.owner().joined(a.level(), old);
            b.owner().left(a.level(), old);
            b.owner().unload(a.level());
            assertTrue(aApplied.isEmpty());
            assertTrue(bApplied.isEmpty());

            b.level().spawned = replacement;
            b.owner().joined(b.level(), replacement);
            assertEquals(List.of(replacement), bApplied);
            replacement.onRemovedFromWorld();
        }
    }

    @Test
    void rejectsOldPairingAcrossRemoveReentryAndLevelReplacement() throws Exception {
        try (var fixture = Fixture.create()) {
            var owner = fixture.owner();
            var level = fixture.level();
            var old = modelSubject();
            var replacement = modelSubject();
            var applied = new ArrayList<Entity>();
            level.spawned = old;
            assertFalse(owner.applyModel(ENTITY_ID, 1, applied::add));
            owner.openEntityPairing(fixture.connection(), ENTITY_ID, 1, true);
            assertTrue(owner.applyModel(ENTITY_ID, 1, applied::add));
            assertEquals(List.of(old), applied);

            owner.entityRemoved(level, ENTITY_ID);
            assertFalse(owner.applyModel(ENTITY_ID, 1, applied::add));
            owner.openEntityPairing(fixture.connection(), ENTITY_ID, 2, false);
            assertFalse(owner.applyModel(ENTITY_ID, 1, applied::add));
            assertTrue(owner.applyModel(ENTITY_ID, 2, entity -> fail("Only the last full update should survive")));
            assertTrue(owner.applyModel(ENTITY_ID, 2, applied::add));
            assertEquals(List.of(old), applied);
            owner.left(level, old);
            level.spawned = replacement;
            owner.joined(level, replacement);
            assertEquals(List.of(old, replacement), applied);
            assertFalse(owner.applyModel(ENTITY_ID, 1, applied::add));

            replacement.onRemovedFromWorld();
            owner.unload(level);
            owner.openEntityPairing(fixture.connection(), ENTITY_ID, 3, false);
            assertFalse(owner.applyModel(ENTITY_ID, 3, applied::add));
            var otherLevel = allocate(ProbeLevel.class);
            field(ClientPacketListener.class, "level").set(fixture.listener(), otherLevel);
            owner.openEntityPairing(fixture.connection(), ENTITY_ID, 4, false);
            assertFalse(owner.applyModel(ENTITY_ID, 2, applied::add));
            assertTrue(owner.applyModel(ENTITY_ID, 4, applied::add));
        }
    }

    @Test
    void doesNotReopenAnUnspawnedOrCancelledPairing() throws Exception {
        try (var fixture = Fixture.create()) {
            var owner = fixture.owner();
            var level = fixture.level();
            var applied = new ArrayList<Entity>();
            owner.openEntityPairing(fixture.connection(), ENTITY_ID, 1, true);
            assertFalse(owner.applyModel(ENTITY_ID, 1, applied::add));
            owner.openEntityPairing(fixture.connection(), ENTITY_ID, 2, false);
            assertTrue(owner.applyModel(ENTITY_ID, 2, applied::add));
            owner.joinCancelled(level, ENTITY_ID);
            assertFalse(owner.applyModel(ENTITY_ID, 2, applied::add));
            owner.openEntityPairing(fixture.connection(), ENTITY_ID, 3, false);
            assertTrue(owner.applyModel(ENTITY_ID, 3, applied::add));
            owner.entityRemoved(level, ENTITY_ID);
            assertFalse(owner.applyModel(ENTITY_ID, 3, applied::add));
            level.spawned = modelSubject();
            owner.joined(level, level.spawned);
            assertTrue(applied.isEmpty());
        }
    }

    @Test
    void decodedProducerCompletesTheSameWireModelWithItsOwnOperationAndInitialValues() throws Exception {
        try (var fixture = Fixture.create()) {
            fixture.spawn();
            var capability = fixture.player.state;
            var model = PublishedModelId.model(MODEL);
            fixture.acceptSelection(CommittedSelection.appearance(model, ""));
            var provisional = capability.remoteSelectionOperation();
            var producer = new CommittedSelection(model, 17, null, new RoamingDictionary(new String[] {"x"}),
                new RoamingValues(new short[] {0}, new float[] {23}), "", "");
            fixture.acceptSelection(producer);
            var completed = capability.remoteSelectionOperation();
            assertNotSame(provisional, completed);
            assertEquals(17, capability.remoteSelection().intentId());
            assertArrayEquals(new String[] {"x"}, capability.remoteSelection().dictionary().names());
            assertArrayEquals(new float[] {23}, capability.remoteSelection().roaming().snapshot().values());

            fixture.acceptSelection(producer);
            assertSame(completed, capability.remoteSelectionOperation());
        }
    }

    @Test
    void separatesAppliedSnapshotFieldsAndSameIntentTextureChanges() throws Exception {
        var previous = ClientConfig.DISABLE_OTHER_MODEL;
        var config = new ForgeConfigSpec.Builder();
        ClientConfig.DISABLE_OTHER_MODEL = config.define("DisableOtherModel", false);
        config.build().setConfig(CommentedConfig.inMemory());
        try (var log = new TraceTestScope(); var fixture = Fixture.create()) {
            var scope = log.client();
            scope.set(TraceCategory.ENTITY, true);
            scope.set(TraceCategory.NETWORK, true);
            var capability = fixture.player.state;
            scope.panelTarget(capability.traceSubject());
            var trace = scope.context();
            var speed = net.minecraft.world.effect.MobEffects.MOVEMENT_SPEED;
            var selection = new CommittedSelection(PublishedModelId.model(MODEL), 1, null,
                new RoamingDictionary(new String[] {"x"}), new RoamingValues(new short[] {0}, new float[] {1F}),
                "first", "wave");
            var gameplay = GameplayStateProto.newBuilder().setFlying(true).setExperienceLevel(5).setFoodLevel(20)
                .setHealth(12).setMaxHealth(20).setMoveXQ7(1).setMoveYQ7(2).setMoveZQ7(3).setShieldCooldown(true);
            var snapshot = EntityTrackProto.newBuilder().setSelection(SelectionCodec.write(ENTITY_ID, selection))
                .setState(EntityStateProto.newBuilder().setGameplay(gameplay.build())
                    .setEffects(EffectStateSetProto.newBuilder()
                        .addEffects(EffectStateProto.newBuilder().setEffectId("minecraft:speed").setLevel(1).build())
                        .build())
                    .build())
                .setFlags(PlayerFlagsStateProto.newBuilder().build()).build();

            fixture.owner().applyTrack(capability, snapshot, selection, trace);
            assertSame(selection, capability.remoteSelection());
            assertEquals(12, capability.getStateTracker().health());
            assertEquals(1, capability.getStateTracker().getEffectLevel(speed));
            assertEquals("idle", capability.getExtraAnimationName());
            assertFalse(capability.isPlayingExtraAnimation());
            var operation = capability.remoteSelectionOperation();

            var delta = SelectionStateSyncProto.newBuilder().setEntityId(ENTITY_ID).setIntentId(1);
            fixture.owner().applySelectionState(capability,
                delta.setState(SelectionStateProto.newBuilder().setTextureId("second").build()).build(), trace);
            var invalidRoaming = RoamingStateProto.newBuilder().addIds(1).addValues(2F).build();
            fixture.owner().applySelectionState(capability,
                delta
                    .setState(
                        SelectionStateProto.newBuilder().setTextureId("rejected").setRoaming(invalidRoaming).build())
                    .build(),
                trace);
            ClientPlayerStateOwner.applyEntity(
                capability, EntityStateProto.newBuilder()
                    .setGameplay(GameplayStateProto.newBuilder().setHealth(11).build()).build(),
                capability.stateTrace(trace));

            assertEquals(11, capability.getStateTracker().health());
            assertEquals("second", selection.texture());
            assertSame(operation, capability.remoteSelectionOperation());
            assertEquals(1F, selection.roaming().snapshot().values()[0]);
            log.flush();
            var info = log.events().stream().filter(event -> event.getLevel() == Level.INFO)
                .map(event -> event.getMessage().getFormattedMessage()).toList();
            assertEquals(1, info.stream().filter(line -> line.contains("remote-selection subject=")).count());
            assertEquals(2, log.count(Level.INFO, "remote-texture"));
            assertEquals(1,
                info.stream()
                    .filter(line -> line.startsWith("[ANIMATION]")
                        && line.contains("remote-wheel subject=" + ENTITY_ID + " intent=1 result=accepted wheel=wave"))
                    .count());
            assertTrue(
                info.stream().noneMatch(line -> line.contains("remote-wheel") && line.contains("result=applied")));
            assertEquals(1, log.count(Level.INFO, "roam-accept"));
            assertEquals(1, log.count(Level.INFO, "roam-wait"));
            assertEquals(0, log.count(Level.INFO, "roam-apply"));
            assertEquals(2, log.count(Level.INFO, "gameplay-apply"));
            assertEquals(10, log.count(Level.INFO, "gameplay-cols"));
            assertEquals(1, log.count(Level.INFO, "effects-apply"));
            assertEquals(1, log.count(Level.INFO, "effects-entries"));
            assertTrue(info.stream().filter(line -> line.contains("gameplay-apply") || line.contains("effects-apply"))
                .allMatch(line -> line.startsWith("[ANIMATION]")));
            assertTrue(info.stream().anyMatch(line -> line.contains("invalid-state")));
        } finally {
            ClientConfig.DISABLE_OTHER_MODEL = previous;
        }
    }

    private static RemoteSyncBudget budget(ClientPlayerStateOwner owner) throws Exception {
        return (RemoteSyncBudget)field(ClientPlayerStateOwner.class, "syncBudget").get(owner);
    }

    private static SelectionStateSyncProto sync() {
        return SelectionStateSyncProto.newBuilder().setEntityId(ENTITY_ID).setIntentId(1)
            .setSync(SyncArgumentsProto.newBuilder().build()).build();
    }

    private static Field field(Class<?> owner, String name) throws Exception {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static <T> T allocate(Class<T> owner) throws InstantiationException {
        return owner.cast(UnsafeUtil.getUnsafe().allocateInstance(owner));
    }

    private static ProbeEntity modelSubject() throws InstantiationException {
        var entity = allocate(ProbeEntity.class);
        entity.setId(ENTITY_ID);
        entity.onAddedToWorld();
        return entity;
    }

    private record Fixture(ClientPlayerStateOwner owner, ProbeLevel level, ProbePlayer player,
        ClientPacketListener listener, Connection connection) implements AutoCloseable {
        static Fixture create() throws Exception {
            var level = allocate(ProbeLevel.class);
            var player = allocate(ProbePlayer.class);
            player.world = level;
            player.setId(ENTITY_ID);
            player.query = PlayerQueryProjection.MISSING;
            player.state = new PlayerAnimatableCapability(player);
            var listener = allocate(ClientPacketListener.class);
            field(ClientPacketListener.class, "level").set(listener, level);
            var connection = new Connection(PacketFlow.CLIENTBOUND) {
                @Override
                public PacketListener getPacketListener() {
                    return listener;
                }
            };
            return new Fixture(new ClientPlayerStateOwner(connection, null), level, player, listener, connection);
        }

        void spawn() {
            level.spawned = player;
        }

        CommittedSelection acceptSelection() throws Exception {
            var selected = new CommittedSelection(PublishedModelId.model(MODEL), 1, null,
                new RoamingDictionary(new String[0]), new RoamingValues(new short[0], new float[0]), "", "");
            return acceptSelection(selected);
        }

        CommittedSelection acceptSelection(CommittedSelection selected) throws Exception {
            var message =
                SelectionChangeProto.newBuilder().setSelection(SelectionCodec.write(ENTITY_ID, selected)).build();
            final CommittedSelection decoded;
            try (var bytes = ProtocolBuffer.serialize(message)) {
                var wire = ProtocolBuffer.parse(bytes, SelectionChangeProto::parseFrom);
                decoded = SelectionCodec.read(wire.selectionUnsafe(), null);
            }
            // Plain JUnit has no Forge CapabilityToken transformer. Use the application entry after lookup.
            var apply = ClientPlayerStateOwner.class.getDeclaredMethod("applySelection",
                PlayerAnimatableCapability.class, CommittedSelection.class, TraceContext.class);
            apply.setAccessible(true);
            apply.invoke(owner, player.state, decoded, null);
            return decoded;
        }

        void sendSync() {
            player.state.acceptRemoteSync(EventArguments.sync(new FloatArrayList()));
        }

        @Override
        public void close() {
            owner.close();
        }
    }

    private static final class ProbeLevel extends ClientLevel {
        private Entity spawned;

        private ProbeLevel() {
            super(null, null, null, null, 0, 0, null, null, false, 0);
        }

        @Override
        public Entity getEntity(int id) {
            return id == ENTITY_ID ? spawned : null;
        }
    }

    private static final class ProbeEntity extends Entity {
        private ProbeEntity() {
            super(null, null);
        }

        @Override
        protected void defineSynchedData() {}

        @Override
        protected void readAdditionalSaveData(CompoundTag tag) {}

        @Override
        protected void addAdditionalSaveData(CompoundTag tag) {}
    }

    private static final class ProbePlayer extends RemotePlayer implements PlayerQueryAccess {
        private ProbeLevel world;
        private PlayerQueryProjection query;
        private PlayerAnimatableCapability state;

        private ProbePlayer() {
            super(null, null);
        }

        @Override
        public ClientLevel level() {
            return world;
        }

        @Override
        public PlayerQueryProjection ysm$playerQueryProjection() {
            return query;
        }

        @Override
        public void ysm$playerQueryProjection(PlayerQueryProjection projection) {
            query = projection;
        }
    }
}
