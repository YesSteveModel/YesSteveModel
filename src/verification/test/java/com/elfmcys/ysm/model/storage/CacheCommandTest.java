package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.AssetPaths;
import com.elfmcys.ysm.AssetDirectoryPlatform;
import com.elfmcys.ysm.command.sub.CacheCommand;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class CacheCommandTest {
    @TempDir
    Path temp;

    @Test
    void feedbackRunsOnOriginalHostOnlyAfterCommitAndReportsDisabledGlobal() throws Exception {
        var paths = AssetPaths.localOnly(temp.resolve("game"), temp.resolve("config"), temp.resolve("builtin"));
        try (var storage = ModelStorageInfra.open(paths, CacheMaintenanceTest.clock(1_800_000_000L));
            var host = new CacheCommand.Feedback(storage)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            storage.local().cache().catalog().submit((db, token) -> {
                entered.countDown();
                CacheMaintenanceTest.await(release);
                return db.readMaintenance(token);
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var success = new ArrayList<Component>();
            var failures = new ArrayList<Component>();
            try {
                assertEquals(1, host.schedule(true, () -> true, success::add, failures::add));
                host.tick();
                assertTrue(success.isEmpty());
                assertTrue(failures.isEmpty());
            } finally {
                release.countDown();
            }
            storage.databaseWork().awaitIdle();
            assertTrue(success.isEmpty());
            assertEquals(1, CacheMaintenanceTest.state(storage.local().cache()).resetRevision());
            host.tick();
            host.tick();
            assertTrue(failures.isEmpty());
            assertEquals(List.of("commands.ysm.cache.scheduled", "commands.ysm.cache.global_disabled"), keys(success));
            assertTrue(CacheMaintenanceTest.state(storage.local().cache()).lastSuccessUtc().isEmpty());
        }
    }

    @Test
    void reportsEachRootsActualCommitOnce() throws Exception {
        var paths = AssetPaths.discover(temp.resolve("game"), temp.resolve("config"), temp.resolve("builtin"),
            Map.of("YSM_HOME", temp.resolve("home").toString()), AssetDirectoryPlatform.Kind.WINDOWS, null);
        assertTrue(paths.globalEnabled(), paths.diagnostics().toString());
        try (var storage = ModelStorageInfra.open(paths); var host = new CacheCommand.Feedback(storage)) {
            storage.local().consumers().seal();
            var success = new ArrayList<Component>();
            var failures = new ArrayList<Component>();
            assertEquals(1, host.schedule(true, () -> true, success::add, failures::add));
            var persisted = CacheMaintenanceTest.state(storage.remote().cache());
            assertEquals(1, persisted.resetRevision());
            assertTrue(persisted.pendingAll());
            host.tick();
            host.tick();
            assertEquals(List.of("commands.ysm.cache.scheduled_all"), keys(success));
            assertEquals(List.of("commands.ysm.cache.failure"), keys(failures));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void abandoningFeedbackDoesNotCancelTheStorageJob(boolean closeService) throws Exception {
        var paths = AssetPaths.localOnly(temp.resolve("game"), temp.resolve("config"), temp.resolve("builtin"));
        try (var storage = ModelStorageInfra.open(paths); var host = new CacheCommand.Feedback(storage)) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            storage.local().cache().catalog().submit((db, token) -> {
                entered.countDown();
                CacheMaintenanceTest.await(release);
                return db.readMaintenance(token);
            });
            var current = new AtomicBoolean(true);
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                host.schedule(false, current::get, message -> fail("Stale success feedback"),
                    message -> fail("Stale failure feedback"));
                if (closeService)
                    host.close();
                else {
                    current.set(false);
                    host.tick();
                    current.set(true);
                }
            } finally {
                release.countDown();
            }
            assertEquals(1, CacheMaintenanceTest.state(storage.local().cache()).resetRevision());
            host.tick();
        }
    }

    private static List<String> keys(List<Component> messages) {
        return messages.stream().map(message -> ((TranslatableContents)message.getContents()).getKey()).toList();
    }
}
