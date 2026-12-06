package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.capability.*;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.*;
import com.elfmcys.ysm.model.session.server.ServerModelSession;
import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.model.storage.NamedRoamingSnapshot;
import com.elfmcys.ysm.network.protocol.*;
import com.elfmcys.ysm.proto.network.*;
import com.elfmcys.ysm.testutil.SelectionCatalogFixture;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SessionProtocolHandlerContractTest {
    private static CommittedSelection selected(ServerModelSession producer, long id, PublishedModelId model,
        float value) {
        return new CommittedSelection(model, id, producer,
            new RoamingDictionary(new String[] {"unknown-server-field", "missing"}),
            new RoamingValues(new short[] {0}, new float[] {value}), "unknown-texture", "unknown-animation");
    }

    @Test
    void businessRejectionReplacesTheProducerAndPublishesTheCommittedDefault() {
        var session = new ServerModelSession(CatalogSnapshot::empty, true);
        assertTrue(session.activate());
        session.commitCatalog(CatalogSnapshot.empty());
        var cap = new ModelInfoCapability();
        var model = PublishedModelId.model(ModelId.parse("fixture/absent"));
        for (var canSwitch : new boolean[] {false, true}) {
            long intent = canSwitch ? 4 : 2;
            cap.commitSelection(selected(session, intent - 1, model, 7));
            var request = change(42, selected(session, intent, model, 2));
            assertTrue(PlayerStateHandler.receiveSelection(42, 1, session, cap, request, canSwitch));
            var appearance = PlayerStateHandler.committedUpdate(42, cap);
            assertFalse(appearance.hasObservedSelectionIntentId());
            assertFalse(appearance.hasPlayerInstanceId());
            var publication = PlayerStateHandler.forcedDefault(appearance, 1, session.observedSelectionIntentId());
            assertEquals(1, publication.playerInstanceId().orElseThrow());
            assertTrue(publication.hasObservedSelectionIntentId());
            assertEquals(intent, publication.observedSelectionIntentId().orElseThrow());
            var wire = publication.selectionUnsafe();
            assertEquals(42, wire.entityId());
            assertEquals(0, wire.intentId());
            assertTrue(wire.modelUnsafe().builtinDefault());
            assertEquals("", wire.stateUnsafe().textureId().orElseThrow());
            assertTrue(wire.stateUnsafe().animationUnsafe().stopped());
            assertTrue(wire.roamingNames().isEmpty());
            assertTrue(wire.stateUnsafe().roamingUnsafe().values_().isEmpty());
            assertEquals(PublishedModelId.INTRINSIC_DEFAULT, cap.getModelId());
            assertFalse(cap.selection().accepts(session, intent - 1));
            assertFalse(cap.consumeDirty());
            assertFalse(PlayerStateHandler.receiveSelection(42, 1, session, cap, request, canSwitch));
            assertFalse(PlayerStateHandler.receiveSelection(42, 1, session, cap,
                change(42, selected(session, intent - 1, model, 1)), canSwitch));
        }
    }

    @Test
    void invalidSubjectWireAndZeroIntentDoNotSupersedeTheNextLegalRequest() {
        var session = new ServerModelSession(CatalogSnapshot::empty, true);
        session.activate();
        var cap = new ModelInfoCapability();
        var previous = selected(session, 1, PublishedModelId.model(ModelId.parse("fixture/old")), 1);
        cap.commitSelection(previous);
        var intrinsic = selected(session, 8, PublishedModelId.INTRINSIC_DEFAULT, 3);
        var malformed = SelectionChangeProto.newBuilder()
            .setSelection(SelectionProto.newBuilder().setEntityId(42).setIntentId(8).build()).setPlayerInstanceId(1)
            .build();
        var forged = SelectionChangeProto.newBuilder().setSelection(SelectionCodec.write(42, intrinsic))
            .setObservedSelectionIntentId(0).setPlayerInstanceId(1).build();
        for (var request : java.util.List.of(change(17, intrinsic), malformed,
            change(42, CommittedSelection.appearance(PublishedModelId.INTRINSIC_DEFAULT, "")), forged)) {
            assertFalse(PlayerStateHandler.receiveSelection(42, 1, session, cap, request, false));
            assertEquals(0, session.observedSelectionIntentId());
            assertSame(previous, cap.selection());
        }
        assertTrue(PlayerStateHandler.receiveSelection(42, 1, session, cap, change(42, intrinsic), false));
        var publication = PlayerStateHandler.committedUpdate(42, cap);
        assertFalse(publication.hasObservedSelectionIntentId());
        assertFalse(publication.hasPlayerInstanceId());
        assertEquals(8, publication.selectionUnsafe().intentId());
        assertTrue(cap.selection().accepts(session, 8));
        assertArrayEquals(new float[] {3, 0}, cap.selection().roaming().snapshot().values());
    }

    @Test
    void onlyTheCurrentAppliedInstanceCanAdvanceTheRequestWatermark() {
        var session = new ServerModelSession(CatalogSnapshot::empty, true);
        session.activate();
        var capability = new ModelInfoCapability();
        var ordinary = PublishedModelId.model(ModelId.parse("fixture/model"));
        var location = CatalogLocation.parse("local:model");
        var previous = new ModelInfoCapability();
        previous.setCommandSelection(ordinary, "kept", location);
        previous.commitSelection(selected(session, 1, ordinary, 7), location);
        capability.moveFrom(previous);
        assertEquals(ordinary, capability.getModelId());
        assertEquals("unknown-texture", capability.getSelectTexture());
        assertEquals(location, capability.selectionLocation());
        assertTrue(capability.isMandatory());
        assertEquals(0, capability.selection().intentId());
        assertFalse(capability.selection().accepts(session, 1));

        var selected = selected(session, 2, PublishedModelId.INTRINSIC_DEFAULT, 1);
        for (long invalid : new long[] {0, 1, 3, Long.MIN_VALUE}) {
            assertFalse(
                PlayerStateHandler.receiveSelection(42, 2, session, capability, change(42, invalid, selected), false));
        }
        assertFalse(PlayerStateHandler.receiveSelection(42, 2, session, capability,
            SelectionChangeProto.newBuilder().setSelection(SelectionCodec.write(42, selected)).build(), false));
        assertEquals(0, session.observedSelectionIntentId());
        assertEquals(ordinary, capability.getModelId());
        assertTrue(PlayerStateHandler.receiveSelection(42, 2, session, capability, change(42, 2, selected), false));
        assertEquals(2, session.observedSelectionIntentId());
        assertEquals(PublishedModelId.INTRINSIC_DEFAULT, capability.getModelId());
    }

    private static SelectionChangeProto change(int entityId, CommittedSelection selection) {
        return change(entityId, 1, selection);
    }

    private static SelectionChangeProto change(int entityId, long instanceId, CommittedSelection selection) {
        return SelectionChangeProto.newBuilder().setSelection(SelectionCodec.write(entityId, selection))
            .setPlayerInstanceId(instanceId).build();
    }

    @Test
    void positiveCounterExhaustionCannotWrapOrReplay() {
        var session = new ServerModelSession(CatalogSnapshot::empty, false);
        session.activate();
        assertFalse(session.observeSelectionRequest(0));
        assertFalse(session.observeSelectionRequest(Long.MIN_VALUE));
        assertTrue(session.observeSelectionRequest(Long.MAX_VALUE));
        assertFalse(session.observeSelectionRequest(1));
        session.close();
        assertFalse(session.observeSelectionRequest(Long.MAX_VALUE));
    }

    @Test
    void invalidNumericBatchCannotPartiallyMutateTextureAnimationOrValues() {
        var session = new ServerModelSession(CatalogSnapshot::empty, true);
        var current = selected(session, 1, PublishedModelId.INTRINSIC_DEFAULT, 7);
        for (var invalid : new RoamingStateProto[] {
            RoamingStateProto.newBuilder().addIds(0, 2).addValues(9F, 10F).build(),
            RoamingStateProto.newBuilder().addIds(0, 1).addValues(9F, Float.NaN).build()}) {
            var delta = SelectionStateProto.newBuilder().setTextureId("changed")
                .setAnimation(SelectionCodec.animation("changed")).setRoaming(invalid).build();
            assertTrue(PlayerStateValidator.validSelectionStateShape(delta, false));
            assertThrows(IllegalArgumentException.class, () -> SelectionCodec.apply(current, delta));
            assertEquals("unknown-texture", current.texture());
            assertEquals("unknown-animation", current.animation());
            assertArrayEquals(new float[] {7, 0}, current.roaming().snapshot().values());
        }
    }

    @Test
    void producerRetirementRetainsAppearanceAndDropsDictionaryValuesAndAnimation() {
        var session = new ServerModelSession(CatalogSnapshot::empty, true);
        var cap = new ModelInfoCapability();
        cap.commitSelection(selected(session, 1, PublishedModelId.INTRINSIC_DEFAULT, 7));
        cap.retireProducer(new Object());
        assertEquals(1, cap.selection().intentId());
        cap.retireProducer(session);
        assertEquals(0, cap.selection().intentId());
        assertEquals(0, cap.selection().dictionary().size());
        assertEquals("unknown-texture", cap.selection().texture());
        assertEquals("", cap.selection().animation());
    }

    @Test
    void directiveResponseMatchesTheCurrentlyCommittedModelAndExactTexture(@TempDir Path output) throws Exception {
        var savedAddress = CatalogLocation.parse("local:folder/Old.ysm");
        var currentAddress = CatalogLocation.parse("local:folder/Moved.ysm");
        var b = SelectionCatalogFixture.openModel(output, currentAddress);
        try (var ignored = b.representation()) {
            var member = SelectionCatalogFixture.record(b, currentAddress);
            var catalog = SelectionCatalogFixture.snapshot(member);
            var session = new ServerModelSession(() -> catalog, true);
            assertTrue(session.activate());
            session.commitCatalog(catalog);
            var cap = new ModelInfoCapability();
            var model = PublishedModelId.model(b.modelId());
            cap.setCommandSelection(model, "", savedAddress);
            assertFalse(
                PlayerStateHandler.receiveSelection(42, 1, session, cap, response(b.modelId(), "other", 1), false));
            assertEquals("", cap.getSelectTexture());
            assertEquals(0, cap.selection().intentId());

            cap.setCommandSelection(PublishedModelId.model(ModelId.parse("fixture/c")), "C", currentAddress);
            assertFalse(PlayerStateHandler.receiveSelection(42, 1, session, cap, response(b.modelId(), "", 2), false));
            assertEquals("C", cap.getSelectTexture());
            cap.setCommandSelection(model, "", savedAddress);
            assertTrue(PlayerStateHandler.receiveSelection(42, 1, session, cap, response(b.modelId(), "", 3), false));
            var result = PlayerStateHandler.committedUpdate(42, cap);
            assertFalse(result.directiveResponse());
            assertEquals(3, result.selectionUnsafe().intentId());
            assertEquals(b.modelId(), ModelReferenceCodec.read(result.selectionUnsafe().modelUnsafe()));
            assertArrayEquals(new float[] {9F}, cap.selection().roaming().snapshot().values());
            assertTrue(cap.selection().accepts(session, 3));
            assertEquals(savedAddress, cap.selectionLocation());
            assertTrue(cap.isMandatory());
            assertFalse(cap.consumeDirty());

            session.commitCatalog(CatalogSnapshot.empty());
            assertFalse(PlayerStateHandler.receiveSelection(42, 1, session, cap, response(b.modelId(), "", 4), false));
            assertEquals(3, cap.selection().intentId());
            session.close();
            assertFalse(PlayerStateHandler.receiveSelection(42, 1, session, cap, response(b.modelId(), "", 5), false));
            assertEquals(model, cap.getModelId());
        }
    }

    private static SelectionChangeProto response(ModelId model, String texture, long intent) {
        return SelectionIntentProtocolTest.roundTripSelectionChange(42, 1, new SelectionTarget(model, texture), intent,
            new NamedRoamingSnapshot(new String[] {"v"}, new float[] {9F}), new RoamingDictionary(new String[] {"v"}),
            true);
    }
}
