package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.capability.CommittedSelection;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.session.server.ServerModelSession;
import com.elfmcys.ysm.network.protocol.PlayerStateValidator;
import com.elfmcys.ysm.network.protocol.RoamingDictionary;
import com.elfmcys.ysm.network.protocol.RoamingValues;
import com.elfmcys.ysm.network.protocol.SelectionCodec;
import com.elfmcys.ysm.proto.network.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public class PlayerStateHandlerDeltaTest {

    @Test
    void explicitEmptyEffectsAreAValidReplacementAndDoNotContainSelection() {
        var message = PlayerStateHandler.newDelta(7)
            .setState(EntityStateProto.newBuilder().setEffects(EffectStateSetProto.newBuilder().build()).build())
            .build();
        assertEquals(7, message.entityId());
        assertTrue(PlayerStateValidator.validEntityState(message.stateUnsafe(), false));
        assertFalse(message.stateUnsafe().hasGameplay());
        assertTrue(message.stateUnsafe().effectsUnsafe().effects().isEmpty());
    }

    @Test
    void controlFlagsAndDirectiveDoNotFabricateASelectionCommit() {
        var directive = PlayerStateHandler.directive(PublishedModelId.INTRINSIC_DEFAULT, "", 3, 9);
        assertTrue(directive.hasModel());
        assertTrue(directive.modelUnsafe().builtinDefault());
        assertEquals(9, directive.observedSelectionIntentId());
        assertEquals(3, directive.playerInstanceId());
    }

    @Test
    void switchDisabledRejectsWholeTextureChangeAndStillAcceptsStateAndSync() {
        var session = new ServerModelSession(CatalogSnapshot::empty, true);
        var selection = new CommittedSelection(PublishedModelId.model(ModelId.parse("fixture/model")), 3, session,
            new RoamingDictionary(new String[] {"v"}), new RoamingValues(new short[] {0}, new float[] {1}), "A", "");
        var delta = SelectionStateProto.newBuilder().setTextureId("B").setAnimation(SelectionCodec.animation("walk"))
            .setRoaming(RoamingStateProto.newBuilder().addIds(0).addValues(2).build()).build();
        var message = SelectionStateSyncProto.newBuilder().setEntityId(7).setIntentId(3).setState(delta).build();
        assertTrue(PlayerStateValidator.validSyncShape(message));
        assertFalse(PlayerStateHandler.acceptSelectionState(selection, session, message, false, null, null));
        assertEquals("A", selection.texture());
        assertEquals("", selection.animation());
        assertArrayEquals(new float[] {1F}, selection.roaming().snapshot().values());

        var sameTexture = SelectionStateSyncProto.newBuilder().setEntityId(7).setIntentId(3)
            .setState(SelectionStateProto.newBuilder().setTextureId("A").setAnimation(delta.animationUnsafe())
                .setRoaming(delta.roamingUnsafe()).build())
            .build();
        assertTrue(PlayerStateHandler.acceptSelectionState(selection, session, sameTexture, false, null, null));
        assertEquals("A", selection.texture());
        assertEquals("walk", selection.animation());
        assertArrayEquals(new float[] {2F}, selection.roaming().snapshot().values());
        var sync = SelectionStateSyncProto.newBuilder().setEntityId(7).setIntentId(3)
            .setSync(SyncArgumentsProto.newBuilder().addArguments(0.5F).build()).build();
        assertTrue(PlayerStateHandler.acceptSelectionState(selection, session, sync, false, null, null));
        assertTrue(PlayerStateHandler.acceptSelectionState(selection, session, message, true, null, null));
        assertEquals("B", selection.texture());
    }
}
