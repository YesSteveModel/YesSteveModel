package com.elfmcys.ysm.natives.storage;

import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.proto.storage.PlayerPreferenceProto;
import com.elfmcys.ysm.proto.storage.PlayerRoamingProto;
import com.elfmcys.ysm.proto.storage.PreferenceBatchProto;
import com.elfmcys.ysm.proto.storage.PreferenceRowProto;
import com.elfmcys.ysm.proto.storage.RoamingFieldsProto;
import com.elfmcys.ysm.proto.storage.StorageReplyProto;
import com.elfmcys.ysm.proto.storage.StorageRoamingWrite;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Owns persistent player facts at one fixed business location. Java supplies complete validated values and donor
 * intent.
 *
 * <p>
 * Execution: operations and close are serialized on this object. Cancellation may be requested concurrently through the
 * supplied token. Each operation copies its result before returning; no borrowed result survives the call.
 *
 * <p>
 * Seam: implements player persistence in
 * [preferences](docs/architecture/model-management/storage/preferences.md#seam-contract).
 */
public final class NativePlayerData extends NativeBusinessObject {
    private static final Function<State, NativePlayerData> FACTORY = NativePlayerData::new;

    public record Selection(PublishedModelId identity, String texture, CatalogLocation location) {
    }

    public record Favourite(ModelId identity, boolean selected) {
    }

    private NativePlayerData(State state) {
        super(state);
    }

    /** The caller fixes the root and creates its parent directory before opening. */
    public static NativePlayerData open(Path root, NativeCancellation cancelled) {
        var location = Objects.requireNonNull(root).toAbsolutePath().normalize().toString();
        return Objects.requireNonNull(cancelled).borrow(token -> StorageWire.open("player_data", location,
            schema -> nOpen(location, token, schema), handle -> adopt(handle, FACTORY)));
    }

    public enum RoamingWrite {
        PATCH, REPLACE, CLEAR, FILL
    }

    public record RoamingFields(String[] names, float[] values) {
    }

    /** Built on the database worker from one coalesced segment of distinct keys. */
    public static final class Batch {
        private final PreferenceBatchProto.Builder updates = PreferenceBatchProto.newBuilder();
        private PreferenceBatchProto.Builder checks;

        private PreferenceBatchProto.Builder checks() {
            if (checks == null)
                checks = PreferenceBatchProto.newBuilder();
            return checks;
        }

        private static PlayerPreferenceProto fact(UUID player, PreferenceRowProto value) {
            return PlayerPreferenceProto.newBuilder().setHigh(player.getMostSignificantBits())
                .setLow(player.getLeastSignificantBits()).setValue(value).build();
        }

        public void selection(UUID player, PublishedModelId identity, String texture, CatalogLocation location) {
            checks().addSelections(fact(player, PreferenceRowProto.newBuilder().build()));
            updates.addSelections(fact(player, selectionRow(identity, texture, location)));
        }

        public void texture(UUID player, ModelId identity, String texture) {
            checks().addTextures(fact(player, PreferenceRowProto.newBuilder().setModelId(identity.toString()).build()));
            updates.addTextures(fact(player,
                PreferenceRowProto.newBuilder().setModelId(identity.toString()).setTexture(texture).build()));
        }

        public void favourite(UUID player, ModelId identity, boolean selected) {
            updates.addFavourites(fact(player,
                PreferenceRowProto.newBuilder().setModelId(identity.toString()).setSelected(selected).build()));
        }

        public void roaming(UUID player, PublishedModelId identity, RoamingWrite mode, String[] names, float[] values) {
            if (mode != RoamingWrite.PATCH && mode != RoamingWrite.REPLACE)
                throw new IllegalArgumentException("Roaming boundary requires a separate operation");
            updates.addRoaming(PlayerRoamingProto.newBuilder().setHigh(player.getMostSignificantBits())
                .setLow(player.getLeastSignificantBits()).setModelId(identity.toString())
                .setMode(StorageRoamingWrite.valueOf(mode.name())).setFields(fields(names, values)).build());
        }
    }

    /**
     * Atomically writes the whole segment. Java must accept every previous selection before replacement. Texture-only
     * rows carry no model ID in the preflight, which never returns missing keys.
     */
    public synchronized StorageResult<Void> writePreferences(Batch batch, Consumer<Selection> validateSelection,
        NativeCancellation cancelled) {
        final PreferenceBatchProto updates;
        try {
            updates = batch.updates.build();
            if (batch.checks != null) {
                var previous = execute("inspectPreferences", cancelled,
                    request(batch.checks.build(), (size, token) -> nInspectPreferences(get(), size, token)), reply -> {
                        try {
                            for (var row : reply.preferences()) {
                                if (row.modelId().isEmpty()) {
                                    if (row.texture().isBlank())
                                        throw new IllegalArgumentException("Blank texture preference");
                                } else
                                    validateSelection.accept(decodeSelection(row));
                            }
                        } catch (IllegalArgumentException failure) {
                            throw StorageWire.invalidValue(failure);
                        }
                        return reply.preferences();
                    });
                if (!previous.succeeded())
                    return new StorageResult<>(previous.outcome(), previous.failure(), previous.commitState(),
                        List.of());
            }
        } catch (RuntimeException | Error failure) {
            // A preflight failure cannot make the subsequent write's commit status uncertain.
            throw new StorageDeliveryException(StorageDeliveryException.CommitState.NOT_COMMITTED, failure);
        }
        return complete("writePreferences", cancelled,
            request(updates, (size, token) -> nWritePreferences(get(), size, token)));
    }

    private static native ByteBuffer nInspectPreferences(long handle, int size, long cancelled);

    private static native ByteBuffer nWritePreferences(long handle, int size, long cancelled);

    public StorageResult<RoamingFields> readRoaming(UUID player, PublishedModelId identity,
        NativeCancellation cancelled) {
        return execute("readRoaming", cancelled, token -> nReadRoaming(get(), player.getMostSignificantBits(),
            player.getLeastSignificantBits(), identity.toString(), token), NativePlayerData::roaming);
    }

    /** Only FILL returns a row, including when another writer already created an empty scope. */
    public StorageResult<RoamingFields> writeRoaming(UUID player, PublishedModelId identity, RoamingWrite mode,
        String[] names, float[] values, NativeCancellation cancelled) {
        var message = fields(names, values);
        return change("writeRoaming", cancelled, request(message,
            (length, token) -> nWriteRoaming(get(), player.getMostSignificantBits(), player.getLeastSignificantBits(),
                identity.toString(), StorageRoamingWrite.valueOf(mode.name()).getNumber(), length, token)),
            NativePlayerData::roaming);
    }

    private static RoamingFieldsProto fields(String[] names, float[] values) {
        if (names.length != values.length)
            throw new IllegalArgumentException("Roaming arrays must have equal lengths");
        var fields = RoamingFieldsProto.newBuilder().addNames(names);
        for (var value : values)
            fields.addValueBits(Float.floatToRawIntBits(value));
        return fields.build();
    }

    private static List<RoamingFields> roaming(StorageReplyProto result) {
        if (result.count().orElseThrow() == 0)
            return List.of();
        var scopes = result.roaming();
        if (scopes.size() != 1)
            throw new IllegalStateException("Invalid roaming result count");
        var row = scopes.get(0);
        var names = row.names().toArray(String[]::new);
        if (names.length != row.valueBits().size())
            throw new IllegalStateException("Invalid roaming result shape");
        var values = new float[names.length];
        for (int i = 0; i < names.length; i++)
            values[i] = Float.intBitsToFloat(row.valueBits().getInt(i));
        return List.of(new RoamingFields(names, values));
    }

    public StorageResult<PublishedModelId> pageRoaming(UUID player, String afterIdentity, String beforeIdentity,
        NativeCancellation cancelled) {
        var after = StorageWire.key(afterIdentity);
        var before = StorageWire.key(beforeIdentity);
        return execute("pageRoaming", cancelled, token -> nPageRoaming(get(), player.getMostSignificantBits(),
            player.getLeastSignificantBits(), after, before, token), result -> {
                if (result.count().orElseThrow() == 0)
                    return List.of();
                var ids = result.modelIds();
                try {
                    return ids.stream().map(PublishedModelId::parse).toList();
                } catch (IllegalArgumentException failure) {
                    throw StorageWire.invalidValue(failure);
                }
            });
    }

    private static native ByteBuffer nReadRoaming(long handle, long high, long low, String identity, long cancelled);

    private static native ByteBuffer nWriteRoaming(long handle, long high, long low, String identity, int mode,
        int size, long cancelled);

    private static native ByteBuffer nPageRoaming(long handle, long high, long low, String afterIdentity,
        String beforeIdentity, long cancelled);

    public StorageResult<Selection> readSelection(UUID player, NativeCancellation cancelled) {
        return execute("readSelection", cancelled,
            token -> nReadSelection(get(), player.getMostSignificantBits(), player.getLeastSignificantBits(), token),
            NativePlayerData::selection);
    }

    public StorageResult<Selection> putSelection(UUID player, PublishedModelId identity, String texture,
        CatalogLocation location, NativeCancellation cancelled) {
        var message = selectionRow(identity, texture, location);
        return change(
            "putSelection", cancelled, request(message, (length, token) -> nPutSelection(get(),
                player.getMostSignificantBits(), player.getLeastSignificantBits(), length, token)),
            NativePlayerData::selection);
    }

    private static PreferenceRowProto selectionRow(PublishedModelId identity, String texture,
        CatalogLocation location) {
        var row = PreferenceRowProto.newBuilder().setModelId(identity.toString()).setTexture(texture);
        if (location != null)
            row.setLocation(location.value());
        return row.build();
    }

    private static Selection decodeSelection(PreferenceRowProto row) {
        return new Selection(PublishedModelId.parse(row.modelId()), row.texture(),
            row.location().map(CatalogLocation::parse).orElse(null));
    }

    private static List<Selection> selection(StorageReplyProto result) {
        if (result.count().orElseThrow() == 0)
            return List.of();
        var row = result.preferences().get(0);
        try {
            return List.of(decodeSelection(row));
        } catch (IllegalArgumentException failure) {
            throw StorageWire.invalidValue(failure);
        }
    }

    public StorageResult<String> readTexture(UUID player, ModelId identity, NativeCancellation cancelled) {
        return execute("readTexture", cancelled, token -> nReadTexture(get(), player.getMostSignificantBits(),
            player.getLeastSignificantBits(), identity.toString(), token), NativePlayerData::texture);
    }

    public StorageResult<String> putTexture(UUID player, ModelId identity, String texture,
        NativeCancellation cancelled) {
        var message = PreferenceRowProto.newBuilder().setModelId(identity.toString()).setTexture(texture).build();
        return change(
            "putTexture", cancelled, request(message, (length, token) -> nPutTexture(get(),
                player.getMostSignificantBits(), player.getLeastSignificantBits(), length, token)),
            NativePlayerData::texture);
    }

    private static List<String> texture(StorageReplyProto result) {
        if (result.count().orElseThrow() == 0)
            return List.of();
        var value = result.preferences().get(0).texture();
        if (value.isBlank())
            throw StorageWire.invalidValue(new IllegalArgumentException("Blank texture preference"));
        return List.of(value);
    }

    public StorageResult<Favourite> readFavourite(UUID player, ModelId identity, NativeCancellation cancelled) {
        return execute("readFavourite", cancelled, token -> nReadFavourite(get(), player.getMostSignificantBits(),
            player.getLeastSignificantBits(), identity.toString(), token), NativePlayerData::favourites);
    }

    public StorageResult<Favourite> putFavourite(UUID player, ModelId identity, boolean selected,
        NativeCancellation cancelled) {
        var message = PreferenceRowProto.newBuilder().setModelId(identity.toString()).setSelected(selected).build();
        return change(
            "putFavourite", cancelled, request(message, (length, token) -> nPutFavourite(get(),
                player.getMostSignificantBits(), player.getLeastSignificantBits(), length, token)),
            NativePlayerData::favourites);
    }

    public StorageResult<Favourite> pageFavourites(UUID player, String afterIdentity, NativeCancellation cancelled) {
        var after = StorageWire.key(afterIdentity);
        return execute("pageFavourites", cancelled, token -> nPageFavourites(get(), player.getMostSignificantBits(),
            player.getLeastSignificantBits(), after, token), NativePlayerData::favourites);
    }

    private static List<Favourite> favourites(StorageReplyProto result) {
        try {
            return result.preferences().stream().map(row -> new Favourite(ModelId.parse(row.modelId()), row.selected()))
                .toList();
        } catch (IllegalArgumentException failure) {
            throw StorageWire.invalidValue(failure);
        }
    }

    private static native long nOpen(String root, long cancelled, java.util.function.IntConsumer schemaCommitted);

    private static native ByteBuffer nReadSelection(long handle, long high, long low, long cancelled);

    private static native ByteBuffer nPutSelection(long handle, long high, long low, int size, long cancelled);

    private static native ByteBuffer nReadTexture(long handle, long high, long low, String model, long cancelled);

    private static native ByteBuffer nPutTexture(long handle, long high, long low, int size, long cancelled);

    private static native ByteBuffer nReadFavourite(long handle, long high, long low, String model, long cancelled);

    private static native ByteBuffer nPutFavourite(long handle, long high, long low, int size, long cancelled);

    private static native ByteBuffer nPageFavourites(long handle, long high, long low, String after, long cancelled);
}
