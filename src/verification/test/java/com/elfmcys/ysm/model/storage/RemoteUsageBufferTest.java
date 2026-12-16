package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.testutil.StorageFiles;
import com.elfmcys.ysm.AssetPaths;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import org.apache.logging.log4j.Level;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.natives.storage.StorageResult;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.junit.jupiter.api.Assertions.*;

class RemoteUsageBufferTest {
    enum Admission {
        ACCEPTED, CANCELLED, AT_CAPACITY, SEALED
    }

    @TempDir
    Path temp;

    @ParameterizedTest
    @EnumSource(Admission.class)
    void usageBatchKeepsTheRootRegisteredUntilActualTermination(Admission admission) throws Exception {
        var paths = AssetPaths.localOnly(temp, temp.resolve("config"), temp.resolve("builtin"));
        try (var storage = ModelStorageInfra.open(paths)) {
            var region = storage.remote();
            var root = region.consumers();
            var work = storage.databaseWork();
            var container = hash(1);
            var remoteDb = region.root().resolve("f").resolve(StorageFiles.REMOTE);
            assertEquals(List.of(),
                region.cache().remoteIndex().execute((db, token) -> db.readUsage(container, token)).rows());

            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            work.submitTask(token -> {
                entered.countDown();
                boolean interrupted = false;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                try {
                    while (true) {
                        try {
                            assertTrue(release.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
                            return StorageResult.refused(StorageResult.Failure.CANCELLED);
                        } catch (InterruptedException expected) {
                            interrupted = true;
                        }
                    }
                } finally {
                    if (interrupted)
                        Thread.currentThread().interrupt();
                }
            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                if (admission == Admission.AT_CAPACITY) {
                    for (int i = 1; i < DatabaseWork.MAXIMUM_JOBS; i++)
                        work.submitTask(token -> StorageResult.refused(StorageResult.Failure.CANCELLED));
                } else if (admission == Admission.SEALED) {
                    root.seal();
                }
                region.delivered(container, 700);
                storage.tick(TimeUnit.SECONDS.toNanos(1));

                CompletableFuture<Void> closingWork = null;
                if (admission == Admission.CANCELLED) {
                    var tail = work.submitTask(token -> fail("Queued job executed"));
                    closingWork = CompletableFuture.runAsync(work::close);
                    assertEquals(StorageResult.Failure.CLOSED,
                        tail.result().toCompletableFuture().get(5, TimeUnit.SECONDS).failure());
                }
                root.seal();
                var closingRoot = CompletableFuture.runAsync(root::close);
                if (admission == Admission.ACCEPTED)
                    assertThrows(TimeoutException.class, () -> closingRoot.get(100, TimeUnit.MILLISECONDS));
                else
                    closingRoot.get(5, TimeUnit.SECONDS);
                assertNull(usageSeconds(remoteDb, container));

                release.countDown();
                closingRoot.get(5, TimeUnit.SECONDS);
                if (closingWork != null)
                    closingWork.get(5, TimeUnit.SECONDS);
                work.awaitIdle();
                if (admission == Admission.ACCEPTED)
                    assertEquals(700L, usageSeconds(remoteDb, container));
                else
                    assertNull(usageSeconds(remoteDb, container));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void fullUsagePageUsesOneWriteAndRetainsEachMaximum() throws Exception {
        var paths = AssetPaths.localOnly(temp, temp.resolve("config"), temp.resolve("builtin"));
        try (var storage = ModelStorageInfra.open(paths)) {
            var region = storage.remote();
            var index = region.cache().remoteIndex();
            assertEquals(List.of(), index.execute((db, token) -> db.readUsage(hash(1), token)).rows());
            try (var trace = new TraceTestScope(); var ignored = StorageTrace.batch(trace.client().context())) {
                trace.client().set(TraceCategory.STORAGE, true);
                for (int i = 0; i < 64; i++) {
                    region.delivered(hash(i), 600 + i);
                    region.delivered(hash(i), 500);
                }
                storage.tick(0);
                storage.databaseWork().awaitIdle();
                trace.flush();
                assertEquals(1, trace.count(Level.INFO, "db-commit"));
            }
            assertEquals(List.of(663L), index.execute((db, token) -> db.readUsage(hash(63), token)).rows());
        }
    }

    @Test
    void blockedUsageReservesOneDatabaseJobAcrossTicksAndKeepsPreferencesDurable() throws Exception {
        var paths = AssetPaths.localOnly(temp, temp.resolve("config"), temp.resolve("builtin"));
        var player = UUID.randomUUID();
        var previous = PlayerPreferencesTest.id("1.0.0");
        var next = PlayerPreferencesTest.id("2.0.0");
        var fields = PlayerPreferencesTest.FIELDS;
        var selected = new PlayerPreferences.LocalSelection(next, "blue");
        var favourite = com.elfmcys.ysm.model.domain.ModelId.parse("owner/model@2.0.0");
        try (var storage = ModelStorageInfra.open(paths)) {
            var work = storage.databaseWork();
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            work.submitTask(token -> {
                entered.countDown();
                try {
                    if (!release.await(15, TimeUnit.SECONDS))
                        throw new AssertionError("Admission blocked on the database worker");
                } catch (InterruptedException failure) {
                    throw new AssertionError(failure);
                }
                return StorageResult.refused(StorageResult.Failure.CANCELLED);
            });
            var prefs = storage.preferences();
            StorageWriteBuffer.Operation<NamedRoamingSnapshot> write;
            StorageWriteBuffer.Operation<NamedRoamingSnapshot> restore;
            StorageWriteBuffer.Operation<PlayerPreferences.LocalSelection> selection;
            StorageWriteBuffer.Operation<Boolean> star;
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                storage.remote().delivered(hash(0), 700);
                for (int i = 0; i < 2112; i++) {
                    storage.remote().delivered(hash(i), 17);
                    if ((i + 1) % 64 == 0)
                        storage.tick(0);
                }
                storage.remote().delivered(hash(575), 52);
                storage.remote().delivered(hash(575), 31);
                write = prefs.writeRoaming(player, previous, PlayerPreferencesTest.payload(9));
                selection = prefs.writeSelection(player, selected);
                star = prefs.writeFavourite(player, favourite, true);
                restore = prefs.restoreRoaming(player, next, fields);
                for (var operation : List.of(write, selection, star, restore))
                    assertEquals(StorageWriteBuffer.Admission.QUEUED, operation.admission());
                storage.tick(TimeUnit.SECONDS.toNanos(1));
                // The gate, one usage batch and the preferences batch are the only occupied jobs.
                for (int i = 0; i < DatabaseWork.MAXIMUM_JOBS - 3; i++) {
                    var queued = work.submitTask(token -> StorageResult.refused(StorageResult.Failure.CANCELLED));
                    assertFalse(queued.result().toCompletableFuture().isDone());
                }
                assertEquals(StorageResult.Failure.CAPACITY,
                    work.submitTask(token -> StorageResult.refused(StorageResult.Failure.CANCELLED)).result()
                        .toCompletableFuture().join().failure());
            } finally {
                release.countDown();
            }
            assertTrue(PreferenceTestDriver.await(prefs, write).committed());
            assertTrue(PreferenceTestDriver.await(prefs, selection).committed());
            assertTrue(PreferenceTestDriver.await(prefs, star).committed());
            assertTrue(PreferenceTestDriver.await(prefs, restore).committed());
            work.awaitIdle();
            for (int second = 2; second <= 10; second++) {
                storage.tick(TimeUnit.SECONDS.toNanos(second));
                work.awaitIdle();
            }
        }
        try (var reopened = ModelStorageInfra.open(paths)) {
            for (var identity : List.of(previous, next)) {
                var stored = PreferenceTestDriver.await(reopened.preferences(),
                    reopened.preferences().readRoaming(player, identity, fields));
                assertEquals(java.util.Map.of("value", 9F), TestNamedRoamingSnapshots.named(stored.rows().get(0)));
            }
            var prefs = reopened.preferences();
            assertEquals(List.of(selected), PreferenceTestDriver.await(prefs, prefs.readSelection(player)).rows());
            assertEquals(List.of(true),
                PreferenceTestDriver.await(prefs, prefs.readFavourite(player, favourite)).rows());
            var index = reopened.remote().cache().remoteIndex();
            assertEquals(List.of(700L), index.execute((db, token) -> db.readUsage(hash(0), token)).rows());
            assertEquals(List.of(17L), index.execute((db, token) -> db.readUsage(hash(63), token)).rows());
            assertEquals(List.of(52L), index.execute((db, token) -> db.readUsage(hash(575), token)).rows());
            assertEquals(StorageResult.Outcome.MISSING,
                index.execute((db, token) -> db.readUsage(hash(576), token)).outcome());
        }
    }

    private static Hash256 hash(int value) {
        return new Hash256(ByteBuffer.allocate(Hash256.SIZE).putInt(value).array());
    }

    private static Long usageSeconds(Path database, Hash256 container) throws Exception {
        try (var sql = DriverManager.getConnection("jdbc:sqlite:" + database.toUri() + "?mode=ro");
            var query = sql.prepareStatement("SELECT seconds FROM usage WHERE container = ?")) {
            query.setString(1, container.toString());
            try (var rows = query.executeQuery()) {
                return rows.next() ? rows.getLong(1) : null;
            }
        }
    }
}
