package com.elfmcys.ysm.model.storage;

import static com.elfmcys.ysm.testutil.StorageFiles.PREFERENCES;

import static com.elfmcys.ysm.model.storage.PlayerPreferencesTest.*;
import static com.elfmcys.ysm.model.storage.TestNamedRoamingSnapshots.fromMap;
import static com.elfmcys.ysm.model.storage.TestNamedRoamingSnapshots.named;
import static org.junit.jupiter.api.Assertions.*;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.TraceTestScope;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.natives.storage.NativePlayerData;
import com.elfmcys.ysm.natives.storage.StorageDeliveryException;
import com.elfmcys.ysm.natives.storage.StorageDeliveryException.CommitState;
import com.elfmcys.ysm.natives.storage.StorageResult;
import com.elfmcys.ysm.testutil.LogCapture;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class StorageWriteBufferTest {
    @TempDir
    Path temp;

    @Test
    void queuedWritesAndTheirReadFitTogether() throws Exception {
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            var fields = new TreeMap<String, Float>();
            for (int i = 0; i < 64; i++)
                fields.put("field" + String.format(Locale.ROOT, "%027d", i), (float)i);
            var value = fromMap(fields);
            var writes = new ArrayList<StorageWriteBuffer.Operation<NamedRoamingSnapshot>>();
            for (int i = 0; i < 128; i++) {
                var write = prefs.writeRoaming(U, item(i), value);
                assertEquals(StorageWriteBuffer.Admission.QUEUED, write.admission());
                writes.add(write);
            }
            var read = prefs.readRoaming(U, item(43), fields.keySet());
            assertNull(read.poll());
            assertTrue(writes.stream().allMatch(write -> write.poll() == null));
            for (var write : writes)
                assertTrue(await(prefs, write).committed());
            assertEquals(value, found(prefs, read));
            for (int i = 0; i < writes.size(); i++)
                assertEquals(value, raw(item(i)).rows().get(0));
        }
    }

    @Test
    void fullMixedWindowUsesOnePreflightAndOneWrite() throws Exception {
        var model = ModelId.parse("owner/model");
        var scope = PublishedModelId.model(model);
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            committed(prefs, prefs.writeFavourite(U, model, false));
            try (var trace = new TraceTestScope(); var ignored = StorageTrace.batch(trace.client().context())) {
                trace.client().set(TraceCategory.STORAGE, true);
                for (int i = 0; i < 16; i++) {
                    var player = new UUID(i, i);
                    prefs.writeFavourite(player, model, true);
                    prefs.writeTexture(player, model, "blue");
                    prefs.writeSelection(player, new PlayerPreferences.LocalSelection(scope, "blue"));
                    prefs.writes().offerRoaming(player, scope, payload(i));
                }
                prefs.writes().tick(0);
                var writes = prefs.writes().closeAndDrain();
                assertEquals(64, writes.size());
                assertTrue(writes.stream().allMatch(report -> report.commitState() == CommitState.COMMITTED));
                trace.flush();
                assertEquals(1, trace.count(Level.INFO, "db-found"));
                assertEquals(1, trace.count(Level.INFO, "db-commit"));
            }
        }
    }

    @Test
    void mixedUpdatesBindEachPlayerAndSplitLargePatchesWithoutLosingEmptyScopes() throws Exception {
        var zero = new UUID(0, 0);
        var negative = new UUID(Long.MIN_VALUE, -1);
        var model = ModelId.parse("owner/model");
        var scope = PublishedModelId.model(model);
        var first = new PlayerPreferences.LocalSelection(scope, "red");
        var second = new PlayerPreferences.LocalSelection(PublishedModelId.INTRINSIC_DEFAULT, "");
        var fields = new TreeMap<String, Float>();
        for (int i = 0; i < 521; ++i)
            fields.put("item" + i, (float)i);
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            var selected = prefs.writeSelection(zero, first);
            prefs.writeSelection(negative, second);
            var old = prefs.writeTexture(negative, model, "old");
            prefs.writeTexture(negative, model, "blue");
            prefs.writeTexture(zero, model, "red");
            prefs.writeFavourite(zero, model, false);
            prefs.writeFavourite(negative, model, true);
            prefs.writes().offerRoaming(zero, scope, fromMap(fields));
            prefs.writes().offerRoaming(negative, scope, payload(-0F));
            prefs.writes().offerRoaming(V, scope, fromMap(Map.of()));
            prefs.writeRoaming(U, scope, payload(42));
            assertEquals(first, found(prefs, selected));
            assertEquals(StorageResult.Outcome.SUPERSEDED, old.poll().outcome());
            assertTrue(prefs.writes().closeAndDrain().stream().allMatch(StorageWriteBuffer.WriteResult::succeeded));
        }
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            assertEquals(first, found(prefs, prefs.readSelection(zero)));
            assertEquals(second, found(prefs, prefs.readSelection(negative)));
            assertEquals("blue", found(prefs, prefs.readTexture(negative, model)));
            assertEquals("red", found(prefs, prefs.readTexture(zero, model)));
            assertFalse(found(prefs, prefs.readFavourite(zero, model)));
            assertTrue(found(prefs, prefs.readFavourite(negative, model)));
            assertEquals(fields, named(found(prefs, prefs.readRoaming(zero, scope, fields.keySet()))));
            assertEquals(payload(-0F), found(prefs, prefs.readRoaming(negative, scope, FIELDS)));
            assertTrue(named(found(prefs, prefs.readRoaming(V, scope, FIELDS))).isEmpty());
            assertEquals(payload(42), found(prefs, prefs.readRoaming(U, scope, FIELDS)));
        }
    }

    @Test
    void lateSliceFailureRollsBackAllTablesButCannotCrossAnOverlayRead() throws Exception {
        var model = ModelId.parse("owner/model");
        var scope = PublishedModelId.model(model);
        var fields = new TreeMap<String, Float>();
        for (int i = 0; i < 513; ++i)
            fields.put("item" + i, (float)i);
        fields.put("z", -1F);
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            committed(prefs, prefs.writeRoaming(U, scope, payload(3)));
            sql("CREATE TRIGGER reject_tail BEFORE INSERT ON roaming_value WHEN NEW.name='z' "
                + "BEGIN SELECT RAISE(ABORT, 'tail'); END");
            var before = prefs.writeFavourite(U, model, true);
            var observed = prefs.readFavourite(U, model);
            var favourite = prefs.writeFavourite(U, model, false);
            var selection = prefs.writeSelection(U, new PlayerPreferences.LocalSelection(scope, "blue"));
            var texture = prefs.writeTexture(U, model, "blue");
            var replacement = prefs.writeRoaming(U, scope, fromMap(fields));
            assertTrue(found(prefs, observed));
            committed(prefs, before);
            for (var op : List.of(favourite, selection, texture, replacement))
                assertEquals(CommitState.ROLLED_BACK, await(prefs, op).commitState());
            assertFalse(found(prefs, prefs.readFavourite(U, model)));
            sql("DROP TRIGGER reject_tail");
            assertEquals(4, prefs.writes().closeAndDrain().stream()
                .filter(report -> report.commitState() == CommitState.ROLLED_BACK).count());
        }
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            assertTrue(found(prefs, prefs.readFavourite(U, model)));
            assertEquals(StorageResult.Outcome.MISSING, await(prefs, prefs.readSelection(U)).outcome());
            assertEquals(StorageResult.Outcome.MISSING, await(prefs, prefs.readTexture(U, model)).outcome());
            assertEquals(payload(3), raw(scope).rows().get(0));
        }
    }

    @Test
    void unreadableReplacementRollsBackItsSegmentAndExplicitClearStillRepairsIt() throws Exception {
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            committed(prefs, prefs.writeRoaming(U, item(1), payload(1)));
            committed(prefs, prefs.writeRoaming(U, item(2), payload(2)));
            corrupt(temp, item(2));
            var healthy = prefs.writeRoaming(U, item(1), payload(3));
            var corrupt = prefs.writeRoaming(U, item(2), payload(4));
            assertEquals(CommitState.ROLLED_BACK, await(prefs, healthy).commitState());
            assertEquals(StorageResult.Failure.CONTENT, await(prefs, corrupt).failure());
            assertEquals(payload(1), raw(item(1)).rows().get(0));
            assertEquals(StorageResult.Failure.CONTENT, raw(item(2)).failure());
            committed(prefs, prefs.clearRoaming(U, item(2)));
            assertTrue(named(raw(item(2)).rows().get(0)).isEmpty());
        }
    }

    @Test
    void onlyUnfinishedOperationsLimitAdmission() throws Exception {
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            var values = new ArrayList<StorageWriteBuffer.Operation<NamedRoamingSnapshot>>();
            for (int i = 0; i < 256; i++) {
                var write = prefs.writeRoaming(U, item(i), payload(i));
                assertEquals(StorageWriteBuffer.Admission.QUEUED, write.admission());
                values.add(write);
            }
            var refused = prefs.writeRoaming(U, item(256), payload(256));
            assertEquals(StorageWriteBuffer.Admission.FULL, refused.admission());
            assertEquals(StorageResult.Failure.CAPACITY, refused.poll().failure());
            assertTrue(values.stream().allMatch(write -> write.poll() == null));
            prefs.writes().tick(0);
            work.awaitIdle();
            var admitted = prefs.writeRoaming(U, item(256), payload(256));
            assertEquals(StorageWriteBuffer.Admission.QUEUED, admitted.admission());
            committed(prefs, admitted);
            assertTrue(values.stream().allMatch(write -> write.poll().committed()));
        }
    }

    @Test
    void failedValuesEvictOldestWithoutLosingCommitFactsOrRetrying() throws Exception {
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            committed(prefs, prefs.writeRoaming(U, id("1.0.0"), payload(0)));
            sql("CREATE TRIGGER reject_insert BEFORE INSERT ON roaming_value BEGIN SELECT RAISE(ABORT, 'test'); END");
            for (int start = 0; start < 258; start += 64) {
                var writes = new ArrayList<StorageWriteBuffer.Operation<NamedRoamingSnapshot>>();
                for (int i = start; i < Math.min(start + 64, 258); i++) {
                    var write = prefs.writeRoaming(U, item(i), payload(i));
                    assertEquals(StorageWriteBuffer.Admission.QUEUED, write.admission());
                    writes.add(write);
                }
                for (var write : writes)
                    assertFalse(await(prefs, write).committed());
            }
            assertEquals(StorageResult.Outcome.MISSING, await(prefs, prefs.readRoaming(U, item(1), FIELDS)).outcome());
            assertEquals(payload(2), found(prefs, prefs.readRoaming(U, item(2), FIELDS)));
            sql("DROP TRIGGER reject_insert");
            var healthy = prefs.writeRoaming(U, item(300), payload(300));
            var overwrite = prefs.writeRoaming(U, item(2), payload(999));
            var read = prefs.readRoaming(U, item(2), FIELDS);
            assertEquals(StorageWriteBuffer.Admission.QUEUED, healthy.admission());
            assertEquals(StorageWriteBuffer.Admission.QUEUED, overwrite.admission());
            committed(prefs, healthy);
            committed(prefs, overwrite);
            assertEquals(payload(999), found(prefs, read));
            var report = prefs.writes().closeAndDrain();
            assertEquals(258, report.stream().filter(row -> row.commitState() == CommitState.ROLLED_BACK).count());
            assertEquals(payload(300), raw(item(300)).rows().get(0));
            assertEquals(payload(999), raw(item(2)).rows().get(0));
            assertEquals(StorageResult.Outcome.MISSING, raw(item(257)).outcome());
        }
    }

    @ParameterizedTest
    @EnumSource(CommitState.class)
    void closeAndIndividualDeliveryRetainExactCommitFacts(CommitState state) throws Exception {
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            var key = new StorageWriteBuffer.RoamingKey(U, item(1));
            var attempts = new AtomicInteger();
            var write = prefs.writes().write(key, payload(1), token -> {
                attempts.incrementAndGet();
                if (state != CommitState.NOT_COMMITTED) {
                    var batch = new NativePlayerData.Batch();
                    var value = payload(1);
                    batch.roaming(U, key.identity(), NativePlayerData.RoamingWrite.PATCH, value.names(),
                        value.values());
                    assertTrue(prefs.commit(batch, token).committed());
                }
                throw new StorageDeliveryException(state, new IllegalStateException("delivery"));
            }, false);
            assertEquals(state, assertThrows(StorageDeliveryException.class, () -> await(prefs, write)).commitState());
            if (state != CommitState.NOT_COMMITTED)
                put(item(1), payload(42));
            var expected = state == CommitState.COMMITTED ? payload(42) : payload(1);
            assertEquals(expected, found(prefs, prefs.readRoaming(U, item(1), FIELDS)));
            committed(prefs, prefs.writeRoaming(U, item(1), payload(7)));
            var report = prefs.writes().closeAndDrain();
            assertEquals(List.of(state), report.stream().filter(row -> row.deliveryFailure() != null)
                .map(StorageWriteBuffer.WriteResult::commitState).toList());
            assertEquals(1, attempts.get());
        }
    }

    @Test
    void coalescedPatchesTouchOnlyChangedNamesAndRespectReadAndClearBoundaries() throws Exception {
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            var model = item(1);
            var fields = Set.of("a", "b", "stable");
            committed(prefs, prefs.writeRoaming(U, model, fromMap(Map.of("stable", -0F, "a", 1F))));
            sql("CREATE TRIGGER untouched BEFORE UPDATE ON roaming_value WHEN OLD.name='stable' "
                + "BEGIN SELECT RAISE(ABORT, 'rewrote stable'); END");
            sql("CREATE TRIGGER no_replace BEFORE DELETE ON roaming_value "
                + "BEGIN SELECT RAISE(ABORT, 'replaced scope'); END");
            sql("CREATE TRIGGER superseded BEFORE UPDATE ON roaming_value WHEN NEW.value_bits=1073741824 "
                + "BEGIN SELECT RAISE(ABORT, 'intermediate value'); END");
            prefs.writes().offerRoaming(U, model, fromMap(Map.of("a", 2F, "b", 3F)));
            prefs.writes().offerRoaming(U, model, fromMap(Map.of("a", 4F)));
            var first = prefs.readRoaming(U, model, fields);
            prefs.writes().offerRoaming(U, model, fromMap(Map.of("b", 5F)));
            var second = prefs.readRoaming(U, model, fields);
            assertEquals(Map.of("a", 4F, "b", 3F, "stable", -0F), named(found(prefs, first)));
            var expected = Map.of("a", 4F, "b", 5F, "stable", -0F);
            assertEquals(expected, named(found(prefs, second)));
            assertEquals(expected, named(raw(model).rows().get(0)));
            sql("DROP TRIGGER no_replace");
            var clear = prefs.clearRoaming(U, model);
            prefs.writes().offerRoaming(U, model, fromMap(Map.of("a", 6F)));
            assertEquals(Map.of("a", 6F), named(found(prefs, prefs.readRoaming(U, model, fields))));
            committed(prefs, clear);
            assertTrue(prefs.writes().closeAndDrain().stream().allMatch(StorageWriteBuffer.WriteResult::succeeded));
            assertEquals(Map.of("a", 6F), named(raw(model).rows().get(0)));
        }
    }

    @Test
    void readAndClearFreezeTheirFifoPositionsAndSeparateCoalescing() throws Exception {
        try (var work = new DatabaseWork(); var gate = new WorkerGate(work)) {
            var prefs = new PlayerPreferences(temp, work);
            var older = prefs.writeRoaming(U, item(1), payload(1));
            var first = prefs.writeRoaming(U, item(1), payload(2));
            var read = prefs.readRoaming(U, item(1), FIELDS);
            var clear = prefs.clearRoaming(U, item(1));
            var empty = prefs.readRoaming(U, item(1), FIELDS);
            var last = prefs.writeRoaming(U, item(1), payload(3));
            var latest = prefs.readRoaming(U, item(1), FIELDS);
            prefs.writes().tick(0);
            assertEquals(StorageResult.Outcome.SUPERSEDED, older.poll().outcome());
            assertEquals(payload(2), read.poll().result().rows().get(0));
            assertTrue(named(empty.poll().result().rows().get(0)).isEmpty());
            assertEquals(payload(3), latest.poll().result().rows().get(0));
            assertNull(first.poll());
            gate.close();
            committed(prefs, first);
            committed(prefs, clear);
            committed(prefs, last);
            assertEquals(payload(3), raw(item(1)).rows().get(0));
        }
    }

    @Test
    void oldFailureCompletingAfterReplacementCannotReinstallItsValue() throws Exception {
        try (var work = new DatabaseWork(); var gate = new WorkerGate(work)) {
            var prefs = new PlayerPreferences(temp, work);
            var key = new StorageWriteBuffer.RoamingKey(U, item(1));
            var first = prefs.writes().write(key, payload(1),
                token -> StorageResult.refused(StorageResult.Failure.ACCESS_IO), false);
            var readOld = prefs.readRoaming(U, item(1), FIELDS);
            prefs.writes().tick(0);
            var replacement = prefs.writeRoaming(U, item(1), payload(2));
            prefs.writes().tick(1);
            gate.close();
            work.awaitIdle();
            assertFalse(first.poll().committed());
            var readNew = prefs.readRoaming(U, item(1), FIELDS);
            assertEquals(payload(1), found(prefs, readOld));
            assertEquals(payload(2), found(prefs, readNew));
            committed(prefs, replacement);
            assertEquals(payload(2), raw(item(1)).rows().get(0));
        }
    }

    @Test
    void diskReadBeforeAWriteKeepsItsOriginalValue() throws Exception {
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            committed(prefs, prefs.writeRoaming(U, item(1), payload(1)));
            prefs.writes().tick(0);
            try (var gate = new WorkerGate(work)) {
                var read = prefs.readRoaming(U, item(1), FIELDS);
                var replacement = prefs.writeRoaming(U, item(1), payload(2));
                prefs.writes().tick(1);
                assertNull(read.poll());
                gate.close();
                assertEquals(payload(1), found(prefs, read));
                committed(prefs, replacement);
                assertEquals(payload(2), raw(item(1)).rows().get(0));
            }
        }
    }

    @Test
    void queuedRestoreCanBeCancelledAfterBatchReachedDatabaseWork() throws Exception {
        try (var work = new DatabaseWork(); var gate = new WorkerGate(work)) {
            var prefs = new PlayerPreferences(temp, work);
            var restore = prefs.restoreRoaming(U, item(1), FIELDS);
            prefs.writes().tick(0);
            assertEquals(StorageWriteBuffer.Admission.ACCEPTED, restore.admission());
            restore.cancel();
            gate.close();
            work.awaitIdle();
            assertEquals(StorageResult.Failure.CANCELLED, restore.poll().failure());
            assertEquals(StorageResult.Outcome.MISSING, raw(item(1)).outcome());
        }
    }

    @Test
    void reportsImmediateRestoreRefusalsAndKeepsPreAttemptCancellationQuiet() {
        try (var log = new LogCapture(YesSteveModel.LOGGER); var work = new DatabaseWork();
            var trace = StorageTrace.use(RuntimeTrace.client().context())) {
            var prefs = new PlayerPreferences(temp, work);
            var cancelled = prefs.restoreRoaming(U, item(1), FIELDS);
            cancelled.cancel();
            var selection = new PlayerPreferences.LocalSelection(item(1), "");
            for (var i = 0; i < 255; i++)
                assertEquals(StorageWriteBuffer.Admission.QUEUED, prefs.writeSelection(U, selection).admission());

            assertEquals(StorageWriteBuffer.Admission.FULL, prefs.writes().offerRoaming(U, item(2), payload(2)));
            var full = prefs.restoreRoaming(U, item(2), FIELDS);
            assertEquals(StorageWriteBuffer.Admission.FULL, full.admission());
            assertEquals(StorageResult.Failure.CAPACITY, full.poll().failure());
            prefs.writes().closeAndDrain();
            assertEquals(StorageResult.Outcome.CANCELLED, cancelled.poll().outcome());
            assertEquals(StorageWriteBuffer.Admission.CLOSED, prefs.writes().offerRoaming(U, item(3), payload(3)));
            var closed = prefs.restoreRoaming(U, item(3), FIELDS);
            assertEquals(StorageWriteBuffer.Admission.CLOSED, closed.admission());
            assertEquals(StorageResult.Failure.CLOSED, closed.poll().failure());

            var errors = log.events().stream().filter(event -> event.getLevel() == Level.ERROR)
                .map(event -> event.getMessage().getFormattedMessage())
                .filter(message -> message.contains("Roaming query player=" + U)).toList();
            assertEquals(2, errors.size());
            assertTrue(errors.get(0).contains("model=" + item(2) + " outcome=REJECTED reason=CAPACITY"));
            assertTrue(errors.get(1).contains("model=" + item(3) + " outcome=REJECTED reason=CLOSED"));
        }
    }

    @Test
    void restoreBegunOnWorkerCompletesOnlyItsOriginalKey() throws Exception {
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var key = new StorageWriteBuffer.RoamingKey(U, item(1));
            var original = prefs.writes().restore(key, null, view -> token -> {
                entered.countDown();
                waitFor(release);
                try (var db = NativePlayerData.open(temp, token)) {
                    return db
                        .writeRoaming(key.player(), key.identity(), NativePlayerData.RoamingWrite.FILL,
                            payload(9).names(), payload(9).values(), token)
                        .map(row -> new NamedRoamingSnapshot(row.names(), row.values()));
                }
            });
            prefs.writes().tick(0);
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                original.cancel();
            } finally {
                release.countDown();
            }
            committed(prefs, original);
            assertEquals(payload(9), raw(item(1)).rows().get(0));
            assertEquals(StorageResult.Outcome.MISSING, raw(item(2)).outcome());
        }
    }

    @Test
    void restoreAndFavouritePagesIncludeNewOverlayKeys() throws Exception {
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            prefs.writeRoaming(U, id("1.0.0"), payload(8));
            var restore = prefs.restoreRoaming(U, id("2.0.0"), FIELDS);
            assertEquals(payload(8), await(prefs, restore).rows().get(0));
            for (int i = 0; i < 70; i++)
                prefs.writeFavourite(U, ModelId.parse("owner/item" + String.format(Locale.ROOT, "%02d", i)),
                    i % 2 == 0);
            var page = await(prefs, prefs.pageFavourites(U, ""));
            assertEquals(64, page.rows().size());
            assertFalse(page.rows().get(1).selected());
            assertEquals(6,
                await(prefs, prefs.pageFavourites(U, page.rows().get(63).identity().toString())).rows().size());
        }
    }

    @Test
    void retiredQuerySkipsItsQueuedWorkAndPublishedSnapshotsSurviveClose() throws Exception {
        try (var work = new DatabaseWork(); var gate = new WorkerGate(work)) {
            var prefs = new PlayerPreferences(temp, work);
            var calls = new AtomicInteger();
            var retired = prefs.writes().query(null, view -> token -> {
                calls.incrementAndGet();
                return StorageResult.refused(StorageResult.Failure.ACCESS_IO);
            });
            prefs.writes().tick(0);
            retired.close();
            gate.close();
            work.awaitIdle();
            assertEquals(0, calls.get());
            assertTrue(retired.poll().closed());

            committed(prefs, prefs.writeRoaming(U, item(1), payload(3)));
            var query = prefs.readRoaming(U, item(1), FIELDS);
            var retained = found(prefs, query);
            assertTrue(query.poll().closed());
            committed(prefs, prefs.writeRoaming(U, item(1), payload(4)));
            assertEquals(payload(3), retained);
        }
    }

    @Test
    void crossThreadReplacementKeepsTheFirstDeadline() throws Exception {
        try (var work = new DatabaseWork()) {
            var prefs = new PlayerPreferences(temp, work);
            var admitted = new ArrayList<StorageWriteBuffer.Admission>();
            for (int i = 0; i < 4; i++) {
                int value = i;
                var producer = new Thread(() -> admitted.add(prefs.writes().offerRoaming(U, item(1), payload(value))));
                producer.start();
                producer.join();
                prefs.writes().tick(TimeUnit.MILLISECONDS.toNanos(i * 250L));
                work.awaitIdle();
                assertEquals(StorageResult.Outcome.MISSING, raw(item(1)).outcome());
            }
            assertEquals(Collections.nCopies(4, StorageWriteBuffer.Admission.QUEUED), admitted);
            prefs.writes().tick(TimeUnit.SECONDS.toNanos(1));
            work.awaitIdle();
            assertEquals(payload(3), raw(item(1)).rows().get(0));
        }
    }

    @Test
    void shutdownWaitsForActiveWorkAndSealsUnadmittedIngress() throws Exception {
        try (var work = new DatabaseWork(); var gate = new WorkerGate(work)) {
            var prefs = new PlayerPreferences(temp, work);
            var active = prefs.clearRoaming(U, item(1));
            prefs.writes().tick(0);
            var queued = prefs.writeRoaming(U, item(2), payload(2));
            var releaser = new Thread(() -> {
                while (queued.admission() != StorageWriteBuffer.Admission.CLOSED)
                    Thread.onSpinWait();
                gate.close();
            });
            releaser.start();
            var report = prefs.writes().closeAndDrain();
            releaser.join(10_000);
            assertFalse(releaser.isAlive());
            assertTrue(active.poll().committed());
            assertEquals(StorageResult.Failure.CLOSED, queued.poll().failure());
            assertEquals(2, report.size());
            assertEquals(report, prefs.writes().closeAndDrain());
        }
    }

    private static PublishedModelId item(int index) {
        return PublishedModelId.parse("owner/item" + index);
    }

    private void sql(String statement) throws Exception {
        try (var jdbc = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve(PREFERENCES));
            var query = jdbc.createStatement()) {
            query.execute(statement);
        }
    }

    private StorageResult<NamedRoamingSnapshot> raw(PublishedModelId identity) {
        try (var token = NativeCancellation.create(); var db = NativePlayerData.open(temp, token)) {
            return db.readRoaming(U, identity, token).map(row -> new NamedRoamingSnapshot(row.names(), row.values()));
        }
    }

    private void put(PublishedModelId identity, NamedRoamingSnapshot value) {
        try (var token = NativeCancellation.create(); var db = NativePlayerData.open(temp, token)) {
            assertTrue(db
                .writeRoaming(U, identity, NativePlayerData.RoamingWrite.REPLACE, value.names(), value.values(), token)
                .committed());
        }
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS))
                throw new IllegalStateException("Test gate timed out");
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(failure);
        }
    }

    private static final class WorkerGate implements AutoCloseable {
        private final CountDownLatch release = new CountDownLatch(1);

        WorkerGate(DatabaseWork work) throws Exception {
            var entered = new CountDownLatch(1);
            work.submitTask(token -> {
                entered.countDown();
                waitFor(release);
                return StorageResult.refused(StorageResult.Failure.CANCELLED);
            });
            assertTrue(entered.await(10, TimeUnit.SECONDS));
        }

        @Override
        public void close() {
            release.countDown();
        }
    }
}
