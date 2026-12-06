package com.elfmcys.ysm.network.forge;

import com.elfmcys.ysm.capability.EntityModelInfoCapability;
import com.elfmcys.ysm.capability.EntityModelInfoCapability.Assignment;
import com.elfmcys.ysm.capability.ProjectileModelInfoCapability;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.service.ClientModelService;
import com.elfmcys.ysm.network.NetworkHandler;
import com.elfmcys.ysm.network.NetworkTrace;
import com.elfmcys.ysm.network.protocol.MessageDirection;
import com.elfmcys.ysm.network.protocol.ModelReferenceCodec;
import com.elfmcys.ysm.network.protocol.ProtocolLimits;
import com.elfmcys.ysm.proto.network.EntityPairingProto;
import com.elfmcys.ysm.proto.network.EntityRefProto;
import com.elfmcys.ysm.proto.network.ModelReferenceProto;
import com.elfmcys.ysm.proto.network.MolangVariableProto;
import com.elfmcys.ysm.proto.network.ProjectileModelStateProto;
import com.elfmcys.ysm.proto.network.VehicleModelStateProto;
import com.elfmcys.ysm.util.StringPool;
import it.unimi.dsi.fastutil.ints.Int2FloatOpenHashMap;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraftforge.network.NetworkEvent;
import org.jetbrains.annotations.Nullable;
import us.hebi.quickbuf.ProtoMessage;

public final class MinecraftStateHandler {
    private MinecraftStateHandler() {}

    public static void sendPairingMarker(Entity entity, ServerPlayer observer, long pairingId, boolean attachExisting) {
        var marker = EntityPairingProto.newBuilder().setEntity(entityRef(entity.getId())).setPairingId(pairingId)
            .setAttachExisting(attachExisting).build();
        NetworkHandler.sendToClientPlayer(marker, observer);
    }

    public static void handlePairing(EntityPairingProto message, Supplier<NetworkEvent.Context> contextSupplier) {
        var context = contextSupplier.get();
        if (validPairing(message.entity(), message.pairingId())) {
            var source = context.getNetworkManager();
            // The gameplay executor also handles spawn bundles and remove packets in wire order.
            var applied = context.enqueueWork(() -> ClientModelService.current()
                .flatMap(ClientModelService::playerState).ifPresent(owner -> owner.openEntityPairing(source,
                    message.entity().entityId(), message.pairingId(), message.attachExisting())));
            ClientNetworkIngress.awaitHostOrder(source, applied);
        } else {
            NetworkTrace.dropped(NetworkHandler.receiveTrace(context), MessageDirection.SERVER_TO_CLIENT, message,
                "invalid-entity-pairing");
        }
        context.setPacketHandled(true);
    }

    public static ProtoMessage<?> entityModel(int entityId, long pairingId, EntityModelInfoCapability capability) {
        return capability instanceof ProjectileModelInfoCapability
            ? projectile(entityId, pairingId, capability.assignment())
            : vehicle(entityId, pairingId, capability.assignment());
    }

    static ProjectileModelStateProto projectile(int entityId, long pairingId, @Nullable Assignment assignment) {
        var message = ProjectileModelStateProto.newBuilder().setEntity(entityRef(entityId)).setPairingId(pairingId);
        if (assignment == null)
            return message.setRevoked(true).build();
        message.setModel(ModelReferenceCodec.create(assignment.model()));
        addVariables(message::addMolangVariables, assignment);
        return message.build();
    }

    static VehicleModelStateProto vehicle(int entityId, long pairingId, @Nullable Assignment assignment) {
        var message = VehicleModelStateProto.newBuilder().setEntity(entityRef(entityId)).setPairingId(pairingId);
        if (assignment == null)
            return message.setRevoked(true).build();
        message.setModel(ModelReferenceCodec.create(assignment.model()));
        addVariables(message::addMolangVariables, assignment);
        return message.build();
    }

    public static void handleProjectile(ProjectileModelStateProto message,
        Supplier<NetworkEvent.Context> contextSupplier) {
        handle(message, contextSupplier.get(), decode(message), true);
    }

    public static void handleVehicle(VehicleModelStateProto message, Supplier<NetworkEvent.Context> contextSupplier) {
        handle(message, contextSupplier.get(), decode(message), false);
    }

    private static void handle(ProtoMessage<?> message, NetworkEvent.Context context,
        @Nullable EntityModelUpdate update, boolean projectile) {
        var trace = NetworkHandler.receiveTrace(context);
        if (update == null) {
            NetworkTrace.dropped(trace, MessageDirection.SERVER_TO_CLIENT, message, "invalid-entity-assignment");
        } else {
            ClientNetworkIngress.submit(context.getNetworkManager(),
                protocol -> protocol.entityModels(message, trace, owner -> {
                    if (!owner.entityModel(update.entityId(), update.pairingId(), projectile, update.revoked(),
                        update.model(), update.variables()))
                        NetworkTrace.dropped(trace, MessageDirection.SERVER_TO_CLIENT, message, "stale-entity-pairing");
                }));
        }
        context.setPacketHandled(true);
    }

    static @Nullable EntityModelUpdate decode(ProjectileModelStateProto message) {
        return decode(message.entity(), message.pairingId(), message.hasModel() ? message.model() : null,
            message.revoked(), message.molangVariables());
    }

    static @Nullable EntityModelUpdate decode(VehicleModelStateProto message) {
        return decode(message.entity(), message.pairingId(), message.hasModel() ? message.model() : null,
            message.revoked(), message.molangVariables());
    }

    private static @Nullable EntityModelUpdate decode(EntityRefProto entity, long pairingId,
        @Nullable ModelReferenceProto model, boolean revoked, List<MolangVariableProto> variables) {
        if (!validPairing(entity, pairingId))
            return null;
        if (revoked)
            return variables.isEmpty()
                ? new EntityModelUpdate(entity.entityId(), pairingId, true, null, new Int2FloatOpenHashMap()) : null;
        if (!ModelReferenceCodec.valid(model) || variables.size() > ProtocolLimits.MAX_ROAMING_VARIABLES)
            return null;
        var values = new Int2FloatOpenHashMap(variables.size());
        for (var variable : variables) {
            var name = variable.name();
            if (name.isBlank()
                || name.getBytes(StandardCharsets.UTF_8).length > ProtocolLimits.MAX_ROAMING_VARIABLE_NAME_BYTES
                || !Float.isFinite(variable.value_()))
                return null;
            int key = StringPool.computeIfAbsent(name);
            if (values.containsKey(key))
                return null;
            values.put(key, variable.value_());
        }
        return new EntityModelUpdate(entity.entityId(), pairingId, false, ModelReferenceCodec.read(model), values);
    }

    private static EntityRefProto entityRef(int entityId) {
        return EntityRefProto.newBuilder().setEntityId(entityId).build();
    }

    private static boolean validPairing(EntityRefProto entity, long pairingId) {
        return entity.entityId() >= 0 && !entity.hasPlayerId() && pairingId > 0;
    }

    private static void addVariables(Consumer<MolangVariableProto> consumer, Assignment assignment) {
        assignment.variables().forEach(
            (name, value) -> consumer.accept(MolangVariableProto.newBuilder().setName(name).setValue(value).build()));
    }

    record EntityModelUpdate(int entityId, long pairingId, boolean revoked, @Nullable ModelId model,
        Int2FloatOpenHashMap variables) {
    }
}
