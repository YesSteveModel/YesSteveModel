package com.elfmcys.ysm.natives.storage;

import com.elfmcys.ysm.format.parser.RawModelDiagnostic;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.natives.NativeObject;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import com.elfmcys.ysm.testutil.StorageFiles;
import java.lang.reflect.InvocationTargetException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.system.MemoryUtil;
import com.elfmcys.ysm.proto.storage.StorageOutcome;
import com.elfmcys.ysm.proto.storage.DatabaseRole;
import com.elfmcys.ysm.proto.storage.StorageFailure;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class NativeStorageIntegrationTest {
    @TempDir
    Path temp;
    private final UUID player = new UUID(0, 1);
    private final ModelId key = ModelId.parse("owner/model@1.0.0");

    @Test
    void isolatedProbeAndPartialCoordinationConstructionReleaseEveryHandle() throws Exception {
        try (var running = NativeCancellation.create()) {
            StorageProbe.check(temp, running);
            try (var files = Files.list(temp)) {
                assertEquals(0, files.count());
            }
            var scope = Files.createDirectory(temp.resolve("partial"));
            Files.createFile(scope.resolve(StorageFiles.CONSUMERS));
            var refused =
                assertThrows(StorageResult.OpenException.class, () -> NativeCoordination.open(scope, running));
            assertEquals(StorageResult.Failure.INCOMPATIBLE, refused.result().failure());
            assertEquals(0, Files.size(scope.resolve(StorageFiles.CONSUMERS)));
            Files.delete(scope.resolve(StorageFiles.CONSUMERS));
            try (var recovered = NativeCoordination.open(scope, running)) {
                assertEquals(StorageResult.Outcome.FOUND, recovered.beginCleanup(running).outcome());
                assertTrue(recovered.endCleanup().committed());
            }
        }
    }

    @Test
    void firstFillFactsPagingAndCopiedPayloadStayIndependentOfOwners() throws Exception {
        var model = com.elfmcys.ysm.model.domain.PublishedModelId.model(key);
        StorageResult<NativePlayerData.RoamingFields> retained;
        try (var running = NativeCancellation.create(); var db = NativePlayerData.open(temp, running)) {
            assertEquals(StorageResult.Outcome.MISSING, db.readRoaming(player, model, running).outcome());
            retained = db.writeRoaming(player, model, NativePlayerData.RoamingWrite.FILL, new String[] {"field"},
                new float[] {-0F}, running);
            assertTrue(retained.committed());
            var second = db.writeRoaming(player, model, NativePlayerData.RoamingWrite.FILL, new String[] {"field"},
                new float[] {9F}, running);
            assertArrayEquals(new float[] {-0F}, second.rows().get(0).values());
            assertTrue(db.putFavourite(new UUID(0, 2), key, true, running).committed());
            assertTrue(db.putSelection(player, model, "choice", null, running).committed());
            assertEquals(StorageResult.Outcome.MISSING, db.readTexture(player, key, running).outcome());
            for (int index = 0; index < 71; index++) {
                var next = ModelId.parse("owner/record" + String.format("%03d", index));
                assertTrue(db.putFavourite(player, next, index % 2 == 0, running).committed());
            }
            var page = db.pageFavourites(player, "", running);
            assertEquals(64, page.rows().size());
            assertFalse(page.rows().get(63).selected());
            var next = db.pageFavourites(player, page.rows().get(63).identity().toString(), running);
            assertEquals(7, next.rows().size());
            db.close();
            assertEquals(StorageResult.Failure.CLOSED, db.readFavourite(player, key, running).failure());
        }
        assertArrayEquals(new float[] {-0F}, retained.rows().get(0).values());
        try (var running = NativeCancellation.create(); var reopened = NativePlayerData.open(temp, running)) {
            assertArrayEquals(new float[] {-0F}, reopened.readRoaming(player, model, running).rows().get(0).values());
        }
    }

    @Test
    void refusesUnknownWrongRoleCorruptAndWrongEpochWithoutReplacement() throws Exception {
        var emptyRoot = Files.createDirectory(temp.resolve("empty"));
        var empty = Files.createFile(emptyRoot.resolve(StorageFiles.PREFERENCES));
        var corruptRoot = Files.createDirectory(temp.resolve("corrupt"));
        var corrupt = Files.writeString(corruptRoot.resolve(StorageFiles.PREFERENCES), "unrecognized original content");
        try (var running = NativeCancellation.create()) {
            assertEquals(StorageResult.Failure.INCOMPATIBLE,
                assertThrows(StorageResult.OpenException.class, () -> NativePlayerData.open(emptyRoot, running))
                    .result().failure());
            assertEquals(0, Files.size(empty));
            assertEquals(StorageResult.Failure.CONTENT,
                assertThrows(StorageResult.OpenException.class, () -> NativePlayerData.open(corruptRoot, running))
                    .result().failure());
            assertEquals("unrecognized original content", Files.readString(corrupt));
            try (var db = NativePlayerData.open(temp, running)) {
                assertTrue(db.putTexture(player, key, "4", running).committed());
            }
            Files.createDirectories(temp.resolve(StorageFiles.CATALOG).getParent());
            Files.copy(temp.resolve(StorageFiles.PREFERENCES), temp.resolve(StorageFiles.CATALOG));
            assertEquals(StorageResult.Failure.INCOMPATIBLE,
                assertThrows(StorageResult.OpenException.class, () -> NativeCacheCatalog.open(temp, running)).result()
                    .failure());
            var path = temp.resolve(StorageFiles.PREFERENCES);
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + path);
                var statement = connection.createStatement()) {
                statement.execute("UPDATE storage_meta SET compatibility_epoch=77");
            }
            assertEquals(StorageResult.Failure.INCOMPATIBLE,
                assertThrows(StorageResult.OpenException.class, () -> NativePlayerData.open(temp, running)).result()
                    .failure());
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + path);
                var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT compatibility_epoch FROM storage_meta WHERE id=1")) {
                assertTrue(rows.next());
                assertEquals(77, rows.getInt(1));
            }
        }
    }

    @Test
    void jdbcLockBudgetCancellationAndFreshOperationsRetainActualCommit() throws Exception {
        var path = temp.resolve(StorageFiles.PREFERENCES);
        try (var running = NativeCancellation.create(); var db = NativePlayerData.open(temp, running);
            var jdbc = new com.elfmcys.ysm.testutil.SqliteProcess(path)) {
            assertTrue(db.putTexture(player, key, "1", running).committed());
            jdbc.execute("BEGIN IMMEDIATE");
            var busy =
                CompletableFuture.supplyAsync(() -> db.putTexture(player, key, "2", running)).get(2, TimeUnit.SECONDS);
            assertEquals(StorageResult.Failure.RESOURCE_BUSY, busy.failure());
            assertFalse(busy.committed());
            try (var cancel = NativeCancellation.create()) {
                var entered = new CountDownLatch(1);
                var pending = CompletableFuture.supplyAsync(() -> {
                    entered.countDown();
                    return db.putTexture(player, key, "3", cancel);
                });
                assertTrue(entered.await(1, TimeUnit.SECONDS));
                Thread.sleep(20);
                cancel.request();
                var cancelled = pending.get(2, TimeUnit.SECONDS);
                assertEquals(StorageResult.Outcome.CANCELLED, cancelled.outcome());
                assertFalse(cancelled.committed());
            }
            jdbc.execute("ROLLBACK");
            assertEquals("1", db.readTexture(player, key, running).rows().get(0));
            var committed = db.putTexture(player, key, "4", running);
            running.request();
            assertTrue(committed.committed());
            assertEquals(StorageResult.Outcome.COMMITTED, committed.outcome());
            assertEquals(StorageResult.Outcome.CANCELLED, db.putTexture(player, key, "5", running).outcome());
        }
        try (var jdbc = DriverManager.getConnection("jdbc:sqlite:" + path); var statement = jdbc.createStatement();
            var rows = statement.executeQuery("SELECT texture FROM texture_preference")) {
            assertTrue(rows.next());
            assertEquals("4", rows.getString(1));
        }
    }

    @Test
    void newerCompatibleRevisionKeepsUnknownDataAcrossOldConnectionsAndWrites() throws Exception {
        var path = temp.resolve(StorageFiles.PREFERENCES);
        try (var running = NativeCancellation.create(); var original = NativePlayerData.open(temp, running)) {
            assertTrue(original.putTexture(player, key, "1", running).committed());
            assertEquals(1, original.readTexture(player, key, running).rows().size());
            com.elfmcys.ysm.testutil.SqliteProcess.execute(path, "BEGIN IMMEDIATE",
                "ALTER TABLE texture_preference ADD COLUMN extension TEXT NOT NULL DEFAULT 'new-row'",
                "UPDATE texture_preference SET extension='kept'",
                "CREATE TABLE future_data(id INTEGER PRIMARY KEY,value TEXT NOT NULL) STRICT",
                "INSERT INTO future_data(id,value) VALUES(1,'independent')", "PRAGMA user_version=99", "COMMIT");
            assertEquals("1", original.readTexture(player, key, running).rows().get(0));
            assertTrue(original.putTexture(player, key, "2", running).committed());
            try (var reopened = NativePlayerData.open(temp, running)) {
                assertEquals("2", reopened.readTexture(player, key, running).rows().get(0));
                assertTrue(reopened.putTexture(player, key, "3", running).committed());
            }
        }
        try (var jdbc = DriverManager.getConnection("jdbc:sqlite:" + path); var sql = jdbc.createStatement();
            var row = sql.executeQuery("SELECT texture,extension,(SELECT value FROM future_data WHERE id=1),"
                + "(SELECT user_version FROM pragma_user_version) FROM texture_preference")) {
            assertTrue(row.next());
            assertEquals("3", row.getString(1));
            assertEquals("kept", row.getString(2));
            assertEquals("independent", row.getString(3));
            assertEquals(99, row.getInt(4));
            assertFalse(row.next());
        }
    }

    @Test
    void corruptPreviousEpochDoesNotBlockInitializationOrReopen() throws Exception {
        var legacy = Files.writeString(temp.resolve("preferences-c3.sqlite"), "unreadable legacy database");
        var original = Files.readAllBytes(legacy);
        try (var running = NativeCancellation.create(); var database = NativePlayerData.open(temp, running)) {
            assertEquals(StorageResult.Outcome.MISSING, database.readTexture(player, key, running).outcome());
            assertTrue(database.putTexture(player, key, "7", running).committed());
        }
        try (var running = NativeCancellation.create(); var database = NativePlayerData.open(temp, running)) {
            assertEquals("7", database.readTexture(player, key, running).rows().get(0));
        }
        assertArrayEquals(original, Files.readAllBytes(legacy));
    }

    @Test
    void unreadableFactsRemainPresentAndCannotBeOverwritten() throws Exception {
        var path = temp.resolve(StorageFiles.PREFERENCES);
        try (var running = NativeCancellation.create(); var db = NativePlayerData.open(temp, running);
            var jdbc = new com.elfmcys.ysm.testutil.SqliteProcess(path)) {
            assertTrue(db.putFavourite(player, key, true, running).committed());
            jdbc.execute("PRAGMA ignore_check_constraints=ON", "UPDATE favourite SET selected=99");
            assertEquals(StorageResult.Failure.CONTENT, db.readFavourite(player, key, running).failure());
            assertEquals(StorageResult.Failure.CONTENT, db.putFavourite(player, key, false, running).failure());
            try (var check = DriverManager.getConnection("jdbc:sqlite:" + path); var query = check.createStatement();
                var rows = query.executeQuery("SELECT selected FROM favourite")) {
                assertTrue(rows.next());
                assertEquals(99, rows.getInt(1));
            }
            jdbc.execute("UPDATE favourite SET selected=1,model_id='invalid@'");
            assertEquals(StorageResult.Failure.CONTENT, db.pageFavourites(player, "", running).failure());
        }
    }

    @Test
    void coordinationRetainsOtherConsumersAndRestoresAfterCancellation() throws Exception {
        try (var running = NativeCancellation.create(); var cancelled = NativeCancellation.create();
            var first = NativeCoordination.open(temp, running); var second = NativeCoordination.open(temp, running)) {
            assertEquals(StorageResult.Outcome.REJECTED, first.beginCleanup(running).outcome());
            second.close();
            cancelled.request();
            assertEquals(StorageResult.Outcome.CANCELLED, first.beginCleanup(cancelled).outcome());
            try (var third = NativeCoordination.open(temp, running)) {
                assertEquals(StorageResult.Outcome.REJECTED, first.beginCleanup(running).outcome());
            }
            assertEquals(StorageResult.Outcome.FOUND, first.beginCleanup(running).outcome());
            assertEquals(StorageResult.Failure.RESOURCE_BUSY,
                assertThrows(StorageResult.OpenException.class, () -> NativeCoordination.open(temp, running)).result()
                    .failure());
            assertTrue(first.endCleanup().committed());
            try (var restored = NativeCoordination.open(temp, running)) {
                assertEquals(StorageResult.Outcome.REJECTED, first.beginCleanup(running).outcome());
            }
        }
    }

    @Test
    void committedPayloadConstructionFailureLeavesDatabaseReusable() throws Exception {
        var injected = new OutOfMemoryError("Injected Java payload construction failure");
        try (var running = NativeCancellation.create(); var db = NativePlayerData.open(temp, running)) {
            var failure = assertThrows(StorageDeliveryException.class,
                () -> running.borrow(token -> StorageWire.read(db.get(), () -> rawPut(db, token, "86"), result -> {
                    assertEquals(1, result.count().orElseThrow());
                    throw injected;
                })));
            assertSame(injected, failure.getCause());
            assertEquals(StorageDeliveryException.CommitState.COMMITTED, failure.commitState());
            try (var jdbc = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve(StorageFiles.PREFERENCES));
                var statement = jdbc.createStatement();
                var rows = statement.executeQuery("SELECT texture FROM texture_preference")) {
                assertTrue(rows.next());
                assertEquals("86", rows.getString(1));
            }
            assertEquals("86", db.readTexture(player, key, running).rows().get(0));
        }
    }

    @Test
    void databaseReusesItsBufferAndJavaValuesOutliveFurtherCallsAndClose() throws Exception {
        StorageResult<String> retained;
        try (var running = NativeCancellation.create(); var db = NativePlayerData.open(temp, running);
            var other = NativePlayerData.open(temp, running)) {
            var texture = "a".repeat(240);
            retained = db.putTexture(player, key, texture, running);
            long first = running.borrow(token -> MemoryUtil.memAddress(rawPut(db, token, texture)));
            long second = running.borrow(token -> MemoryUtil.memAddress(rawPut(db, token, "short")));
            long separate = running.borrow(token -> MemoryUtil.memAddress(rawPut(other, token, texture)));
            assertNotEquals(0L, first);
            assertEquals(first, second);
            assertNotEquals(first, separate);
            assertEquals("short", db.putTexture(player, key, "short", running).rows().get(0));
        }
        assertEquals(List.of("a".repeat(240)), retained.rows());
    }

    @Test
    void truncatedBorrowReportsCommitWithoutLeakingItIntoTheNextFailure() throws Exception {
        try (var running = NativeCancellation.create(); var db = NativePlayerData.open(temp, running)) {
            // The first three explicit one-byte codes occupy six bytes. Both cut points must fail.
            for (int limit : new int[] {1, 6}) {
                var truncated = assertThrows(StorageDeliveryException.class, () -> running.borrow(token -> StorageWire
                    .read(db.get(), () -> rawPut(db, token, "86").limit(limit), result -> List.of())));
                assertEquals(StorageDeliveryException.CommitState.COMMITTED, truncated.commitState());
            }
            assertEquals("86", db.readTexture(player, key, running).rows().get(0));
            assertTrue(db.putTexture(player, key, "2", running).committed());
            var missing = assertThrows(StorageDeliveryException.class,
                () -> StorageWire.read(db.get(), () -> null, result -> List.of()));
            assertEquals(StorageDeliveryException.CommitState.UNKNOWN, missing.commitState());
        }
    }

    @Test
    void nativeFallbackIsAnUnknownDeliveryFailureAndDatabaseAdoptionRollsBack() throws Exception {
        try (var running = NativeCancellation.create()) {
            var failure = assertThrows(StorageDeliveryException.class,
                () -> running.borrow(token -> StorageWire.read(0, () -> rawPutSize(0, token, 0), result -> List.of())));
            assertEquals(StorageDeliveryException.CommitState.UNKNOWN, failure.commitState());
            var openDatabase = NativePlayerData.class.getDeclaredMethod("nOpen", String.class, long.class,
                java.util.function.IntConsumer.class);
            openDatabase.setAccessible(true);
            var adopt = NativeObject.class.getDeclaredMethod("adopt", long.class, Function.class);
            adopt.setAccessible(true);
            var stateType = Class.forName(NativeObject.class.getName() + "$State");
            var constructor = NativePlayerData.class.getDeclaredConstructor(stateType);
            constructor.setAccessible(true);
            var open = stateType.getDeclaredField("open");
            open.setAccessible(true);
            for (boolean construct : new boolean[] {false, true}) {
                var state = new AtomicReference<Object>();
                var wrapper = new AtomicReference<NativePlayerData>();
                var injected = new OutOfMemoryError("Injected database adoption failure");
                Function<Object, NativePlayerData> factory = adopted -> {
                    state.set(adopted);
                    if (construct) {
                        try {
                            wrapper.set(constructor.newInstance(adopted));
                        } catch (ReflectiveOperationException exception) {
                            throw new AssertionError(exception);
                        }
                    }
                    throw injected;
                };
                var result = running.borrow(token -> {
                    try {
                        return (long)openDatabase.invoke(null, temp.toString(), token, null);
                    } catch (ReflectiveOperationException failureToOpen) {
                        throw new AssertionError(failureToOpen);
                    }
                });
                assertNotEquals(0, result);
                var thrown = assertThrows(InvocationTargetException.class, () -> adopt.invoke(null, result, factory));
                assertSame(injected, thrown.getCause());
                assertFalse(((AtomicBoolean)open.get(state.get())).get());
                if (wrapper.get() != null) {
                    assertThrows(IllegalStateException.class, wrapper.get()::get);
                    wrapper.get().close();
                }
            }
        }
    }

    @Test
    void persistentSqliteCodesRemainStable() {
        assertEquals(1, DatabaseRole.PLAYER_DATA.getNumber());
        assertEquals(6, DatabaseRole.ADMISSION.getNumber());
        assertEquals(7, DatabaseRole.CONSUMERS.getNumber());
        assertEquals(9, DatabaseRole.CATALOG.getNumber());
        assertEquals(10, DatabaseRole.REMOTE.getNumber());
        assertEquals(11, DatabaseRole.BAKE.getNumber());
        assertEquals(2, NativeArtifactIndex.ExactKind.METADATA.nativeId());
        assertEquals(3, NativeArtifactIndex.ExactKind.CHUNK.nativeId());
        assertEquals(4, NativeArtifactIndex.ExactKind.PREVIEW.nativeId());
        assertEquals(0, com.elfmcys.ysm.proto.storage.StorageBakeKind.GEOMETRY.getNumber());
        assertEquals(1, com.elfmcys.ysm.proto.storage.StorageBakeKind.ANIMATION.getNumber());
    }

    @Test
    void storageWireNamesCoverJavaValuesWithoutExposingLocalOutcomes() {
        assertWireNames(StorageResult.Outcome.class, StorageOutcome.class, "SUPERSEDED");
        assertWireNames(StorageResult.Failure.class, StorageFailure.class);
        assertWireNames(StorageDeliveryException.CommitState.class,
            com.elfmcys.ysm.proto.storage.TransactionPhase.class);
        assertWireNames(CacheStorageTypes.ReferenceState.class,
            com.elfmcys.ysm.proto.storage.StorageReferenceState.class);
        assertWireNames(CacheStorageTypes.BakeKind.class, com.elfmcys.ysm.proto.storage.StorageBakeKind.class);
        assertWireNames(NativeArtifactIndex.ExactKind.class, com.elfmcys.ysm.proto.storage.StorageArtifactKind.class);
        assertWireNames(NativePlayerData.RoamingWrite.class, com.elfmcys.ysm.proto.storage.StorageRoamingWrite.class);
        assertWireNames(RawModelDiagnostic.Kind.class, com.elfmcys.ysm.proto.storage.DiagnosticKind.class);
    }

    private static void assertWireNames(Class<? extends Enum<?>> domain, Class<? extends Enum<?>> wire,
        String... localOnly) {
        var excluded = java.util.Set.of(localOnly);
        var expected = java.util.Arrays.stream(domain.getEnumConstants()).map(Enum::name)
            .filter(name -> !excluded.contains(name)).collect(java.util.stream.Collectors.toSet());
        var names = java.util.Arrays.stream(wire.getEnumConstants()).map(Enum::name)
            .filter(name -> !name.equals("UNRECOGNIZED") && !name.equals("UNSPECIFIED"))
            .collect(java.util.stream.Collectors.toSet());
        assertEquals(expected, names, wire.getSimpleName());
    }

    @Test
    void protobufHeadersRequireExplicitCodesAndConsistentTransactionState() {
        var header = com.elfmcys.ysm.proto.storage.StorageReplyProto.newBuilder();
        var committed = StorageDeliveryException.CommitState.COMMITTED;
        assertThrows(IllegalStateException.class, () -> StorageWire.validateHeader(header.build(), committed));
        header.setOutcome(StorageOutcome.FOUND).setFailure(StorageFailure.NONE);
        assertThrows(IllegalStateException.class,
            () -> StorageWire.validateHeader(header.build(), StorageDeliveryException.CommitState.NOT_COMMITTED));
        header.setCount(0);
        assertThrows(IllegalStateException.class, () -> StorageWire
            .validateHeader(header.setOutcomeValue(12345).build(), StorageDeliveryException.CommitState.NOT_COMMITTED));
        header.setOutcome(StorageOutcome.FOUND);
        assertThrows(IllegalStateException.class, () -> StorageWire
            .validateHeader(header.setFailureValue(12345).build(), StorageDeliveryException.CommitState.NOT_COMMITTED));
        header.setFailure(StorageFailure.NONE);
        assertThrows(IllegalStateException.class, () -> StorageWire.validateHeader(header.build(), committed));
        header.setOutcome(StorageOutcome.COMMITTED);
        StorageWire.validateHeader(header.build(), committed);
        assertThrows(IllegalStateException.class,
            () -> StorageWire.validateHeader(header.build(), StorageDeliveryException.CommitState.NOT_COMMITTED));
        header.setOutcome(StorageOutcome.FAILED).setFailure(StorageFailure.INTERNAL);
        StorageWire.validateHeader(header.build(), committed);
        assertThrows(IllegalStateException.class,
            () -> StorageWire.validateHeader(header.setCount(1).build(), committed));
        assertEquals(StorageDeliveryException.CommitState.UNKNOWN,
            assertThrows(StorageDeliveryException.class, () -> StorageWire.read(0, () -> null, ignored -> List.of()))
                .commitState());
    }

    @Test
    void simpleNativeCommitSurvivesJavaValueFailureAndNullFallbackCannotBecomeMissing() throws Exception {
        var container = Hash256.parse("23".repeat(32));
        var injected = new OutOfMemoryError("Injected simple result construction failure");
        try (var running = NativeCancellation.create(); var remote = NativeCacheRemote.open(temp, running)) {
            var delivery = assertThrows(StorageDeliveryException.class, () -> running.borrow(token -> StorageWire
                .read(remote.get(), () -> rawMaxUsage(remote, remote.get(), token, container, 123), value -> {
                    throw injected;
                })));
            assertEquals(StorageDeliveryException.CommitState.COMMITTED, delivery.commitState());
            assertSame(injected, delivery.getCause());
            assertEquals(123L, remote.readUsage(container, running).rows().get(0));
            try (var jdbc = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve(StorageFiles.REMOTE));
                var statement = jdbc.createStatement();
                var rows = statement.executeQuery("SELECT seconds FROM usage")) {
                assertTrue(rows.next());
                assertEquals(123L, rows.getLong(1));
            }
            var fallback = assertThrows(StorageDeliveryException.class, () -> running.borrow(token -> StorageWire
                .read(0, () -> rawMaxUsage(remote, 0, token, container, 456), ignored -> List.of())));
            assertEquals(StorageDeliveryException.CommitState.UNKNOWN, fallback.commitState());
            assertEquals(123L, remote.readUsage(container, running).rows().get(0));
        }
    }

    private static ByteBuffer rawMaxUsage(NativeCacheRemote remote, long owner, long token, Hash256 container,
        long utcSeconds) {
        var row = com.elfmcys.ysm.proto.storage.RemoteUsageProto.newBuilder().setContainer(container.toString())
            .setSeconds(utcSeconds).build();
        var batch = com.elfmcys.ysm.proto.storage.RemoteUsageBatchProto.newBuilder().addRows(row).build();
        synchronized (remote) {
            return remote.request(batch, (size, cancellation) -> {
                try {
                    var method =
                        NativeCacheRemote.class.getDeclaredMethod("nMaxUsage", long.class, int.class, long.class);
                    method.setAccessible(true);
                    return (ByteBuffer)method.invoke(null, owner, size, cancellation);
                } catch (ReflectiveOperationException failure) {
                    throw new AssertionError(failure);
                }
            }).apply(token);
        }
    }

    private ByteBuffer rawPut(NativePlayerData db, long token, String value) {
        var row = com.elfmcys.ysm.proto.storage.PreferenceRowProto.newBuilder().setModelId(key.toString())
            .setTexture(value).build();
        synchronized (db) {
            return db.request(row, (size, cancellation) -> rawPutSize(db.get(), cancellation, size)).apply(token);
        }
    }

    private ByteBuffer rawPutSize(long owner, long token, int size) {
        try {
            var method = NativePlayerData.class.getDeclaredMethod("nPutTexture", long.class, long.class, long.class,
                int.class, long.class);
            method.setAccessible(true);
            return (ByteBuffer)method.invoke(null, owner, player.getMostSignificantBits(),
                player.getLeastSignificantBits(), size, token);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }

    @Test
    void directRequestsReuseViewsAcrossShrinksAndEmptyMessagesAndDropThemOnClose() throws Exception {
        var buffer = NativeBusinessObject.class.getDeclaredField("requestBuffer");
        buffer.setAccessible(true);
        var model = com.elfmcys.ysm.model.domain.PublishedModelId.model(key);
        NativePlayerData db;
        try (var running = NativeCancellation.create(); var first = NativePlayerData.open(temp, running);
            var second = NativePlayerData.open(temp, running)) {
            db = first;
            assertTrue(first
                .writeRoaming(player, model, NativePlayerData.RoamingWrite.CLEAR, new String[0], new float[0], running)
                .committed());
            assertNull(buffer.get(first));
            assertTrue(first.putTexture(player, key, "1", running).committed());
            var small = (ByteBuffer)buffer.get(first);
            assertTrue(small.isDirect());
            String[] names =
                java.util.stream.IntStream.range(0, 1000).mapToObj(i -> "field" + i).toArray(String[]::new);
            assertTrue(first.writeRoaming(player, model, NativePlayerData.RoamingWrite.REPLACE, names,
                new float[names.length], running).committed());
            var grown = (ByteBuffer)buffer.get(first);
            assertNotSame(small, grown);
            assertEquals(names.length, first.readRoaming(player, model, running).rows().get(0).names().length);
            assertTrue(first
                .writeRoaming(player, model, NativePlayerData.RoamingWrite.CLEAR, new String[0], new float[0], running)
                .committed());
            assertEquals(0, first.readRoaming(player, model, running).rows().get(0).names().length);
            assertEquals("2", first.putTexture(player, key, "2", running).rows().get(0));
            assertSame(grown, buffer.get(first));
            assertTrue(second.putTexture(player, key, "3", running).committed());
            assertNotEquals(MemoryUtil.memAddress(grown), MemoryUtil.memAddress((ByteBuffer)buffer.get(second)));
            for (int size : new int[] {-1, grown.capacity() + 1}) {
                var failure = assertThrows(StorageDeliveryException.class, () -> running.borrow(token -> StorageWire
                    .read(first.get(), () -> rawPutSize(first.get(), token, size), ignored -> List.of())));
                assertEquals(StorageDeliveryException.CommitState.UNKNOWN, failure.commitState());
            }
            assertEquals("3", first.readTexture(player, key, running).rows().get(0));
        }
        assertNull(buffer.get(db));
    }

    @Test
    void playerUuidWordsPreserveNetworkOrderAndSignBits() throws Exception {
        var id = UUID.fromString("fedcba98-7654-3210-89ab-cdef01234567");
        try (var running = NativeCancellation.create(); var db = NativePlayerData.open(temp, running)) {
            assertTrue(db.putTexture(id, key, "blue", running).committed());
            try (var jdbc = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve(StorageFiles.PREFERENCES));
                var statement = jdbc.createStatement();
                var rows = statement.executeQuery("SELECT hex(player_uuid) FROM texture_preference")) {
                assertTrue(rows.next());
                assertEquals("FEDCBA987654321089ABCDEF01234567", rows.getString(1));
            }
        }
    }

    @Test
    void flatIdsRoundTripEveryBitAndExhaustionAcrossJni() throws Exception {
        long[] ids = {0, 1, Long.MAX_VALUE, Long.MIN_VALUE, -1};
        try (var running = NativeCancellation.create(); var allocator = NativeCacheRemote.open(temp, running);
            var jdbc = new com.elfmcys.ysm.testutil.SqliteProcess(temp.resolve(StorageFiles.REMOTE))) {
            for (long expected : ids) {
                jdbc.execute("UPDATE allocator SET next_id=" + expected + ",exhausted=0");
                var allocated = allocator.allocate(running);
                assertTrue(allocated.committed());
                assertEquals(expected, allocated.rows().get(0));
                var name = CacheStorageTypes.formatFileId(expected);
                assertEquals(16, name.length());
                assertTrue(name.matches("[0-9a-f]{16}"));
                assertEquals(expected, CacheStorageTypes.parseFileId(name));
            }
            assertEquals("0000000000000001", CacheStorageTypes.formatFileId(1));
            assertEquals(StorageResult.Failure.CAPACITY, allocator.allocate(running).failure());
            assertThrows(IllegalArgumentException.class, () -> CacheStorageTypes.parseFileId("FFFFFFFFFFFFFFFF"));
            assertThrows(IllegalArgumentException.class, () -> CacheStorageTypes.parseFileId("1"));
            allocator.close();
            assertEquals(StorageResult.Failure.CLOSED, allocator.allocate(running).failure());
        }
    }

    @Test
    void invalidUtf8InCatalogCursorIsAContentFailure() throws Exception {
        try (var running = NativeCancellation.create(); var catalog = NativeCacheCatalog.open(temp, running);
            var db = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve(StorageFiles.CATALOG));
            var statement = db.createStatement()) {
            statement.execute("INSERT INTO scopes(scope,complete) VALUES(CAST(x'ff' AS TEXT),0)");
            var page = catalog.pageScopes("", running);
            assertEquals(StorageResult.Failure.CONTENT, page.failure(), page.toString());
            assertTrue(page.rows().isEmpty());
        }
    }

    @Test
    void flatCatalogSourceFactsOwnershipScopeAndMaintenanceSurviveReopen() throws Exception {
        var identity = new ModelFileIdentity(ModelId.parse("owner/model"), new Hash256(new byte[32]));
        var oldLocation = new CacheStorageTypes.Location(Long.MIN_VALUE, new UUID(0, 1));
        var newLocation = new CacheStorageTypes.Location(-1, new UUID(0, 2));
        var object = new CacheStorageTypes.Converted(oldLocation, "scope", "model-schema", identity, true);
        var diagnostics =
            List.of(new RawModelDiagnostic(RawModelDiagnostic.Kind.UNKNOWN_AUDIO, "sound", "a".repeat(1024 * 1024)),
                new RawModelDiagnostic(RawModelDiagnostic.Kind.INVALID_AUDIO, "sound", "invalid"),
                new RawModelDiagnostic(RawModelDiagnostic.Kind.PHYSICS_MODE2_UNANCHORED, "body", "unanchored"),
                new RawModelDiagnostic(RawModelDiagnostic.Kind.IMAGE_RECOMPRESSION_FAILED, "skin", "image"),
                new RawModelDiagnostic(RawModelDiagnostic.Kind.MOLANG_SYNTAX_DEGRADED, "controller", "detail", 1, 3));
        var source = new CacheStorageTypes.Source("model.zip", identity, java.util.Optional.of(object),
            java.util.Optional.of(new Hash256(new byte[32])), diagnostics,
            java.util.Optional.of(identity.containerId()));
        StorageResult<CacheStorageTypes.Source> snapshot;
        try (var running = NativeCancellation.create(); var catalog = NativeCacheCatalog.open(temp, running)) {
            assertEquals(CacheStorageTypes.ReferenceState.UNKNOWN,
                catalog.references(identity.containerId(), running).rows().get(0).state());
            assertTrue(catalog.setReferencesComplete(true, running).committed());
            assertTrue(catalog.publishSource("scope", source, running).committed());
            assertTrue(catalog.setScopeComplete("scope", true, running).committed());
            snapshot = catalog.lookupSource("scope", "model.zip", running);
            assertEquals(source, snapshot.rows().get(0));
            assertEquals(source.converted(), snapshot.rows().get(0).converted());
            assertEquals(1, catalog.pageSources("scope", "", running).rows().size());
            assertEquals(new CacheStorageTypes.Scope("scope", true), catalog.pageScopes("", running).rows().get(0));
            assertEquals(object,
                catalog.pageConvertedScope("scope", java.util.OptionalLong.empty(), running).rows().get(0));
            assertTrue(catalog.pageConvertedScope("other", java.util.OptionalLong.empty(), running).rows().isEmpty());
            var preview =
                new CacheStorageTypes.ExactFile(oldLocation, java.util.Optional.of(Hash256.parse("ab".repeat(32))));
            assertTrue(
                catalog.publishExact(NativeArtifactIndex.ExactKind.PREVIEW, "preview", preview, running).committed());
            assertEquals(preview,
                catalog.lookupExact(NativeArtifactIndex.ExactKind.PREVIEW, "preview", running).rows().get(0));
            var replacement = new CacheStorageTypes.Converted(newLocation, "scope", "model-schema", identity, true);
            assertTrue(catalog.publishSource("scope",
                new CacheStorageTypes.Source("model.zip", identity, java.util.Optional.of(replacement),
                    java.util.Optional.empty(), java.util.List.of(),
                    java.util.Optional.of(replacement.identity().containerId())),
                running).committed());
            assertTrue(catalog.lookupSource("scope", "model.zip", running).rows().get(0).diagnostics().isEmpty());
            assertTrue(catalog.revokeConverted(oldLocation, running).committed());
            assertTrue(catalog.forgetConverted(oldLocation, running).committed());
            assertEquals(newLocation,
                catalog.lookupSource("scope", "model.zip", running).rows().get(0).converted().orElseThrow().location());
            assertEquals(newLocation,
                catalog.pageConverted(java.util.OptionalLong.empty(), running).rows().get(0).location());
            assertEquals(CacheStorageTypes.ReferenceState.REFERENCED,
                catalog.references(identity.containerId(), running).rows().get(0).state());
            assertTrue(catalog.finishScan("scope", List.of("model.zip"), running).committed());
            assertEquals(CacheStorageTypes.ReferenceState.UNREFERENCED,
                catalog.references(identity.containerId(), running).rows().get(0).state());
            var initial = catalog.readMaintenance(running).rows().get(0);
            assertTrue(initial.lastSuccessUtc().isEmpty());
            assertEquals(0, initial.resetRevision());
            assertTrue(catalog.resetMaintenance(true, running).committed());
            assertTrue(catalog.resetMaintenance(false, running).committed());
            assertEquals(StorageResult.Outcome.REJECTED, catalog.completeMaintenance(0, 100, running).outcome());
            var pending = catalog.readMaintenance(running).rows().get(0);
            assertTrue(pending.pendingAll());
            assertEquals(2, pending.resetRevision());
            assertTrue(pending.lastSuccessUtc().isEmpty());
        }
        assertEquals(oldLocation, snapshot.rows().get(0).converted().orElseThrow().location());
        try (var running = NativeCancellation.create(); var catalog = NativeCacheCatalog.open(temp, running)) {
            assertEquals(2, catalog.readMaintenance(running).rows().get(0).resetRevision());
            assertTrue(catalog.completeMaintenance(2, 100, running).committed());
            var complete = catalog.readMaintenance(running).rows().get(0);
            assertEquals(100, complete.lastSuccessUtc().orElseThrow());
            assertFalse(complete.pendingAll());
        }
    }

    @Test
    void independentBakeSupportsFullIdentityPartitionsAndReadOnlyAccess() throws Exception {
        try (var running = NativeCancellation.create()) {
            assertTrue(NativeBakeIndex.openReadOnly(temp, running).isEmpty());
            assertFalse(Files.exists(temp.resolve(StorageFiles.BAKE)));
        }
        var cid = new Hash256(new byte[32]);
        var partition = new CacheStorageTypes.Partition(CacheStorageTypes.BakeKind.ANIMATION, "animation-schema", cid,
            "binding", "GUI");
        var key = new CacheStorageTypes.BakeKey(partition, "input", "cache-abi", "capability", "engine-package",
            "compiler", "frozen");
        var location = new CacheStorageTypes.Location(-1, new UUID(0, 1));
        var object = new CacheStorageTypes.BakeObject(location, key);
        try (var running = NativeCancellation.create(); var bake = NativeBakeIndex.open(temp, running)) {
            assertTrue(bake.publish(object, running).committed());
            assertTrue(bake.hasPartition(partition, running).rows().get(0));
            assertFalse(bake.hasPartition(
                new CacheStorageTypes.Partition(partition.kind(), partition.cacheVersion(), cid, "binding", "FULL"),
                running).rows().get(0));
            assertEquals(location, bake.lookupExact(key, running).rows().get(0));
            assertEquals(object, bake.pageObjects(java.util.OptionalLong.empty(), running).rows().get(0));
            assertTrue(bake.pageObjects(java.util.OptionalLong.of(-1), running).rows().isEmpty());
            var otherKey = new CacheStorageTypes.BakeKey(partition, "input", "other-abi", key.capability(),
                key.enginePackage(), key.compilation(), key.frozen());
            var otherLocation = new CacheStorageTypes.Location(0, new UUID(0, 2));
            var otherObject = new CacheStorageTypes.BakeObject(otherLocation, otherKey);
            assertTrue(bake.publish(otherObject, running).committed());
            assertEquals(location, bake.lookupExact(key, running).rows().get(0));
            assertEquals(otherLocation, bake.lookupExact(otherKey, running).rows().get(0));
            assertEquals(List.of(otherObject, object),
                bake.pageObjects(java.util.OptionalLong.empty(), running).rows());
        }
        try (var running = NativeCancellation.create();
            var bake = NativeBakeIndex.openReadOnly(temp, running).orElseThrow()) {
            assertEquals(location, bake.lookupExact(key, running).rows().get(0));
            assertEquals(StorageResult.Failure.ACCESS_IO, bake.publish(object, running).failure());
        }
        try (var running = NativeCancellation.create(); var bake = NativeBakeIndex.open(temp, running)) {
            assertTrue(bake.revoke(location, running).committed());
            assertTrue(bake.forget(location, running).committed());
            assertEquals(StorageResult.Outcome.MISSING, bake.lookupExact(key, running).outcome());
        }
    }

    @Test
    void duplicateRoamingScopeCannotReorderAnIncrementAndReplacement() {
        var id = com.elfmcys.ysm.model.domain.PublishedModelId.model(key);
        try (var token = NativeCancellation.create(); var db = NativePlayerData.open(temp, token)) {
            var batch = new NativePlayerData.Batch();
            batch.favourite(player, key, true);
            batch.roaming(player, id, NativePlayerData.RoamingWrite.PATCH, new String[] {"x"}, new float[] {1});
            batch.roaming(player, id, NativePlayerData.RoamingWrite.REPLACE, new String[0], new float[0]);
            assertEquals(StorageDeliveryException.CommitState.ROLLED_BACK, db.writePreferences(batch, row -> {
            }, token).commitState());
            assertEquals(StorageResult.Outcome.MISSING, db.readRoaming(player, id, token).outcome());
            assertEquals(StorageResult.Outcome.MISSING, db.readFavourite(player, key, token).outcome());
        }
    }

    @Test
    void failedPreferencePreflightNeverReportsAnUncertainWrite() {
        var id = com.elfmcys.ysm.model.domain.PublishedModelId.model(key);
        try (var token = NativeCancellation.create(); var db = NativePlayerData.open(temp, token)) {
            assertTrue(db.putSelection(player, id, "previous", null, token).committed());
            var batch = new NativePlayerData.Batch();
            batch.selection(player, id, "next", null);
            batch.favourite(player, key, true);
            var failure = assertThrows(StorageDeliveryException.class, () -> db.writePreferences(batch, row -> {
                throw new StorageDeliveryException(StorageDeliveryException.CommitState.UNKNOWN,
                    new IllegalStateException());
            }, token));
            assertEquals(StorageDeliveryException.CommitState.NOT_COMMITTED, failure.commitState());
            assertEquals("previous", db.readSelection(player, token).rows().get(0).texture());
            assertEquals(StorageResult.Outcome.MISSING, db.readFavourite(player, key, token).outcome());
        }
    }

    @Test
    void batchIdsCannotCrossOwnershipOrWrapAfterExhaustion() throws Exception {
        try (var token = NativeCancellation.create(); var remote = NativeCacheRemote.open(temp, token);
            var second = NativeCacheRemote.open(temp, token);
            var jdbc = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve(StorageFiles.REMOTE));
            var sql = jdbc.createStatement()) {
            assertEquals(IntStream.rangeClosed(1, 64).mapToObj(i -> (long)i).toList(),
                remote.allocate(64, token).rows());
            assertEquals(List.of(65L, 66L), second.allocate(2, token).rows());
            sql.executeUpdate("UPDATE allocator SET next_id=9223372036854775806");
            assertEquals(List.of(Long.MAX_VALUE - 1, Long.MAX_VALUE), remote.allocate(64, token).rows());
            assertEquals(List.of(Long.MIN_VALUE, Long.MIN_VALUE + 1), second.allocate(2, token).rows());
            sql.executeUpdate("UPDATE allocator SET next_id=-3");
            assertEquals(List.of(-3L, -2L, -1L), remote.allocate(64, token).rows());
            assertEquals(StorageResult.Failure.CAPACITY, second.allocate(64, token).failure());
            assertThrows(IllegalArgumentException.class, () -> remote.allocate(65, token));
        }
    }

    @Test
    void bakeBatchPreservesDuplicateKeysAndRollsBackRetirementOnOneStaleToken() throws Exception {
        var partition = new CacheStorageTypes.Partition(CacheStorageTypes.BakeKind.GEOMETRY, "v",
            new Hash256(new byte[32]), "binding", "main");
        var keys = IntStream.range(0, 6)
            .mapToObj(i -> new CacheStorageTypes.BakeKey(partition, "key" + i, "abi", "", "", "", "")).toList();
        var rows = IntStream.range(0, 6)
            .mapToObj(i -> new CacheStorageTypes.BakeObject(new CacheStorageTypes.Location(i + 1, new UUID(0, i)),
                keys.get(i % 5)))
            .toList();
        var locations = rows.stream().map(CacheStorageTypes.BakeObject::location).toList();
        try (var token = NativeCancellation.create(); var bake = NativeBakeIndex.open(temp, token)) {
            assertTrue(bake.publishMany(rows, token).committed());
            assertEquals(List.of(7L, 8L), bake.allocate(8, token).rows());
            assertEquals(
                List.of(Optional.of(locations.get(5)), Optional.empty(), Optional.of(locations.get(1)),
                    Optional.of(locations.get(5))),
                bake.lookupExactMany(List.of(keys.get(0), keys.get(5), keys.get(1), keys.get(0)), token).rows());
            var stale = new java.util.ArrayList<>(locations);
            stale.set(5, new CacheStorageTypes.Location(6, UUID.randomUUID()));
            assertEquals(StorageResult.Outcome.REJECTED, bake.revoke(stale, token).outcome());
            assertEquals(locations.get(1), bake.lookupExact(keys.get(1), token).rows().get(0));
            assertTrue(bake.revoke(locations, token).committed());
            assertEquals(StorageResult.Outcome.REJECTED, bake.forget(stale, token).outcome());
            assertEquals(6, bake.pageObjects(java.util.OptionalLong.empty(), token).rows().size());
            assertTrue(bake.forget(locations, token).committed());
        }
    }

    @Test
    void remoteBatchesPreserveOrderAndRollbackLaterSliceFailures() throws Exception {
        var rows = IntStream.range(0, 7)
            .mapToObj(i -> new NativeCacheRemote.Metadata("source" + i,
                new CacheStorageTypes.Location(i + 10, new UUID(0, i)),
                new ModelFileIdentity(key, new Hash256(ByteBuffer.allocate(32).putInt(i).array()))))
            .toList();
        var hashes = rows.stream().map(row -> row.identity().containerId()).toList();
        var references =
            rows.stream().map(row -> new CacheStorageTypes.SourceReference(row.source(), row.identity())).toList();
        var kind = NativeArtifactIndex.ExactKind.METADATA;
        try (var token = NativeCancellation.create(); var remote = NativeCacheRemote.open(temp, token);
            var jdbc = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve(StorageFiles.REMOTE));
            var sql = jdbc.createStatement()) {
            assertTrue(remote.setReferencesComplete(true, token).committed());
            sql.execute("CREATE TRIGGER fail_ref BEFORE INSERT ON content_refs WHEN new.source='source6' "
                + "BEGIN SELECT RAISE(ABORT,'injected'); END");
            assertEquals(StorageDeliveryException.CommitState.ROLLED_BACK,
                remote.publishMetadataMany(rows, token).commitState());
            assertTrue(remote.lookupExactMany(kind, List.of("source0", "source6"), token).rows().stream()
                .allMatch(Optional::isEmpty));
            assertTrue(remote.referencesMany(hashes, token).rows().stream()
                .allMatch(row -> row.state() == CacheStorageTypes.ReferenceState.UNREFERENCED));
            sql.execute("DROP TRIGGER fail_ref");
            sql.execute("CREATE TRIGGER skip_file BEFORE INSERT ON exact WHEN new.key='source6' "
                + "BEGIN SELECT RAISE(IGNORE); END");
            assertEquals(StorageDeliveryException.CommitState.ROLLED_BACK,
                remote.publishMetadataMany(rows, token).commitState());
            assertEquals(StorageResult.Outcome.MISSING, remote.lookupExact(kind, "source0", token).outcome());
            sql.execute("DROP TRIGGER skip_file");
            assertTrue(remote.publishMetadataMany(rows, token).committed());
            var hit = Optional.of(new CacheStorageTypes.ExactFile(rows.get(3).location(), Optional.empty()));
            assertEquals(List.of(hit, Optional.empty(), hit),
                remote.lookupExactMany(kind, List.of("source3", "missing", "source3"), token).rows());
            assertTrue(remote.setReferences(references.subList(2, 7), false, token).committed());
            assertEquals(
                List.of(CacheStorageTypes.ReferenceState.REFERENCED, CacheStorageTypes.ReferenceState.UNREFERENCED,
                    CacheStorageTypes.ReferenceState.REFERENCED),
                remote.referencesMany(List.of(hashes.get(1), hashes.get(6), hashes.get(1)), token).rows().stream()
                    .map(CacheStorageTypes.References::state).toList());
            var times = new java.util.LinkedHashMap<Hash256, Long>();
            hashes.forEach(hash -> times.put(hash, 10L));
            sql.execute("CREATE TRIGGER fail_time BEFORE INSERT ON usage WHEN new.container='" + hashes.get(6)
                + "' BEGIN SELECT RAISE(ABORT,'injected'); END");
            assertEquals(StorageDeliveryException.CommitState.ROLLED_BACK, remote.maxUsage(times, token).commitState());
            assertEquals(StorageResult.Outcome.MISSING, remote.readUsage(hashes.get(0), token).outcome());
            sql.execute("DROP TRIGGER fail_time");
            assertTrue(remote.maxUsage(times, token).committed());
            assertTrue(remote.maxUsage(Map.of(hashes.get(0), 4L, hashes.get(1), 15L), token).committed());
            assertEquals(List.of(10L), remote.readUsage(hashes.get(0), token).rows());
            assertEquals(List.of(15L), remote.readUsage(hashes.get(1), token).rows());
        }
    }

    @Test
    void flatRemoteReferencesRequireAcceptedIdentityAndCoverage() throws Exception {
        var identity = new ModelFileIdentity(ModelId.parse("owner/model"), new Hash256(new byte[32]));
        var location = new CacheStorageTypes.Location(Long.MIN_VALUE, new UUID(0, 1));
        try (var running = NativeCancellation.create(); var remote = NativeCacheRemote.open(temp, running)) {
            assertEquals(CacheStorageTypes.ReferenceState.UNKNOWN,
                remote.references(identity.containerId(), running).rows().get(0).state());
            assertTrue(remote.setReferencesComplete(true, running).committed());
            assertTrue(remote.publishExact(NativeArtifactIndex.ExactKind.METADATA, "metadata",
                new CacheStorageTypes.ExactFile(location, java.util.Optional.empty()), running).committed());
            assertEquals(location, remote.lookupExact(NativeArtifactIndex.ExactKind.METADATA, "metadata", running)
                .rows().get(0).location());
            assertTrue(remote.maxUsage(identity.containerId(), 20, running).committed());
            assertEquals(20, remote.readUsage(identity.containerId(), running).rows().get(0));
            assertEquals(CacheStorageTypes.ReferenceState.UNREFERENCED,
                remote.references(identity.containerId(), running).rows().get(0).state());
            assertTrue(remote.setReferencesComplete(false, running).committed());
            assertEquals(CacheStorageTypes.ReferenceState.UNKNOWN,
                remote.references(identity.containerId(), running).rows().get(0).state());
            assertTrue(remote.setReference("accepted", identity, true, running).committed());
            assertEquals(CacheStorageTypes.ReferenceState.REFERENCED,
                remote.references(identity.containerId(), running).rows().get(0).state());
            assertTrue(remote.setReference("accepted", identity, false, running).committed());
            assertTrue(remote.setReferencesComplete(true, running).committed());
            assertEquals(CacheStorageTypes.ReferenceState.UNREFERENCED,
                remote.references(identity.containerId(), running).rows().get(0).state());
            try (var cancelled = NativeCancellation.create()) {
                cancelled.request();
                assertEquals(StorageResult.Outcome.CANCELLED,
                    remote.references(identity.containerId(), cancelled).outcome());
            }
        }
    }

}
