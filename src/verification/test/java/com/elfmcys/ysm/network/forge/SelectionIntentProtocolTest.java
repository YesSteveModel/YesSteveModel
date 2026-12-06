package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.model.selection.SelectionTarget;
import com.elfmcys.ysm.capability.CommittedSelection;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.network.ProtocolBuffer;
import com.elfmcys.ysm.network.protocol.*;
import com.elfmcys.ysm.proto.network.*;
import com.elfmcys.ysm.model.storage.NamedRoamingSnapshot;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public class SelectionIntentProtocolTest {
    public static SelectionProto roundTripSelection(int entityId, SelectionTarget target, long intentId,
        NamedRoamingSnapshot initial, RoamingDictionary dictionary) {
        return roundTripSelectionChange(entityId, 1, target, intentId, initial, dictionary, false).selectionUnsafe();
    }

    public static SelectionChangeProto roundTripSelectionChange(int entityId, long playerInstanceId,
        SelectionTarget target, long intentId, NamedRoamingSnapshot initial, RoamingDictionary dictionary,
        boolean directiveResponse) {
        var message = ClientProtocolGateway.prepareSelection(entityId, playerInstanceId, target, intentId, initial,
            dictionary, directiveResponse);
        try (var bytes = ProtocolBuffer.serialize(message)) {
            return ProtocolBuffer.parse(bytes, SelectionChangeProto::parseFrom);
        }
    }

    @Test
    void completeSelectionRoundTripsPositiveIntentAndDeclarationDictionary() {
        var wire = roundTripSelection(42, new SelectionTarget(null, "unknown"), Long.MAX_VALUE,
            new NamedRoamingSnapshot(new String[] {"a"}, new float[] {-0F}),
            new RoamingDictionary(new String[] {"a", "missing"}));
        var selected = SelectionCodec.read(wire, null);
        assertEquals(Long.MAX_VALUE, selected.intentId());
        assertEquals("unknown", selected.texture());
        assertArrayEquals(new String[] {"a", "missing"}, selected.dictionary().names());
        var roaming = selected.roaming().snapshot();
        assertArrayEquals(new short[] {0, 1}, roaming.ids());
        assertEquals(Float.floatToRawIntBits(-0F), Float.floatToRawIntBits(roaming.values()[0]));
        assertEquals(0, Float.floatToRawIntBits(roaming.values()[1]));
    }

    @Test
    void negativeIntentsAndInvalidInitialNamesFailBeforeLocalCommit() {
        assertThrows(IllegalArgumentException.class,
            () -> ClientProtocolGateway.prepareSelection(42, 1, new SelectionTarget(null, ""), -1,
                new NamedRoamingSnapshot(new String[0], new float[0]), new RoamingDictionary(new String[0]), false));
        assertThrows(IllegalArgumentException.class,
            () -> ClientProtocolGateway.prepareSelection(42, 1, new SelectionTarget(null, ""), 1,
                new NamedRoamingSnapshot(new String[] {"unknown"}, new float[] {1}),
                new RoamingDictionary(new String[] {"a"}), false));
    }

    @Test
    void noProducerRequiresEmptyDictionaryAndValues() {
        assertThrows(IllegalArgumentException.class,
            () -> new CommittedSelection(com.elfmcys.ysm.model.domain.PublishedModelId.INTRINSIC_DEFAULT, 0, null,
                new RoamingDictionary(new String[] {"a"}), new RoamingValues(new short[0], new float[0]), "", ""));
    }

    @Test
    void largestLegalDirectiveRoundTripsWithinTheOriginalBudget() {
        var model = ModelId.parse("a".repeat(32) + "/" + "b".repeat(32) + "@1.0.0+" + "c".repeat(122));
        assertEquals(194, model.bytes().length);
        var texture = "模".repeat(85) + "B";
        var directive =
            PlayerStateHandler.directive(PublishedModelId.model(model), texture, Long.MAX_VALUE, Long.MAX_VALUE);
        var budget =
            ProtocolMessages.REGISTRY.find(ProtocolMessages.SELECTION_DIRECTIVE_ID).orElseThrow().maxEncodedBytes();
        assertEquals(512, budget);
        try (var bytes = ProtocolBuffer.serialize(directive)) {
            assertEquals(479, bytes.size());
            var decoded = ProtocolBuffer.parse(bytes, SelectionDirectiveProto::parseFrom);
            assertEquals(model, ModelReferenceCodec.read(decoded.modelUnsafe()));
            assertEquals(texture, decoded.textureId());
            assertEquals(Long.MAX_VALUE, decoded.observedSelectionIntentId());
            assertEquals(Long.MAX_VALUE, decoded.playerInstanceId());
        }
    }
}
