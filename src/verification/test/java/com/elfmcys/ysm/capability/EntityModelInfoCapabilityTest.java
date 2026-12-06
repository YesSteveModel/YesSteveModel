package com.elfmcys.ysm.capability;

import com.elfmcys.ysm.model.catalog.snapshot.CatalogAccess;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogEntry;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogRecord;
import com.elfmcys.ysm.model.catalog.snapshot.CatalogSnapshot;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelScanReport;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.testutil.SelectionCatalogFixture;
import it.unimi.dsi.fastutil.objects.Object2FloatMaps;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;
import net.minecraft.nbt.CompoundTag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import static org.junit.jupiter.api.Assertions.*;

class EntityModelInfoCapabilityTest {
    private static final ModelId A = id(1);
    private static final ModelId B = id(2);
    private static final CatalogLocation HOME = CatalogLocation.parse("local:pack/Horse.ysm");
    private static final CatalogLocation MOVED = CatalogLocation.parse("local:moved/Other.ysm");
    private static final String VALUE = "variable.shared";

    @ParameterizedTest
    @MethodSource("capabilities")
    void recoversRestrictedReplacementAtOriginalAddressAndDropsPreviousVariables(
        Supplier<EntityModelInfoCapability> create) {
        var state = create.get();
        assertTrue(state.assign(PublishedModelId.model(A), HOME, Object2FloatMaps.singleton(VALUE, 11F)));
        var restricted = restrictedB();
        var sameId = SelectionCatalogFixture.record(A, MOVED);
        assertFalse(state.recover(SelectionCatalogFixture.snapshot(sameId, restricted)));
        assertEquals(HOME, state.assignment().location());
        assertEquals(11F, state.assignment().variables().getFloat(VALUE));

        var restored = create.get();
        restored.deserializeNBT(state.serializeNBT());
        assertEquals(state.assignment(), restored.assignment());
        var replacement = SelectionCatalogFixture.snapshot(restricted);
        assertTrue(restored.recover(replacement));
        assertEquals(PublishedModelId.model(B), restored.getOwnerModelId());
        assertEquals(HOME, restored.assignment().location());
        assertTrue(restored.assignment().variables().isEmpty());
        assertFalse(restored.recover(replacement));
        var reloadedB = create.get();
        reloadedB.deserializeNBT(restored.serializeNBT());
        assertEquals(restored.assignment(), reloadedB.assignment());
    }

    @ParameterizedTest
    @MethodSource("capabilities")
    void confirmedAbsenceEndsRecoveryAcrossReappearanceAndSave(Supplier<EntityModelInfoCapability> create) {
        var state = create.get();
        state.assign(PublishedModelId.model(A), HOME, Object2FloatMaps.singleton(VALUE, 11F));
        assertFalse(state.recover(CatalogSnapshot.empty()));
        assertTrue(state.isInitialized());
        assertTrue(state.recover(confirmedEmpty()));
        assertNull(state.assignment());

        var replacement = SelectionCatalogFixture.snapshot(restrictedB());
        assertFalse(state.recover(replacement));
        var restored = create.get();
        restored.deserializeNBT(state.serializeNBT());
        assertFalse(restored.recover(replacement));
        assertNull(restored.assignment());
    }

    @ParameterizedTest
    @MethodSource("capabilities")
    void keepsIntrinsicAssignmentAndReadsLegacyOrdinaryIdWithoutAnAddress(Supplier<EntityModelInfoCapability> create) {
        var state = create.get();
        state.assign(PublishedModelId.INTRINSIC_DEFAULT, HOME, Object2FloatMaps.emptyMap());
        assertFalse(state.recover(confirmedEmpty()));
        var restored = create.get();
        restored.deserializeNBT(state.serializeNBT());
        assertEquals(PublishedModelId.INTRINSIC_DEFAULT, restored.getOwnerModelId());
        assertNull(restored.assignment().location());

        var legacy = new CompoundTag();
        legacy.putBoolean("initialized", true);
        legacy.putString("owner_model_id", A.toString());
        restored.deserializeNBT(legacy);
        assertFalse(restored.recover(SelectionCatalogFixture.snapshot(restrictedB())));
        assertEquals(PublishedModelId.model(A), restored.getOwnerModelId());
        assertNull(restored.assignment().location());
        assertTrue(restored.recover(confirmedEmpty()));
    }

    private static CatalogRecord restrictedB() {
        var record = SelectionCatalogFixture.record(B, HOME);
        var entry = new CatalogEntry(B, record.entry().path(), CatalogAccess.AUTHORIZED, record.entry().presentation());
        return new CatalogRecord(entry, HOME, record.binding());
    }

    private static CatalogSnapshot confirmedEmpty() {
        return new CatalogSnapshot(Map.of(), null, List.of(), ModelScanReport.empty(), true);
    }

    private static ModelId id(int value) {
        var bytes = new byte[Hash256.SIZE];
        bytes[0] = (byte)value;
        return ModelId.fromHash(new Hash256(bytes));
    }

    private static Stream<Supplier<EntityModelInfoCapability>> capabilities() {
        return Stream.of(VehicleModelInfoCapability::new, ProjectileModelInfoCapability::new);
    }
}
