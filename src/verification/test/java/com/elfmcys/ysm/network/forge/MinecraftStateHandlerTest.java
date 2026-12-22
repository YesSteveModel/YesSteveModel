package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.capability.EntityModelInfoCapability.Assignment;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.network.ProtocolBuffer;
import com.elfmcys.ysm.network.protocol.ModelReferenceCodec;
import com.elfmcys.ysm.network.protocol.ProtocolLimits;
import com.elfmcys.ysm.proto.network.EntityRefProto;
import com.elfmcys.ysm.proto.network.MolangVariableProto;
import com.elfmcys.ysm.proto.network.ProjectileModelStateProto;
import com.elfmcys.ysm.proto.network.VehicleModelStateProto;
import com.elfmcys.ysm.util.StringPool;
import it.unimi.dsi.fastutil.objects.Object2FloatMaps;
import it.unimi.dsi.fastutil.objects.Object2FloatOpenHashMap;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import us.hebi.quickbuf.InvalidProtocolBufferException;

import static org.junit.jupiter.api.Assertions.*;

class MinecraftStateHandlerTest {
    private static final ModelId MODEL = ModelId.fromHash(new Hash256(new byte[Hash256.SIZE]));
    private static final EntityRefProto ENTITY = EntityRefProto.newBuilder().setEntityId(9).build();
    private static final long PAIRING_ID = Long.MAX_VALUE;

    @Test
    void mapsProjectileAndVehicleAssignmentsWithoutNbt() throws Exception {
        var variables = new Object2FloatOpenHashMap<String>();
        variables.put("variable.test", 1.5F);
        var assignment = new Assignment(PublishedModelId.model(MODEL), null, variables);

        var projectile = MinecraftStateHandler.projectile(7, PAIRING_ID, assignment);
        var vehicle = MinecraftStateHandler.vehicle(9, PAIRING_ID, assignment);

        assertFalse(projectile.entity().hasPlayerId());
        assertFalse(vehicle.entity().hasPlayerId());
        try (var projectileBytes = ProtocolBuffer.serialize(projectile);
            var vehicleBytes = ProtocolBuffer.serialize(vehicle)) {
            var decodedProjectile = ProtocolBuffer.parse(projectileBytes, ProjectileModelStateProto::parseFrom);
            var decodedVehicle = ProtocolBuffer.parse(vehicleBytes, VehicleModelStateProto::parseFrom);
            assertAssignment(MinecraftStateHandler.decode(decodedProjectile), 7);
            assertAssignment(MinecraftStateHandler.decode(decodedVehicle), 9);
        }
    }

    @Test
    void distinguishesIntrinsicAssignmentRevocationAndMalformedEmptyResults() throws Exception {
        var intrinsic = new Assignment(PublishedModelId.INTRINSIC_DEFAULT, null, Object2FloatMaps.emptyMap());
        var assignedProjectile = MinecraftStateHandler.projectile(9, PAIRING_ID, intrinsic);
        var assignedVehicle = MinecraftStateHandler.vehicle(9, PAIRING_ID, intrinsic);
        var revokedProjectile = MinecraftStateHandler.projectile(9, PAIRING_ID, null);
        var revokedVehicle = MinecraftStateHandler.vehicle(9, PAIRING_ID, null);

        assertTrue(assignedProjectile.model().builtinDefault());
        assertTrue(assignedVehicle.model().builtinDefault());
        assertFalse(MinecraftStateHandler.decode(assignedProjectile).revoked());
        assertFalse(MinecraftStateHandler.decode(assignedVehicle).revoked());
        assertNull(MinecraftStateHandler.decode(assignedProjectile).model());
        assertNull(MinecraftStateHandler.decode(assignedVehicle).model());
        try (var projectileBytes = ProtocolBuffer.serialize(revokedProjectile);
            var vehicleBytes = ProtocolBuffer.serialize(revokedVehicle)) {
            var decodedProjectile = ProtocolBuffer.parse(projectileBytes, ProjectileModelStateProto::parseFrom);
            var decodedVehicle = ProtocolBuffer.parse(vehicleBytes, VehicleModelStateProto::parseFrom);
            assertTrue(MinecraftStateHandler.decode(decodedProjectile).revoked());
            assertTrue(MinecraftStateHandler.decode(decodedVehicle).revoked());
            assertEquals(PAIRING_ID, MinecraftStateHandler.decode(decodedProjectile).pairingId());
            assertEquals(PAIRING_ID, MinecraftStateHandler.decode(decodedVehicle).pairingId());
        }

        var projectile = ProjectileModelStateProto.newBuilder().setEntity(ENTITY).setPairingId(PAIRING_ID);
        var vehicle = VehicleModelStateProto.newBuilder().setEntity(ENTITY).setPairingId(PAIRING_ID);
        assertNull(MinecraftStateHandler.decode(projectile.build()));
        assertNull(MinecraftStateHandler.decode(vehicle.build()));
        assertNull(MinecraftStateHandler.decode(projectile.setRevoked(false).build()));
        assertNull(MinecraftStateHandler.decode(vehicle.setRevoked(false).build()));
        assertNull(
            MinecraftStateHandler.decode(projectile.setRevoked(true).addMolangVariables(variable("test", 1F)).build()));
        assertNull(
            MinecraftStateHandler.decode(vehicle.setRevoked(true).addMolangVariables(variable("test", 1F)).build()));
        byte[] withoutEntity = {0x20, 1};
        assertThrows(InvalidProtocolBufferException.class, () -> ProjectileModelStateProto.parseFrom(withoutEntity));
        assertThrows(InvalidProtocolBufferException.class, () -> VehicleModelStateProto.parseFrom(withoutEntity));
    }

    @Test
    void requiresAPositivePairingIdEvenForRevocations() {
        var projectile = ProjectileModelStateProto.newBuilder().setEntity(ENTITY).setRevoked(true);
        var vehicle = VehicleModelStateProto.newBuilder().setEntity(ENTITY).setRevoked(true);
        assertNull(MinecraftStateHandler.decode(projectile.build()));
        assertNull(MinecraftStateHandler.decode(vehicle.build()));
        assertNull(MinecraftStateHandler.decode(projectile.setPairingId(-1).build()));
        assertNull(MinecraftStateHandler.decode(vehicle.setPairingId(-1).build()));
    }

    @Test
    void entityAssignmentsShareThePlayerRoamingLimit() {
        var model = ModelReferenceCodec.create(PublishedModelId.model(MODEL));
        var projectile =
            ProjectileModelStateProto.newBuilder().setEntity(ENTITY).setModel(model).setPairingId(PAIRING_ID);
        var vehicle = VehicleModelStateProto.newBuilder().setEntity(ENTITY).setModel(model).setPairingId(PAIRING_ID);
        int limit = ProtocolLimits.MAX_ROAMING_VARIABLES;
        for (int i = 0; i < limit; i++) {
            var entry = variable("v" + i, 1F);
            projectile.addMolangVariables(entry);
            vehicle.addMolangVariables(entry);
        }
        assertEquals(limit, MinecraftStateHandler.decode(projectile.build()).variables().size());
        assertEquals(limit, MinecraftStateHandler.decode(vehicle.build()).variables().size());
        var extra = variable("v" + limit, 1F);
        assertNull(MinecraftStateHandler.decode(projectile.addMolangVariables(extra).build()));
        assertNull(MinecraftStateHandler.decode(vehicle.addMolangVariables(extra).build()));
    }

    @ParameterizedTest
    @MethodSource("invalidVariables")
    void rejectsAnInvalidVariableMapAsAWhole(List<MolangVariableProto> variables) {
        var model = ModelReferenceCodec.create(PublishedModelId.model(MODEL));
        var projectile =
            ProjectileModelStateProto.newBuilder().setEntity(ENTITY).setModel(model).setPairingId(PAIRING_ID);
        var vehicle = VehicleModelStateProto.newBuilder().setEntity(ENTITY).setModel(model).setPairingId(PAIRING_ID);
        assertNull(MinecraftStateHandler.decode(projectile.addAllMolangVariables(variables).build()));
        assertNull(MinecraftStateHandler.decode(vehicle.addAllMolangVariables(variables).build()));
    }

    private static Stream<List<MolangVariableProto>> invalidVariables() {
        return Stream.of(List.of(variable("known", 1F), variable("unknown", Float.NaN)), List.of(variable(" ", 1F)),
            List.of(variable("\u53D8\u91CF".repeat(6), 1F)),
            List.of(variable("duplicate", 1F), variable("duplicate", 2F)));
    }

    private static MolangVariableProto variable(String name, float value) {
        return MolangVariableProto.newBuilder().setName(name).setValue(value).build();
    }

    private static void assertAssignment(MinecraftStateHandler.EntityModelUpdate result, int entityId) {
        assertEquals(entityId, result.entityId());
        assertEquals(PAIRING_ID, result.pairingId());
        assertFalse(result.revoked());
        assertEquals(MODEL, result.model());
        assertEquals(1.5F, result.variables().get(StringPool.computeIfAbsent("variable.test")));
    }
}
