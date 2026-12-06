package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.util.DirectoryAccess;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class DirectoryAccessTest {
    @TempDir
    Path temp;

    @Test
    void successiveOperationsRecheckTheObservedAncestors() throws Exception {
        var root = Files.createDirectory(temp.resolve("cache")).toRealPath();
        var source = Files.createDirectories(temp.resolve("source/child/leaf"));
        Files.writeString(source.resolve("original"), "source-bytes");
        var branch = Files.createDirectories(root.resolve("branch/child/leaf"));
        var snapshot = DirectoryAccess.observe(root).directory(Path.of("branch/child/leaf"), false);
        snapshot.verify();
        assertEquals(branch, snapshot.label());
        Files.move(root.resolve("branch"), root.resolve("retired"));
        link(root.resolve("branch"), source.getParent().getParent(), false);
        try {
            assertThrows(IOException.class, snapshot::verify);
            assertEquals("source-bytes", Files.readString(source.resolve("original")));
        } finally {
            Files.delete(root.resolve("branch"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void bulkDescentRejectsLinksBeforeCreatingMissingTails(boolean junction) throws Exception {
        var root = Files.createDirectory(temp.resolve("cache")).toRealPath();
        var source = Files.createDirectories(temp.resolve("source/existing"));
        link(root.resolve("linked"), source.getParent(), junction);
        try {
            var directory = DirectoryAccess.observe(root);
            assertThrows(IOException.class, () -> directory.directory(Path.of("linked/existing/missing/tail"), true));
            assertFalse(Files.exists(source.resolve("missing")));
        } finally {
            Files.delete(root.resolve("linked"));
        }
    }

    @Test
    void bulkDescentValidatesAllSegmentsBeforeCreatingDirectories() throws Exception {
        var root = Files.createDirectory(temp.resolve("cache")).toRealPath();
        var directory = DirectoryAccess.observe(root);
        assertThrows(IOException.class, () -> directory.directory(Path.of("created/../outside"), true));
        assertThrows(IOException.class, () -> directory.directory(temp.resolve("outside"), true));
        assertFalse(Files.exists(root.resolve("created")));
        var created = directory.directory(Path.of("a/b/c"), true);
        assertEquals(root.resolve("a/b/c"), created.label());
        assertTrue(Files.isDirectory(created.label()));
        directory.directory(Path.of("a/b/c"), false).verify();
    }

    @Test
    void snapshotRejectsAReplacedAncestorEvenWhenTheLeafIdentitySurvives() throws Exception {
        var root = Files.createDirectory(temp.resolve("cache")).toRealPath();
        var branch = Files.createDirectories(root.resolve("branch/leaf"));
        var original = Files.writeString(branch.resolve("model"), "original");
        var ancestorKey = fileKey(branch.getParent());
        var leafKey = fileKey(branch);
        var modelKey = fileKey(original);
        assumeTrue(ancestorKey != null && leafKey != null && modelKey != null, "Provider does not supply file keys");
        var snapshot = DirectoryAccess.observe(root).directory(Path.of("branch/leaf"), false);
        try (var input = java.nio.channels.Channels.newInputStream(snapshot.openRead(Path.of("model")))) {
            assertEquals("original", new String(input.readAllBytes(), StandardCharsets.UTF_8));
        }
        Files.move(branch.getParent(), root.resolve("retired"));
        Files.createDirectory(branch.getParent());
        Files.move(root.resolve("retired/leaf"), branch);
        assertNotEquals(ancestorKey, fileKey(branch.getParent()));
        assertEquals(leafKey, fileKey(branch));
        assertEquals(modelKey, fileKey(original));
        assertThrows(IOException.class, () -> {
            try (var ignored = snapshot.openRead(Path.of("model"))) {
            }
        });
    }

    @Test
    void directoryAndLeafLinksAreRejected() throws Exception {
        var root = Files.createDirectory(temp.resolve("cache")).toRealPath();
        var source = Files.createDirectory(temp.resolve("source"));
        var original = Files.writeString(source.resolve("original"), "source-bytes");
        Files.writeString(root.resolve("regular"), "regular-bytes");
        var directory = DirectoryAccess.observe(root);
        assertThrows(IOException.class, () -> DirectoryAccess.observe(root.resolve("regular")));
        assertThrows(IOException.class, () -> directory.directory(Path.of("regular"), false));
        link(root.resolve("directory-link"), source, false);
        try {
            link(root.resolve("file-link"), original, false);
            assertThrows(IOException.class, () -> DirectoryAccess.observe(root.resolve("directory-link")));
            assertThrows(IOException.class, () -> directory.directory(Path.of("directory-link"), false));
            assertThrows(IOException.class, () -> {
                try (var ignored = directory.openRead(Path.of("file-link"))) {
                }
            });
        } finally {
            Files.deleteIfExists(root.resolve("file-link"));
            Files.delete(root.resolve("directory-link"));
        }
        assertEquals("source-bytes", Files.readString(original));
        try (var files = Files.list(source)) {
            assertEquals(List.of("original"), files.map(path -> path.getFileName().toString()).toList());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void observedDirectoryReplacementRejectsCreateMoveAndCleanup(boolean junction) throws Exception {
        var root = Files.createDirectory(temp.resolve("cache")).toRealPath();
        var held = DirectoryAccess.observe(root);
        var staging = held.createFile("staging");
        try (var file = staging.channel()) {
            file.write(ByteBuffer.wrap("new-valid".getBytes(StandardCharsets.UTF_8)));
        }
        var target = held.createFile("target");
        try (var file = target.channel()) {
            file.write(ByteBuffer.wrap("old-valid".getBytes(StandardCharsets.UTF_8)));
        }
        var retired = Files.move(root, root.resolveSibling("retired"));
        link(root, retired, junction);
        try {
            assertThrows(IOException.class, held::verify);
            assertThrows(IOException.class, () -> held.createFile("new"));
            assertThrows(IOException.class,
                () -> held.replace("staging", staging.identity(), "target", target.identity()));
            assertThrows(IOException.class, () -> held.delete("staging", staging.identity()));
            assertEquals("new-valid", Files.readString(retired.resolve("staging")));
            assertEquals("old-valid", Files.readString(retired.resolve("target")));
            assertFalse(Files.exists(retired.resolve("new")));
        } finally {
            Files.delete(root);
        }
    }

    @Test
    void borrowedFileCloseCannotEndTheOwnersValidationAndCommit() throws Exception {
        var root = temp.resolve("cache");
        var cache = com.elfmcys.ysm.testutil.DerivedStorageTestScope.track(new AtomicSharedCache(root));
        var target = TestCacheFiles.write(cache, file -> new String(file.readAllBytes()).equals("complete"), file -> {
            try (file; var stream = file.outputStream()) {
                stream.write("complete".getBytes());
            }
        }, AtomicSharedCache.AtomicReplacement::run);
        assertEquals("complete", Files.readString(target));
    }

    @Test
    void cleanupCannotDeleteAReplacementWithTheSameName() throws Exception {
        var root = Files.createDirectory(temp.resolve("cache")).toRealPath();
        var directory = DirectoryAccess.observe(root);
        var owned = directory.createFile("owned");
        owned.channel().close();
        var originalKey = fileKey(root.resolve("owned"));
        assumeTrue(originalKey != null, "Provider does not supply file keys");
        Files.move(root.resolve("owned"), root.resolve("retired"));
        Files.writeString(root.resolve("owned"), "replacement");
        assertNotEquals(originalKey, fileKey(root.resolve("owned")));
        assertThrows(IOException.class, () -> directory.delete("owned", owned.identity()));
        assertEquals("replacement", Files.readString(root.resolve("owned")));
    }

    @Test
    void cleanupRejectsAReplacementLinkWithoutTouchingItsTarget() throws Exception {
        var root = Files.createDirectory(temp.resolve("cache")).toRealPath();
        var source = Files.writeString(temp.resolve("source"), "original");
        var directory = DirectoryAccess.observe(root);
        var owned = directory.createFile("owned");
        owned.channel().close();
        Files.delete(root.resolve("owned"));
        link(root.resolve("owned"), source, false);
        try {
            assertThrows(IOException.class, () -> directory.delete("owned", owned.identity()));
            assertEquals("original", Files.readString(source));
        } finally {
            Files.delete(root.resolve("owned"));
        }
    }

    private static Object fileKey(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
    }

    private static void link(Path link, Path target, boolean junction) throws Exception {
        if (!junction) {
            try {
                Files.createSymbolicLink(link, target);
            } catch (IOException | UnsupportedOperationException denied) {
                assumeTrue(false, "Cannot create a symbolic link: " + denied);
            }
            return;
        }
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
        var process = new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
            .redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), output);
    }
}
