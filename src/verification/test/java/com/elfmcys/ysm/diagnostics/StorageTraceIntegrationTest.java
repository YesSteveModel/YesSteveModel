package com.elfmcys.ysm.diagnostics;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.format.schema.file.FileImageSource;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.PublishedModelId;
import com.elfmcys.ysm.model.storage.DatabaseWork;
import com.elfmcys.ysm.model.storage.StorageFileChannel;
import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.natives.storage.NativePlayerData;
import com.elfmcys.ysm.natives.storage.StorageDeliveryException.CommitState;
import com.elfmcys.ysm.natives.storage.StorageResult.Outcome;
import com.elfmcys.ysm.testutil.LogCapture;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "YSM_NATIVE_PATH", matches = ".+")
@ExtendWith(NativeLibraryExtension.class)
class StorageTraceIntegrationTest {
    @TempDir
    Path root;

    @Test
    void sharedWorkerRetainsRequestAndActualCommitOutcomes() throws Exception {
        var clock = new AtomicLong();
        var runtime = new TraceRuntime(YesSteveModel.LOGGER, clock::get, Map.of());
        var server = runtime.startServer(Map.of("YSM_TRACE_STORAGE", "0"));
        var client = runtime.client(Map.of());
        var key = NativePlayerData.PreferenceKey.roaming(new UUID(0, 1), PublishedModelId.INTRINSIC_DEFAULT);
        try (var capture = new LogCapture(YesSteveModel.LOGGER); var work = new DatabaseWork()) {
            var db = work.createResource(token -> NativePlayerData.open(root, token));
            final DatabaseWork.Job<NativePlayerData.Preference> write;
            try (var ignored = StorageTrace.use(server.context())) {
                write = work.submit(db,
                    (owner, token) -> owner.putPreference(key, ArrayBuffer.borrow(new byte[] {7}), 1, token));
            }
            final DatabaseWork.Job<NativePlayerData.Preference> silentRead;
            try (var ignored = StorageTrace.use(client.context())) {
                silentRead = work.submit(db, (owner, token) -> owner.readPreference(key, token));
            }
            assertEquals(CommitState.COMMITTED, write.result().toCompletableFuture().join().commitState());
            assertEquals(Outcome.FOUND, silentRead.result().toCompletableFuture().join().outcome());
            assertEquals(1, lines(capture, "origin=server ", "db_create", "database=player_data"));
            assertEquals(1, lines(capture, "origin=server ", "db_commit", "putPreference"));
            assertEquals(0, lines(capture, "origin=client"));

            var path = root.resolve("preferences-c2.sqlite");
            try (var independent = DriverManager.getConnection("jdbc:sqlite:" + path);
                var sql = independent.createStatement()) {
                sql.execute("CREATE TRIGGER reject_preference BEFORE UPDATE ON preferences "
                    + "BEGIN SELECT RAISE(ABORT, 'independent test failure'); END");
                server.set(TraceCategory.STORAGE, false);
                client.set(TraceCategory.STORAGE, true);
                try (var ignored = StorageTrace.use(client.context())) {
                    var updated = work
                        .submit(db,
                            (owner, token) -> owner.putPreference(key, ArrayBuffer.borrow(new byte[] {9}), 2, token))
                        .result().toCompletableFuture().join();
                    assertEquals(Outcome.FAILED, updated.outcome());
                    assertEquals(CommitState.ROLLED_BACK, updated.commitState());
                    assertEquals(1, lines(capture, "origin=client", "db_rollback", "putPreference"));
                    try (var cancelled = NativeCancellation.create();
                        var reopened = NativePlayerData.open(root, cancelled)) {
                        assertEquals(Outcome.FOUND, reopened.readPreference(key, cancelled).outcome());
                    }
                }
                try (var row = sql.executeQuery("SELECT value FROM preferences")) {
                    assertTrue(row.next());
                    assertArrayEquals(new byte[] {7}, row.getBytes(1));
                }
            }
            assertEquals(1, lines(capture, "origin=client", "db_open", "outcome=reopened"));
            assertEquals(1, lines(capture, "origin=client", "db_handle_close"));
            assertEquals(1, lines(capture, "db_create"));
            assertEquals(1, lines(capture, "db_commit"));
        } finally {
            runtime.stopServer(server);
        }
    }

    @Test
    void fileFailuresDoNotCreateClosingFactsAndAcceptedFilesKeepTheOriginalBatch() throws Exception {
        var clock = new AtomicLong();
        var runtime = new TraceRuntime(YesSteveModel.LOGGER, clock::get, Map.of("YSM_TRACE_STORAGE", "0"));
        var file = Files.writeString(root.resolve("present"), "content");
        var missing = root.resolve("missing");
        try (var capture = new LogCapture(YesSteveModel.LOGGER)) {
            try (var ignored = StorageTrace.use(runtime.startup.context())) {
                assertThrows(NoSuchFileException.class, () -> StorageFileChannel.open(missing));
            }
            try (var ignored = StorageTrace.batch(runtime.startup.context())) {
                for (int i = 0; i < 10; i++) {
                    try (var opened = StorageFileChannel.open(file)) {
                        assertEquals(7, opened.size());
                    }
                }
            }
            clock.set(TraceRuntime.WINDOW_NANOS);
            runtime.flushDue();
            assertEquals(1, lines(capture, "origin=startup", "file_open_failed", "missing"));
            assertEquals(0, lines(capture, "origin=startup", "file_close", "missing"));
            assertEquals(10, total(capture, "f-open"));
            assertEquals(10, total(capture, "f-close"));
        }
    }

    @Test
    void oneShotImageReadingAndContentValidationHaveSeparateOutcomes() throws Exception {
        var runtime = new TraceRuntime(YesSteveModel.LOGGER, () -> 0L, Map.of("YSM_TRACE_STORAGE", "1"));
        var file = Files.writeString(root.resolve("cover.png"), "content");
        var missing = root.resolve("missing.png");
        var hash = new Hash256(new byte[Hash256.SIZE]);
        try (var capture = new LogCapture(YesSteveModel.LOGGER);
            var ignored = StorageTrace.use(runtime.startup.context())) {
            var invalid = new FileImageSource(file, 7, hash, "png");
            assertTrue(assertThrows(IOException.class, invalid::open).getMessage().contains("content hash changed"));
            assertThrows(NoSuchFileException.class, new FileImageSource(missing, 7, hash, "png")::open);
            assertEquals(1, lines(capture, "origin=startup", " file_read operation=image", "cover.png"));
            assertEquals(1, lines(capture, "origin=startup", " file_read_failed operation=image", "missing.png"));
            assertEquals(0, lines(capture, "file_open"));
            assertEquals(0, lines(capture, "file_close"));
        }
    }

    private static long lines(LogCapture capture, String... parts) {
        return capture.events().stream().filter(event -> event.getLevel() == Level.INFO)
            .map(event -> event.getMessage().getFormattedMessage())
            .filter(message -> java.util.Arrays.stream(parts).allMatch(message::contains)).count();
    }

    private static long total(LogCapture capture, String key) {
        var token = Pattern.compile("(?<![a-z0-9_-])" + Pattern.quote(key) + "=([0-9]+)");
        return capture.events().stream().filter(event -> event.getLevel() == Level.INFO)
            .map(event -> event.getMessage().getFormattedMessage())
            .filter(message -> message.contains("origin=startup")).flatMap(message -> token.matcher(message).results())
            .mapToLong(match -> Long.parseLong(match.group(1))).sum();
    }
}
