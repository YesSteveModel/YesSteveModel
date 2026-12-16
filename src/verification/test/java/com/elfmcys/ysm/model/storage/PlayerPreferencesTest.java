package com.elfmcys.ysm.model.storage;

import static com.elfmcys.ysm.testutil.StorageFiles.PREFERENCES;

import static com.elfmcys.ysm.model.storage.TestNamedRoamingSnapshots.named;

import static com.elfmcys.ysm.model.storage.TestNamedRoamingSnapshots.fromMap;

import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.natives.storage.NativePlayerData;
import com.elfmcys.ysm.natives.storage.StorageResult;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import com.elfmcys.ysm.model.storage.NamedRoamingSnapshot;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import com.elfmcys.ysm.natives.NativeCancellation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class PlayerPreferencesTest {
    @TempDir
    Path temp;
    static final UUID U = new UUID(0, 1);
    static final UUID V = new UUID(0, 2);
    static final Set<String> FIELDS = Set.of("value");

    @Test
    void sqliteAndDonorRestoreDoNotRetainDictionaryNumbering() throws Exception {
        var first = java.util.List.of("beta", "alpha");
        var fields = Set.of("alpha", "beta", "gamma");
        var initial = NamedRoamingSnapshot.fromPayload(first,
            new dev.semaweave.RoamingPayload(new short[] {0, 1}, new float[] {2F, -0F}));
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            committed(prefs, prefs.writeRoaming(U, id("1.0.0"), initial));
        }
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            var restored = found(prefs, prefs.restoreRoaming(U, id("1.1.0"), fields));
            var next = java.util.List.of("alpha", "gamma", "beta");
            var numeric = restored.toPayload(next);
            assertArrayEquals(new short[] {0, 2}, numeric.fields());
            var decoded = named(NamedRoamingSnapshot.fromPayload(next, numeric));
            assertEquals(Set.of("alpha", "beta"), decoded.keySet());
            assertEquals(0x80000000, Float.floatToRawIntBits(decoded.get("alpha")));
            assertEquals(2F, decoded.get("beta"));
            assertThrows(IllegalArgumentException.class, () -> restored.toPayload(java.util.List.of("beta")));
        }
    }

    @Test
    void fallsBackToUnversionedFieldsOnlyWhenNoLowerVersionExists() throws Exception {
        var family = PublishedModelId.parse("owner/model");
        var original = Map.of("value", 7F, "removed", 8F);
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            committed(prefs, prefs.writeRoaming(U, family, fromMap(original)));
            committed(prefs, prefs.writeRoaming(U, id("2.0.0"), payload(2)));
            assertTrue(named(found(prefs, prefs.restoreRoaming(V, id("1.0.0"), FIELDS))).isEmpty());
            assertEquals(payload(7), found(prefs, prefs.restoreRoaming(U, id("1.0.0"), FIELDS)));
            assertEquals(payload(7), found(prefs, prefs.readRoaming(U, id("1.0.0"), original.keySet())));
            assertEquals(original, named(found(prefs, prefs.readRoaming(U, family, original.keySet()))));
            assertEquals(payload(2), found(prefs, prefs.restoreRoaming(U, id("3.0.0"), FIELDS)));
            committed(prefs, prefs.clearRoaming(U, id("1.0.0")));
            assertTrue(named(found(prefs, prefs.restoreRoaming(U, id("1.0.0"), FIELDS))).isEmpty());
            assertTrue(named(found(prefs, prefs.restoreRoaming(U, id("1.1.0"), FIELDS))).isEmpty());
        }
    }

    @Test
    void neverInheritsFromVersionedModelsIntoAnUnversionedScope() throws Exception {
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            committed(prefs, prefs.writeRoaming(U, id("1.0.0"), payload(7)));
            var family = PublishedModelId.parse("owner/model");
            assertTrue(named(found(prefs, prefs.restoreRoaming(U, family, FIELDS))).isEmpty());
        }
    }

    @Test
    void migratesOnlyMatchingFieldsAndLeavesTheDonorIntact() throws Exception {
        var old = Map.of("x", 0F, "y", -0F);
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            committed(prefs, prefs.writeRoaming(U, id("1.0.0"), payload(9)));
            committed(prefs, prefs.writeRoaming(U, id("1.1.0"), fromMap(old)));
            var allowed = Set.of("y", "value");
            var migrated = found(prefs, prefs.restoreRoaming(U, id("1.2.0"), allowed));
            assertEquals(Map.of("y", -0F), named(migrated));
            assertEquals(migrated, found(prefs, prefs.readRoaming(U, id("1.2.0"), allowed)));
            assertEquals(old, named(found(prefs, prefs.readRoaming(U, id("1.1.0"), old.keySet()))));
            assertTrue(named(found(prefs, prefs.restoreRoaming(U, id("1.3.0"), FIELDS))).isEmpty());
            assertTrue(named(found(prefs, prefs.restoreRoaming(U, id("1.3.0"), allowed))).isEmpty());
        }
    }

    @Test
    void validatesRoamingNamesByUtf8BytesAndRejectsUnpairedSurrogates() {
        var exact = "\ud83c\udf1f".repeat(8);
        PreferenceValidation.snapshot(new NamedRoamingSnapshot(new String[] {exact}, new float[] {1}));
        for (var invalid : java.util.List.of(exact + "a", "bad\ud800")) {
            assertThrows(IllegalArgumentException.class,
                () -> PreferenceValidation.snapshot(new NamedRoamingSnapshot(new String[] {invalid}, new float[] {1})));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {128, 129, 300, 32768})
    void persistsAllRoamingFieldsAcrossReopen(int count) throws Exception {
        var fields = new TreeMap<String, Float>();
        for (int index = 0; index < count; index++)
            fields.put("long_field_name_for_storage" + index, (float)index);
        var model = id("1.0.0");
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            committed(prefs, prefs.writeRoaming(U, model, fromMap(fields)));
        }
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            assertEquals(fields, named(found(prefs, prefs.readRoaming(U, model, fields.keySet()))));
        }
    }

    @ParameterizedTest
    @CsvSource({"1.2.0+9,1.2.0+10,1.3.0,9", "1.2.0+a,1.1.9,1.2.0+b,10", "1.2.0-rc.1,1.1.9,1.2.0,9"})
    void inheritsObservedHighestStrictlyLowerVersionWithAsciiBuildTie(String first, String second, String target,
        int expected) throws Exception {
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            committed(prefs, prefs.writeRoaming(U, id(first), payload(9)));
            committed(prefs, prefs.writeRoaming(U, id(second), payload(10)));
            committed(prefs, prefs.writeRoaming(V, id("1.2.9"), payload(99)));
            committed(prefs, prefs.writeRoaming(U, PublishedModelId.parse("other/model@1.2.9"), payload(98)));
            // Force both candidates beyond one native keyset page within the requested family.
            for (int index = 0; index < 65; index++)
                committed(prefs, prefs.writeRoaming(U, id("0.0." + index), payload(97)));
            var restored = await(prefs, prefs.restoreRoaming(U, id(target), FIELDS));
            assertTrue(restored.committed(), restored.toString());
            assertEquals(named(payload(expected)), named(restored.rows().get(0)));
            assertEquals(named(payload(9)), named(found(prefs, prefs.readRoaming(U, id(first), FIELDS))));
            committed(prefs, prefs.writeFavourite(U, ModelId.parse("owner/model@" + first), true));
            assertEquals(StorageResult.Outcome.MISSING,
                await(prefs, prefs.readFavourite(U, ModelId.parse("owner/model@" + target))).outcome());
            assertEquals(true, found(prefs, prefs.readFavourite(U, ModelId.parse("owner/model@" + first))));
        }
    }

    @Test
    void malformedIdentityOutsideTheDonorFamilyCannotBlockInheritance() throws Exception {
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            committed(prefs, prefs.writeRoaming(U, id("1.0.0"), payload(7)));
            try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + temp.resolve(PREFERENCES));
                var sql = db.prepareStatement("INSERT INTO roaming_scope(player_uuid,model_id) "
                    + "SELECT player_uuid,? FROM roaming_scope LIMIT 1")) {
                for (var invalid : java.util.List.of("owner/model2@broken", "owner/modelA@broken")) {
                    sql.setString(1, invalid);
                    assertEquals(1, sql.executeUpdate());
                }
            }
            assertEquals(named(payload(7)), named(found(prefs, prefs.restoreRoaming(U, id("1.1.0"), FIELDS))));
        }
    }

    @Test
    void largeReorderedSnapshotsPreserveSlotNumbersAndNeverWrap() {
        var layout = java.util.stream.IntStream.rangeClosed(0, 32768).mapToObj(i -> "f" + i).toList();
        var names = new String[32768];
        for (int i = 0; i < names.length; i++)
            names[i] = layout.get(32767 - i);
        var snapshot = new NamedRoamingSnapshot(names, new float[names.length]);
        var payload = snapshot.toPayload(layout.subList(0, names.length));
        for (int i = 0; i < names.length; i++)
            assertEquals(32767 - i, payload.fields()[i]);
        assertThrows(IllegalArgumentException.class,
            () -> new NamedRoamingSnapshot(new String[] {"f32768"}, new float[1]).toPayload(layout));
    }

    @Test
    void explicitEmptyRolesSelectionAndFavouriteRemainIndependent() throws Exception {
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            assertEquals(StorageResult.Outcome.MISSING, await(prefs, prefs.readSelection(U)).outcome());
            committed(prefs, prefs.writeRoaming(U, id("1.0.0"), payload(1)));
            committed(prefs, prefs.clearRoaming(U, id("1.1.0")));
            assertTrue(named(found(prefs, prefs.restoreRoaming(U, id("1.2.0"), FIELDS))).isEmpty());
            committed(prefs, prefs.clearRoaming(U, id("1.0.0")));
            assertTrue(named(found(prefs, prefs.restoreRoaming(U, id("1.0.0"), FIELDS))).isEmpty());
            committed(prefs, prefs.writeRoaming(U, PublishedModelId.INTRINSIC_DEFAULT, payload(7)));
            committed(prefs, prefs.writeRoaming(V, id("1.0.0"), payload(8)));
            assertEquals(named(payload(7)),
                named(found(prefs, prefs.readRoaming(U, PublishedModelId.INTRINSIC_DEFAULT, FIELDS))));
            assertEquals(named(payload(8)), named(found(prefs, prefs.readRoaming(V, id("1.0.0"), FIELDS))));
            var model = new PlayerPreferences.LocalSelection(id("1.0.0"), "texture_中文");
            committed(prefs, prefs.writeSelection(U, model));
            committed(prefs,
                prefs.writeSelection(V, new PlayerPreferences.LocalSelection(PublishedModelId.INTRINSIC_DEFAULT, "")));
            assertEquals(model, found(prefs, prefs.readSelection(U)));
            assertTrue(found(prefs, prefs.readSelection(V)).identity().isIntrinsicDefault());
            var ordinary = ModelId.parse("owner/model@1.0.0");
            committed(prefs, prefs.writeFavourite(U, ordinary, true));
            committed(prefs, prefs.writeFavourite(V, ordinary, false));
            assertEquals(true, found(prefs, prefs.readFavourite(U, ordinary)));
            assertEquals(false, found(prefs, prefs.readFavourite(V, ordinary)));
            assertEquals(new PlayerPreferences.Favourite(ordinary, false),
                await(prefs, prefs.pageFavourites(V, "")).rows().get(0));
            assertTrue(
                named(found(prefs, prefs.restoreRoaming(U, PublishedModelId.parse("owner/model"), FIELDS))).isEmpty());
            assertTrue(
                named(found(prefs,
                    prefs.restoreRoaming(U,
                        PublishedModelId
                            .model(ModelId.fromHash(new com.elfmcys.ysm.model.domain.Hash256(new byte[32]))),
                        FIELDS)))
                    .isEmpty());
            assertThrows(IllegalArgumentException.class,
                () -> new PlayerPreferences.LocalSelection(PublishedModelId.INTRINSIC_DEFAULT, "texture"));
            assertThrows(IllegalArgumentException.class,
                () -> new PlayerPreferences.LocalSelection(id("1.0.0"), "\ud800"));
        }
    }

    @Test
    void texturePreferenceUsesExactModelAndPlayerKeysAndObservesQueuedWrites() throws Exception {
        var model = ModelId.parse("owner/model@1.0.0");
        var next = ModelId.parse("owner/model@1.1.0");
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            prefs.writeTexture(U, model, "red");
            var blue = prefs.writeTexture(U, model, "深蓝");
            assertEquals("深蓝", found(prefs, prefs.readTexture(U, model)));
            committed(prefs, blue);
            committed(prefs, prefs.clearRoaming(U, PublishedModelId.model(model)));
            assertThrows(IllegalArgumentException.class, () -> prefs.writeTexture(U, model, "界".repeat(86)));
        }
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            assertEquals("深蓝", found(prefs, prefs.readTexture(U, model)));
            assertEquals(StorageResult.Outcome.MISSING, await(prefs, prefs.readTexture(U, next)).outcome());
            assertEquals(StorageResult.Outcome.MISSING, await(prefs, prefs.readTexture(V, model)).outcome());
        }
    }

    @Test
    void rejectsMalformedRecordsAndBestDonorWithoutOverwritingOrTryingOlderDonor() throws Exception {
        var path = temp.resolve(PREFERENCES);
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(path.getParent(), work);
            committed(prefs, prefs.writeRoaming(U, id("1.0.0"), payload(1)));
            var identity = id("1.1.0");
            committed(prefs, prefs.writeRoaming(U, identity, payload(2)));
            corrupt(temp, identity);
            assertEquals(StorageResult.Failure.CONTENT, await(prefs, prefs.readRoaming(U, identity, FIELDS)).failure());
            var result = await(prefs, prefs.restoreRoaming(U, id("1.2.0"), FIELDS));
            assertEquals(StorageResult.Failure.CONTENT, result.failure());
            assertEquals(StorageResult.Outcome.MISSING,
                await(prefs, prefs.readRoaming(U, id("1.2.0"), FIELDS)).outcome());
            var write = await(prefs, prefs.writeRoaming(U, identity, payload(9)));
            assertEquals(StorageResult.Failure.CONTENT, write.failure());
            assertFalse(write.committed());
            committed(prefs, prefs.clearRoaming(U, identity));
            assertTrue(named(found(prefs, prefs.restoreRoaming(U, identity, FIELDS))).isEmpty());
            assertEquals(named(payload(1)), named(found(prefs, prefs.readRoaming(U, id("1.0.0"), FIELDS))));
        }
    }

    @Test
    void filtersExistingLayoutWithoutErasingUndeclaredFields() throws Exception {
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            var values = new TreeMap<String, Float>();
            for (int index = 0; index < 128; index++)
                values.put("field" + index, (float)index);
            values.remove("field0");
            values.put("中".repeat(10) + "ab", 1f);
            var full = fromMap(values);
            committed(prefs, prefs.writeRoaming(U, id("1.0.0"), full));
            assertEquals(named(full), named(found(prefs, prefs.readRoaming(U, id("1.0.0"), values.keySet()))));
            assertTrue(named(found(prefs, prefs.restoreRoaming(U, id("1.1.0"), FIELDS))).isEmpty());
            assertTrue(named(found(prefs, prefs.readRoaming(U, id("1.0.0"), FIELDS))).isEmpty());
            assertEquals(named(full), named(found(prefs, prefs.readRoaming(U, id("1.0.0"), values.keySet()))));
            committed(prefs, prefs.clearRoaming(U, id("1.0.0")));
            assertTrue(named(found(prefs, prefs.restoreRoaming(U, id("1.0.0"), FIELDS))).isEmpty());
            assertThrows(IllegalArgumentException.class,
                () -> prefs.writeRoaming(U, id("1.0.0"), fromMap(Map.of("中".repeat(11), 1f))));
            assertThrows(IllegalArgumentException.class,
                () -> prefs.writeRoaming(U, id("1.0.0"), fromMap(Map.of("value", Float.NaN))));
            assertThrows(IllegalArgumentException.class, () -> prefs.writeRoaming(U, id("1.0.0"),
                new NamedRoamingSnapshot(new String[] {"value"}, new float[0])));
            assertThrows(IllegalArgumentException.class, () -> prefs.writes().offerRoaming(U, id("1.0.0"),
                new NamedRoamingSnapshot(new String[] {"value", "value"}, new float[] {1, 2})));
            assertThrows(IllegalArgumentException.class, () -> prefs.writes().offerRoaming(U, id("1.0.0"),
                new NamedRoamingSnapshot(new String[] {"value", "tail"}, new float[] {1, Float.NEGATIVE_INFINITY})));
            assertTrue(named(found(prefs, prefs.readRoaming(U, id("1.0.0"), FIELDS))).isEmpty());
        }
    }

    @Test
    void readFailuresAndEpochMismatchNeverBecomeMissingOrEmptyWrites() throws Exception {
        var path = temp.resolve(PREFERENCES);
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(path.getParent(), work);
            committed(prefs, prefs.writeRoaming(U, id("1.0.0"), payload(3)));
        }
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path);
            var statement = connection.createStatement()) {
            statement.execute("UPDATE storage_meta SET compatibility_epoch=99 WHERE id=1");
        }
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(path.getParent(), work);
            assertEquals(StorageResult.Failure.INCOMPATIBLE,
                await(prefs, prefs.restoreRoaming(U, id("1.1.0"), FIELDS)).failure());
            assertEquals(StorageResult.Failure.INCOMPATIBLE,
                await(prefs, prefs.clearRoaming(U, id("1.0.0"))).failure());
        }
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path);
            var statement = connection.createStatement()) {
            statement.execute("UPDATE storage_meta SET compatibility_epoch=4 WHERE id=1");
        }
        try (var work = new DatabaseWork()) {
            var reopened = new PlayerPreferences(path.getParent(), work);
            assertEquals(named(payload(3)), named(found(reopened, reopened.readRoaming(U, id("1.0.0"), FIELDS))));
        }
    }

    @Test
    void unreadableFavouriteAndSelectionCannotBeOverwrittenByValidNewIntent() throws Exception {
        var path = temp.resolve(PREFERENCES);
        var ordinary = ModelId.parse("owner/model@1.0.0");
        try (var cancelled = NativeCancellation.create();
            var database = NativePlayerData.open(path.getParent(), cancelled)) {
            assertTrue(database.putFavourite(U, ordinary, true, cancelled).committed());
            assertTrue(database.putSelection(U, PublishedModelId.INTRINSIC_DEFAULT, "", null, cancelled).committed());
        }
        try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path); var sql = db.createStatement()) {
            sql.execute("PRAGMA ignore_check_constraints=ON");
            assertEquals(1, sql.executeUpdate("UPDATE favourite SET selected=2"));
            assertEquals(1, sql.executeUpdate("UPDATE local_selection SET texture='unexpected'"));
        }
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(path.getParent(), work);
            assertEquals(StorageResult.Failure.CONTENT, await(prefs, prefs.readFavourite(U, ordinary)).failure());
            assertEquals(StorageResult.Failure.CONTENT,
                await(prefs, prefs.writeFavourite(U, ordinary, true)).failure());
            assertEquals(StorageResult.Failure.CONTENT, await(prefs, prefs.readSelection(U)).failure());
            assertEquals(StorageResult.Failure.CONTENT,
                await(prefs, prefs.writeSelection(U, new PlayerPreferences.LocalSelection(id("1.0.0"), "valid")))
                    .failure());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {65535, 65536})
    void reopensACompleteRootedUnicodeSelectionAcrossTheOldLengthBoundary(int byteLength) throws Exception {
        var location = selectionAddress(byteLength);
        assertEquals(byteLength, location.value().getBytes(StandardCharsets.UTF_8).length);
        var selected = new PlayerPreferences.LocalSelection(id("1.0.0"), "蓝", location);
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            committed(prefs, prefs.writeSelection(U, selected));
            prefs.writes().closeAndDrain();
        }
        try (var work = new DatabaseWork()) {
            var reopened = new PlayerPreferences(temp, work);
            assertEquals(selected, found(reopened, reopened.readSelection(U)));
        }
    }

    @Test
    void missingAndMalformedSelectionAddressesHaveDifferentReadResults() throws Exception {
        var selection = new PlayerPreferences.LocalSelection(id("1.0.0"), "blue");
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            committed(prefs, prefs.writeSelection(U, selection));
            assertEquals(selection, found(prefs, prefs.readSelection(U)));
        }
        var path = temp.resolve(PREFERENCES);
        try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + path); var sql = db.createStatement()) {
            try (var rows = sql.executeQuery(
                "SELECT typeof(player_uuid),length(player_uuid),model_id,texture,location FROM local_selection")) {
                assertTrue(rows.next());
                assertEquals("blob", rows.getString(1));
                assertEquals(16, rows.getInt(2));
                assertEquals(selection.identity().toString(), rows.getString(3));
                assertEquals(selection.texture(), rows.getString(4));
                assertNull(rows.getString(5));
            }
            for (var invalid : java.util.List.of("''", "'local:'", "CAST(x'C080' AS TEXT)")) {
                sql.execute("UPDATE local_selection SET location=" + invalid);
                try (var work = new DatabaseWork()) {
                    var prefs = new PlayerPreferences(temp, work);
                    assertEquals(StorageResult.Failure.CONTENT, await(prefs, prefs.readSelection(U)).failure());
                    assertEquals(StorageResult.Failure.CONTENT,
                        await(prefs, prefs.writeSelection(U, selection)).failure());
                }
                try (var row = sql.executeQuery("SELECT location IS " + invalid + " FROM local_selection")) {
                    assertTrue(row.next());
                    assertTrue(row.getBoolean(1));
                }
            }
        }
    }

    @Test
    void rejectsOversizeSelectionBeforeItCanReplaceTheStoredValue() throws Exception {
        var selected = new PlayerPreferences.LocalSelection(id("1.0.0"), "blue", selectionAddress(64));
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            committed(prefs, prefs.writeSelection(U, selected));
            var tooLarge = new PlayerPreferences.LocalSelection(id("2.0.0"), "green",
                selectionAddress(PlayerPreferences.MAXIMUM_LOCATION_BYTES + 1));
            assertThrows(IllegalArgumentException.class, () -> prefs.writeSelection(U, tooLarge));
            assertThrows(IllegalArgumentException.class,
                () -> prefs.writeSelection(U, new PlayerPreferences.LocalSelection(id("2.0.0"), "界".repeat(21846))));
            assertEquals(selected, found(prefs, prefs.readSelection(U)));
            prefs.writes().closeAndDrain();
        }
        try (var work = new DatabaseWork()) {
            var reopened = new PlayerPreferences(temp, work);
            assertEquals(selected, found(reopened, reopened.readSelection(U)));
        }
    }

    private static CatalogLocation selectionAddress(int byteLength) {
        var remaining = byteLength - "global:pack/.mxc".length();
        return CatalogLocation.parse("global:pack/" + "界".repeat(remaining / 3) + "x".repeat(remaining % 3) + ".mxc");
    }

    static void corrupt(Path root, PublishedModelId identity) throws Exception {
        try (var db = java.sql.DriverManager.getConnection("jdbc:sqlite:" + root.resolve(PREFERENCES));
            var configure = db.createStatement();
            var update = db.prepareStatement("UPDATE roaming_value SET value_bits=2139095040 "
                + "WHERE scope_id IN (SELECT id FROM roaming_scope WHERE model_id=?)")) {
            configure.execute("PRAGMA ignore_check_constraints=ON");
            update.setString(1, identity.toString());
            assertEquals(1, update.executeUpdate());
        }
    }

    static PublishedModelId id(String version) {
        return PublishedModelId.parse("owner/model@" + version);
    }

    static NamedRoamingSnapshot payload(float value) {
        return fromMap(Map.of("value", value));
    }

    static <T> StorageResult<T> await(PlayerPreferences preferences, StorageWriteBuffer.Operation<T> operation)
        throws Exception {
        return PreferenceTestDriver.await(preferences, operation);
    }

    static <T> StorageResult<T> await(PlayerPreferences preferences, StorageQuery<T> query) throws Exception {
        return PreferenceTestDriver.await(preferences, query);
    }

    static <T> T found(PlayerPreferences preferences, StorageQuery<T> query) throws Exception {
        var result = await(preferences, query);
        assertTrue(result.succeeded(), result.toString());
        assertEquals(1, result.rows().size(), result.toString());
        return result.rows().get(0);
    }

    static <T> T found(PlayerPreferences preferences, StorageWriteBuffer.Operation<T> operation) throws Exception {
        var result = await(preferences, operation);
        assertTrue(result.succeeded(), result.toString());
        assertEquals(1, result.rows().size(), result.toString());
        return result.rows().get(0);
    }

    static void committed(PlayerPreferences preferences, StorageWriteBuffer.Operation<?> operation) throws Exception {
        var result = PreferenceTestDriver.await(preferences, operation);
        assertTrue(result.committed(), result.toString());
    }
}
