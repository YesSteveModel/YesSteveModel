package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.natives.storage.CacheStorageTypes.Pool;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class AtomicSharedCacheTest {
    @TempDir
    Path temp;

    @Test
    void batchRejectsMismatchedOrRetiredFilesAndForcesBeforeClaimingTheGate() throws Exception {
        var flushes = new AtomicInteger();
        AtomicSharedCache.AtomicMove move = AtomicSharedCache.AtomicReplacement::run;
        AtomicSharedCache.CommitGate unexpected = replacement -> fail("Claimed a gate for an incomplete batch");
        try (var cache = new AtomicSharedCache(temp.resolve("cache"), move, file -> {
            if (flushes.incrementAndGet() == 2)
                throw new IOException("Flush failed");
            file.force();
        }); var other = new AtomicSharedCache(temp.resolve("other")); var first = cache.reserve(Pool.CHUNK);
            var second = cache.reserve(Pool.CHUNK); var metadata = cache.reserve(Pool.METADATA);
            var foreign = other.reserve(Pool.CHUNK)) {
            for (var invalid : List.of(first, metadata, foreign))
                assertThrows(IllegalArgumentException.class,
                    () -> cache.publishBatch(List.of(first, invalid), move, unexpected));
            assertEquals(0, flushes.get());
            first.file().writeBytes(new byte[] {1});
            second.file().writeBytes(new byte[] {2});
            var batch = List.of(first, second);
            assertThrows(IOException.class, () -> cache.publishBatch(batch, move, unexpected));
            assertEquals(2, flushes.get());
            assertTrue(Files.isRegularFile(first.path()));
            assertTrue(Files.isRegularFile(second.path()));
            second.close();
            assertThrows(IllegalStateException.class, () -> cache.publishBatch(batch, move, unexpected));
            assertEquals(2, flushes.get());
        }
    }

    @Test
    void relativeRootsAreResolvedBeforeContainmentChecks() throws Exception {
        var workingDirectory = Path.of("").toAbsolutePath();
        var root = workingDirectory.relativize(temp.resolve("cache"));
        var parent = Files.createDirectories(Pool.BAKE.path(root));
        var target = Files.writeString(parent.resolve("0000000000000001"), "cache payload");
        var outside = workingDirectory.relativize(Files.writeString(temp.resolve("outside.bin"), "foreign payload"));
        try (var cache = new AtomicSharedCache(root)) {
            try (var input = Channels.newInputStream(cache.openRead(target))) {
                assertEquals("cache payload", new String(input.readAllBytes(), StandardCharsets.UTF_8));
            }
            assertThrows(IOException.class, () -> {
                try (var ignored = cache.openRead(outside)) {
                }
            });
        }
    }

    @Test
    void replacedCommitDirectoryRejectsPublicationAndPreservesForeignObjects() throws Exception {
        try (var cache = new AtomicSharedCache(temp.resolve("cache")); var staging = cache.reserve(Pool.BAKE)) {
            var parent = cache.path(Pool.BAKE, staging.location().fileId()).getParent();
            org.junit.jupiter.api.Assumptions.assumeTrue(
                Files.readAttributes(parent, java.nio.file.attribute.BasicFileAttributes.class).fileKey() != null);
            staging.file().writeBytes("verified".getBytes());
            var retired = parent.resolveSibling("retired");
            var saved = cache.root().resolve("retired-staging-file");
            assertThrows(java.io.IOException.class, () -> staging.publish(file -> true, move -> {
                Files.move(staging.path(), saved);
                Files.move(parent, retired);
                Files.createDirectory(parent);
                Files.move(retired.resolve("s"), staging.path().getParent());
                Files.move(saved, staging.path());
                Files.writeString(parent.resolve("foreign"), "unchanged");
                move.run();
            }));
            assertThrows(java.io.IOException.class, staging::close);
            assertFalse(Files.exists(cache.path(Pool.BAKE, staging.location().fileId())));
            assertEquals("unchanged", Files.readString(parent.resolve("foreign")));
            assertEquals("verified", Files.readString(staging.path()));
        }
    }

    @Test
    void observableStagingReplacementCannotPublishUnvalidatedBytes() throws Exception {
        try (var cache = new AtomicSharedCache(temp.resolve("cache")); var staging = cache.reserve(Pool.BAKE)) {
            org.junit.jupiter.api.Assumptions.assumeTrue(Files
                .readAttributes(staging.path(), java.nio.file.attribute.BasicFileAttributes.class).fileKey() != null);
            staging.file().writeBytes("verified".getBytes());
            var retired = staging.path().resolveSibling("retired-staging");
            assertThrows(java.io.IOException.class,
                () -> staging.publish(file -> new String(file.readAllBytes()).equals("verified"), move -> {
                    Files.move(staging.path(), retired);
                    Files.writeString(staging.path(), "unvalidated");
                    move.run();
                }));
            assertThrows(java.io.IOException.class, staging::close);
            assertFalse(Files.exists(cache.path(Pool.BAKE, staging.location().fileId())));
            assertEquals("verified", Files.readString(retired));
            assertEquals("unvalidated", Files.readString(staging.path()));
        }
    }

    @Test
    void directoryRetargetBeforeCommitCannotWriteIntoSourceRoot() throws Exception {
        var source = Files.createDirectory(temp.resolve("source"));
        Files.writeString(source.resolve("original"), "original");
        try (var cache = new AtomicSharedCache(temp.resolve("cache")); var staging = cache.reserve(Pool.BAKE)) {
            var parent = staging.path().getParent();
            var retired = parent.resolveSibling("retired-staging");
            staging.file().writeBytes("verified".getBytes());
            assertThrows(java.io.IOException.class, () -> staging.publish(file -> true, move -> {
                Files.move(staging.path(), retired);
                Files.delete(parent);
                Files.createSymbolicLink(parent, source);
                move.run();
            }));
            assertTrue(Files.isSymbolicLink(parent));
            assertThrows(java.io.IOException.class, staging::close);
            assertEquals("verified", Files.readString(retired));
            assertEquals("original", Files.readString(source.resolve("original")));
            try (var names = Files.list(source)) {
                assertEquals(java.util.List.of("original"), names.map(path -> path.getFileName().toString()).toList());
            }
            Files.delete(parent);
        }
    }

    @Test
    void independentProducersReserveDifferentIntegerNames() throws Exception {
        try (var cache = new AtomicSharedCache(temp.resolve("cache")); var first = cache.reserve(Pool.BAKE);
            var second = cache.reserve(Pool.BAKE)) {
            assertNotEquals(first.location().fileId(), second.location().fileId());
            assertTrue(Files.exists(first.path()));
            assertTrue(Files.exists(second.path()));
            assertFalse(Files.exists(cache.root().resolve("locks")));
        }
    }
}
