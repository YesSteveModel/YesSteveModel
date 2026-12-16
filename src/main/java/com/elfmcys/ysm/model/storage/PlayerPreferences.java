package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.natives.storage.StorageDeliveryException;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.natives.storage.NativePlayerData;
import com.elfmcys.ysm.natives.storage.StorageResult;
import com.google.common.base.Utf8;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.Map;
import com.elfmcys.ysm.model.storage.StorageWriteBuffer.RoamingKey;
import com.elfmcys.ysm.natives.storage.NativePlayerData.RoamingWrite;
import com.elfmcys.ysm.natives.NativeCancellation;
import org.jetbrains.annotations.Nullable;

/**
 * Provides UUID-scoped preferences in one fixed data region.
 *
 * <p>
 * Execution: operations never wait for I/O on the caller. Results describe database effects only; the caller owns
 * runtime adoption in its own tick. Reads observe their logical admission position. No operation resolves the current
 * player or model at completion. The region owner closes DatabaseWork after the write buffer has drained. Roaming
 * operations retain the payload's stable, read-only name/value arrays. Callers must copy before mutation.
 *
 * <p>
 * Seam: implements [player preferences](docs/architecture/model-management/storage/preferences.md#偏好读写与首次继承).
 */
public final class PlayerPreferences {
    static final int MAXIMUM_LOCATION_BYTES = 1024 * 1024;
    private final DatabaseWork work;
    private final DatabaseWork.Resource<NativePlayerData> resource;
    private CacheDirectoryGuard guard;
    private final StorageWriteBuffer writes;

    public PlayerPreferences(Path dataRoot, DatabaseWork work) {
        this(dataRoot, work, null);
    }

    PlayerPreferences(Path dataRoot, DatabaseWork work, @Nullable CacheDirectoryGuard observedRoot) {
        var root = Objects.requireNonNull(dataRoot).toAbsolutePath().normalize();
        this.work = Objects.requireNonNull(work);
        guard = observedRoot;
        resource = work.createResource(cancelled -> {
            try {
                if (guard == null)
                    guard = CacheDirectoryGuard.open(root);
                guard.verify();
                return NativePlayerData.open(guard.root(), cancelled);
            } catch (IOException | SecurityException failure) {
                throw new StorageResult.OpenException(accessFailure());
            }
        });
        writes = new StorageWriteBuffer(this);
    }

    DatabaseWork databaseWork() {
        return work;
    }

    public StorageWriteBuffer writes() {
        return writes;
    }

    private <T> StorageResult<T> execute(DatabaseWork.Operation<NativePlayerData, T> operation,
        NativeCancellation token) {
        return resource.run((database, cancelled) -> {
            try {
                guard.verify();
            } catch (IOException | SecurityException failure) {
                return accessFailure();
            }
            return operation.run(database, cancelled);
        }, token);
    }

    private static <T> StorageResult<T> accessFailure() {
        return new StorageResult<>(StorageResult.Outcome.FAILED, StorageResult.Failure.ACCESS_IO, false, List.of());
    }

    /** The address is captured at acceptance and can outlive a move of the same model identity. */
    public record LocalSelection(PublishedModelId identity, String texture, @Nullable CatalogLocation location) {
        public LocalSelection(PublishedModelId identity, String texture) {
            this(identity, texture, null);
        }

        public LocalSelection {
            Objects.requireNonNull(identity);
            Objects.requireNonNull(texture);
            Utf8.encodedLength(texture);
            if (texture.length() > 256 || texture.indexOf('\0') >= 0
                || identity.isIntrinsicDefault() && !texture.isEmpty())
                throw new IllegalArgumentException("Invalid Local selection texture");
            if (location != null && (identity.isIntrinsicDefault() || location.entry().isEmpty()))
                throw new IllegalArgumentException("Invalid Local selection address");
        }
    }

    private static final NamedRoamingSnapshot EMPTY = new NamedRoamingSnapshot(new String[0], new float[0]);

    public StorageQuery<NamedRoamingSnapshot> readRoaming(UUID player, PublishedModelId identity,
        Set<String> allowedFields) {
        var key = new RoamingKey(player, identity);
        var fields = Set.copyOf(allowedFields);
        return writes.query(key, view -> roamingRead(key, fields, view, false));
    }

    public StorageWriteBuffer.Operation<NamedRoamingSnapshot> restoreRoaming(UUID player, PublishedModelId identity,
        Set<String> allowedFields) {
        return restoreRoaming(player, identity, allowedFields, null);
    }

    public StorageWriteBuffer.Operation<NamedRoamingSnapshot> restoreRoaming(UUID player, PublishedModelId identity,
        Set<String> allowedFields, @Nullable String modelDescription) {
        var key = new RoamingKey(player, identity);
        var fields = Set.copyOf(allowedFields);
        return writes.restore(key, modelDescription, view -> roamingRead(key, fields, view, true));
    }

    private StorageWriteBuffer.Work<NamedRoamingSnapshot> roamingRead(RoamingKey key, Set<String> fields,
        Map<StorageWriteBuffer.Key, Object> view, boolean fill) {
        if (view.get(key) instanceof NamedRoamingSnapshot complete)
            return ignored -> found(complete.retain(fields));
        return cancelled -> execute((db, token) -> {
            var current = readScope(db, key, view.get(key), token);
            if (!fill || current.outcome() != StorageResult.Outcome.MISSING)
                return current.map(row -> row.retain(fields));

            var initial = EMPTY;
            if (key.identity() instanceof PublishedModelId.Model target && target.hash().version().isPresent()) {
                ModelId best = null;
                // Model IDs are ASCII. Under SQLite BINARY ordering 'A' immediately follows '@',
                // so this range covers only versioned IDs in the requested family.
                var family = target.hash().family().orElseThrow();
                var after = family + "@";
                var before = family + "A";
                while (true) {
                    var page = db.pageRoaming(key.player(), after, before, token);
                    if (!page.succeeded())
                        return page.map(row -> (NamedRoamingSnapshot)null);
                    if (page.rows().isEmpty())
                        break;
                    for (var id : page.rows())
                        best = betterDonor(best, id, target.hash());
                    after = page.rows().get(page.rows().size() - 1).toString();
                }
                for (var candidate : view.keySet())
                    if (candidate instanceof RoamingKey other && other.player().equals(key.player()))
                        best = betterDonor(best, other.identity(), target.hash());
                // Only the unversioned fallback can legitimately be absent after selection.
                var source = best != null ? PublishedModelId.model(best) : PublishedModelId.parse(family);
                var donor = new RoamingKey(key.player(), source);
                var selected = readScope(db, donor, view.get(donor), token);
                if (selected.outcome() == StorageResult.Outcome.FOUND)
                    initial = selected.rows().get(0).retain(fields);
                else if (best != null || selected.outcome() != StorageResult.Outcome.MISSING)
                    return selected;
            }
            // The INSERT decision and reread of a competing winner share one write transaction.
            return db
                .writeRoaming(key.player(), key.identity(), RoamingWrite.FILL, initial.names(), initial.values(), token)
                .map(row -> new NamedRoamingSnapshot(row.names(), row.values()).retain(fields));
        }, cancelled);
    }

    private static ModelId betterDonor(ModelId best, PublishedModelId candidate, ModelId target) {
        if (candidate instanceof PublishedModelId.Model model && lower(model.hash(), target)
            && (best == null || compareDonors(model.hash(), best) > 0))
            return model.hash();
        return best;
    }

    private static StorageResult<NamedRoamingSnapshot> readScope(NativePlayerData db, RoamingKey key, Object overlay,
        NativeCancellation token) {
        if (overlay instanceof NamedRoamingSnapshot complete)
            return found(complete);
        var base = db.readRoaming(key.player(), key.identity(), token)
            .map(row -> new NamedRoamingSnapshot(row.names(), row.values()));
        if (overlay == null || !base.succeeded())
            return base;
        return found(StorageWriteBuffer.applyPatch(base.rows().isEmpty() ? EMPTY : base.rows().get(0), overlay));
    }

    private static StorageResult<NamedRoamingSnapshot> found(NamedRoamingSnapshot value) {
        return new StorageResult<>(StorageResult.Outcome.FOUND, StorageResult.Failure.NONE, false, List.of(value));
    }

    static void reportRoamingRestore(TraceContext trace, RoamingKey key, @Nullable String modelDescription,
        StorageResult<?> result, StorageDeliveryException delivery) {
        var model = modelDescription == null ? key.identity().toString() : key.identity() + " path=" + modelDescription;
        if (delivery != null) {
            trace.error(TraceCategory.STORAGE, "Roaming query player=" + key.player() + " model=" + model
                + " outcome=DELIVERY_FAILED commit=" + delivery.commitState(), delivery.getCause());
        } else if (result.outcome() != StorageResult.Outcome.CANCELLED
            && (!result.succeeded() || result.rows().size() != 1)) {
            var reason = result.succeeded() ? "INVALID_RESULT" : result.failure().name();
            trace.error(TraceCategory.STORAGE, "Roaming query player=" + key.player() + " model=" + model + " outcome="
                + result.outcome() + " reason=" + reason);
        }
    }

    public StorageWriteBuffer.Operation<NamedRoamingSnapshot> writeRoaming(UUID player, PublishedModelId identity,
        NamedRoamingSnapshot payload) {
        var value = PreferenceValidation.snapshot(payload);
        var key = new RoamingKey(player, identity);
        return writes.update(key, value,
            batch -> batch.roaming(player, identity, RoamingWrite.REPLACE, value.names(), value.values()));
    }

    public StorageWriteBuffer.Operation<NamedRoamingSnapshot> clearRoaming(UUID player, PublishedModelId identity) {
        var key = new RoamingKey(player, identity);
        return writes.write(key, EMPTY, token -> execute((db, cancelled) -> {
            var result =
                db.writeRoaming(player, identity, RoamingWrite.CLEAR, EMPTY.names(), EMPTY.values(), cancelled);
            return new StorageResult<>(result.outcome(), result.failure(), result.commitState(),
                result.committed() ? List.of(EMPTY) : List.of());
        }, token), true);
    }

    public StorageQuery<Boolean> readFavourite(UUID player, ModelId identity) {
        return read(new StorageWriteBuffer.FavouriteKey(player, identity),
            (db, token) -> db.readFavourite(player, identity, token).map(NativePlayerData.Favourite::selected));
    }

    public StorageWriteBuffer.Operation<Boolean> writeFavourite(UUID player, ModelId identity, boolean favourite) {
        var key = new StorageWriteBuffer.FavouriteKey(player, identity);
        return writes.update(key, favourite, batch -> batch.favourite(player, identity, favourite));
    }

    public record Favourite(ModelId identity, boolean selected) {
    }

    /** One bounded page, including false members so that the caller can always advance the keyset. */
    public StorageQuery<Favourite> pageFavourites(UUID player, String afterIdentity) {
        Objects.requireNonNull(afterIdentity);
        return writes.query(null, snapshot -> cancelled -> execute((database, token) -> {
            var page = database.pageFavourites(player, afterIdentity, token);
            if (!page.succeeded())
                return page.map(row -> (Favourite)null);
            var values = new TreeMap<String, Favourite>();
            for (var row : page.rows())
                values.put(row.identity().toString(), new Favourite(row.identity(), row.selected()));
            for (var entry : snapshot.entrySet())
                if (entry.getKey() instanceof StorageWriteBuffer.FavouriteKey key && key.player().equals(player)
                    && key.identity().toString().compareTo(afterIdentity) > 0)
                    values.put(key.identity().toString(), new Favourite(key.identity(), (Boolean)entry.getValue()));
            return new StorageResult<>(StorageResult.Outcome.FOUND, StorageResult.Failure.NONE, false,
                values.values().stream().limit(StorageResult.MAXIMUM_ROWS).toList());
        }, cancelled));
    }

    public StorageQuery<LocalSelection> readSelection(UUID player) {
        return read(new StorageWriteBuffer.SelectionKey(player),
            (db, token) -> selection(db.readSelection(player, token)));
    }

    private static StorageResult<LocalSelection> selection(StorageResult<NativePlayerData.Selection> result) {
        try {
            return result.map(row -> new LocalSelection(row.identity(), row.texture(), row.location()));
        } catch (IllegalArgumentException failure) {
            return new StorageResult<>(StorageResult.Outcome.FAILED, StorageResult.Failure.CONTENT,
                result.commitState(), List.of());
        }
    }

    public StorageWriteBuffer.Operation<LocalSelection> writeSelection(UUID player, LocalSelection selection) {
        var key = new StorageWriteBuffer.SelectionKey(player);
        if (selection.location() != null && Utf8.encodedLength(selection.location().value()) > MAXIMUM_LOCATION_BYTES)
            throw new IllegalArgumentException("Local selection address exceeds preference capacity");
        return writes.update(key, selection,
            batch -> batch.selection(player, selection.identity(), selection.texture(), selection.location()));
    }

    public StorageQuery<String> readTexture(UUID player, ModelId model) {
        return read(new StorageWriteBuffer.TextureKey(player, model),
            (db, token) -> db.readTexture(player, model, token));
    }

    public StorageWriteBuffer.Operation<String> writeTexture(UUID player, ModelId model, String texture) {
        var key = new StorageWriteBuffer.TextureKey(player, model);
        PreferenceValidation.texture(texture);
        return writes.update(key, texture, batch -> batch.texture(player, model, texture));
    }

    StorageResult<Void> commit(NativePlayerData.Batch updates, NativeCancellation token) {
        return execute((db, cancelled) -> db.writePreferences(updates,
            row -> new LocalSelection(row.identity(), row.texture(), row.location()), cancelled), token);
    }

    private <T> StorageQuery<T> read(StorageWriteBuffer.Key logical,
        DatabaseWork.Operation<NativePlayerData, T> query) {
        return writes.query(logical,
            snapshot -> snapshot.containsKey(logical) ? ignored -> new StorageResult<>(StorageResult.Outcome.FOUND,
                StorageResult.Failure.NONE, false, List.of((T)snapshot.get(logical)))
                : cancelled -> execute(query, cancelled));
    }

    private static boolean lower(ModelId candidate, ModelId target) {
        return candidate.family().equals(target.family()) && candidate.version().isPresent()
            && candidate.version().orElseThrow().compareTo(target.version().orElseThrow()) < 0;
    }

    private static int compareDonors(ModelId left, ModelId right) {
        var priority = left.version().orElseThrow().compareTo(right.version().orElseThrow());
        return priority == 0
            ? left.version().orElseThrow().toString().compareTo(right.version().orElseThrow().toString()) : priority;
    }
}
