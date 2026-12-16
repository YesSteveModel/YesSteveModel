package com.elfmcys.ysm;

import static com.elfmcys.ysm.testutil.StorageFiles.PREFERENCES;

import com.elfmcys.ysm.model.storage.CacheDirectoryGuard;
import com.elfmcys.ysm.model.storage.ModelStorageInfra;
import com.elfmcys.ysm.model.storage.PreferenceTestDriver;
import com.elfmcys.ysm.natives.storage.StorageResult;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class CacheDirectoryGuardTest {
    @TempDir
    Path temp;

    private AssetPaths discover(Path root) {
        return AssetPaths.discover(temp.resolve("game"), temp.resolve("config"), temp.resolve("builtin"),
            Map.of("YSM_HOME", root.toString()), AssetDirectoryPlatform.Kind.WINDOWS, null);
    }

    @Test
    void cacheReadRejectsDirectoryTypeChangeAndProtectsOldFile() throws Exception {
        var guard = CacheDirectoryGuard.open(temp.resolve("cache"));
        var parent = Files.createDirectory(guard.root().resolve("objects"));
        var old = Files.writeString(parent.resolve("item"), "old-valid");
        var moved = guard.root().resolve("retired");
        Files.move(parent, moved);
        Files.writeString(parent, "replacement-file");
        assertCannotOpen(guard, old);
        assertEquals("old-valid", Files.readString(moved.resolve("item")));
        assertFalse(Files.exists(old));
    }

    @Test
    void guardRejectsReplacedRootAndEscapingTargets() throws Exception {
        var guard = CacheDirectoryGuard.open(temp.resolve("cache"));
        var outside = Files.writeString(temp.resolve("outside"), "foreign");
        assertCannotOpen(guard, outside);
        Files.move(guard.root(), temp.resolve("old-cache"));
        Files.writeString(guard.root(), "replacement-file");
        assertThrows(IOException.class, guard::verify);
    }

    @Test
    void guardRejectsDotSegmentsBeforeOpening() throws Exception {
        var guard = CacheDirectoryGuard.open(temp.resolve("cache"));
        var original = Files.writeString(guard.root().resolve("item"), "old-valid");
        var invalid = guard.root().resolve("missing/../item");
        assertCannotOpen(guard, invalid);
        assertFalse(Files.exists(guard.root().resolve("missing")));
        assertEquals("old-valid", Files.readString(original));
    }

    private static void assertCannotOpen(CacheDirectoryGuard guard, Path target) {
        assertThrows(IOException.class, () -> {
            try (var ignored = guard.openRead(target)) {
            }
        });
    }

    @Test
    void globalPreferenceDirectoryCannotAliasModelSources() throws Exception {
        requireWindows();
        var root = temp.resolve("global");
        var sources = Files.createDirectories(root.resolve("model"));
        var data = root.resolve("data");
        junction(data, sources);
        try {
            var paths = discover(root);
            assertFalse(paths.globalEnabled());
            assertTrue(paths.diagnostics().stream().anyMatch(diagnostic -> data.equals(diagnostic.path())));
        } finally {
            Files.delete(data);
        }
    }

    @Test
    void replacingTheProbedPreferenceDirectoryBeforeFirstUseCannotRedirectTheDatabase() throws Exception {
        requireWindows();
        var root = temp.resolve("global");
        var paths = discover(root);
        assertTrue(paths.globalEnabled(), paths.diagnostics().toString());
        var sources = paths.defaultModelsRoot();
        var data = paths.preferencesRoot();
        Files.move(data, root.resolve("old-data"));
        junction(data, sources);
        try (var storage = ModelStorageInfra.open(paths)) {
            var preferences = storage.preferences();
            var result = PreferenceTestDriver.await(preferences, preferences.readSelection(new UUID(0, 0)));
            assertEquals(StorageResult.Failure.ACCESS_IO, result.failure());
            assertFalse(Files.exists(sources.resolve(PREFERENCES)));
        } finally {
            Files.delete(data);
        }
    }

    @Test
    void legalRootJunctionPinsPhysicalTargetAndInternalJunctionCannotReachOriginal() throws Exception {
        requireWindows();
        var target = Files.createDirectories(temp.resolve("source-target"));
        var original = Files.writeString(target.resolve("model.zip"), "unique-original");
        var alias = temp.resolve("global-link");
        junction(alias, target);
        try {
            var hash = hash(original);
            var paths = discover(alias);
            assertTrue(paths.globalEnabled(), paths.diagnostics().toString());
            assertEquals(alias, paths.global().orElseThrow().dataRoot());
            assertEquals(target.resolve("cache").toRealPath(), paths.global().orElseThrow().cacheRoot());
            assertEquals(hash, hash(original));
            assertEquals(target.toRealPath(), alias.toRealPath());
            var guard = paths.global().orElseThrow().cacheGuard();
            var internal = guard.root().resolve("objects");
            junction(internal, target);
            try {
                assertCannotOpen(guard, internal.resolve("model.zip"));
                assertEquals(hash, hash(original));
            } finally {
                Files.delete(internal);
            }
            var inventory = inventory(target);
            assertEquals(java.util.List.of("cache/", "data/", "model.zip", "model/"), inventory);
            Files.delete(alias);
            var other = Files.createDirectories(temp.resolve("other-target"));
            junction(alias, other);
            assertEquals(target.resolve("cache").toRealPath(), guard.root());
            guard.verify();
            assertEquals(hash, hash(original));
        } finally {
            Files.deleteIfExists(alias);
        }
    }

    @Test
    void junctionAncestorIntoGameAndDanglingJunctionNeverCreateTargets() throws Exception {
        requireWindows();
        var game = Files.createDirectories(temp.resolve("game"));
        var original = Files.writeString(game.resolve("original.zip"), "game-original");
        var hash = hash(original);
        var ancestor = temp.resolve("outside-ancestor");
        junction(ancestor, game);
        try {
            assertFalse(discover(ancestor.resolve("absent/global")).globalEnabled());
            assertFalse(Files.exists(game.resolve("absent")));
            assertEquals(hash, hash(original));
            assertEquals(game.toRealPath(), ancestor.toRealPath());
        } finally {
            Files.delete(ancestor);
        }
        var target = Files.createDirectory(temp.resolve("missing-target"));
        var broken = temp.resolve("dangling");
        junction(broken, target);
        Files.delete(target);
        try {
            assertFalse(discover(broken).globalEnabled());
            assertFalse(Files.exists(target));
            assertTrue(Files.exists(broken, java.nio.file.LinkOption.NOFOLLOW_LINKS));
        } finally {
            Files.delete(broken);
        }
        try (var contents = Files.list(game)) {
            assertEquals(java.util.List.of("original.zip"), contents.map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test
    void symbolicLinksPreserveSourceAndRejectInternalCacheLinks() throws Exception {
        var source = Files.createDirectory(temp.resolve("source"));
        var original = Files.writeString(source.resolve("model.zip"), "symlink-original");
        var alias = temp.resolve("symlink");
        try {
            Files.createSymbolicLink(alias, source);
        } catch (IOException | UnsupportedOperationException denied) {
            assumeTrue(false, "Cannot create real symlinks: " + denied);
        }
        try {
            var before = hash(original);
            var paths = discover(alias);
            assertTrue(paths.globalEnabled(), paths.diagnostics().toString());
            assertEquals(source, Files.readSymbolicLink(alias));
            var guard = paths.global().orElseThrow().cacheGuard();
            var internal = guard.root().resolve("objects");
            Files.createSymbolicLink(internal, source);
            try {
                assertCannotOpen(guard, internal.resolve("model.zip"));
                assertEquals(before, hash(original));
            } finally {
                Files.delete(internal);
            }
            var inventory = inventory(source);
            assertEquals(java.util.List.of("cache/", "data/", "model.zip", "model/"), inventory);
            var missingTarget = temp.resolve("missing-link-target");
            var broken = temp.resolve("broken-link");
            Files.createSymbolicLink(broken, missingTarget);
            try {
                assertFalse(discover(broken).globalEnabled());
                assertFalse(Files.exists(missingTarget));
                assertEquals(missingTarget, Files.readSymbolicLink(broken));
            } finally {
                Files.delete(broken);
            }
            var game = Files.createDirectories(temp.resolve("game"));
            var gameLink = temp.resolve("game-symlink");
            Files.createSymbolicLink(gameLink, game);
            try {
                assertFalse(discover(gameLink.resolve("absent/global")).globalEnabled());
                assertFalse(Files.exists(game.resolve("absent")));
            } finally {
                Files.delete(gameLink);
            }
        } finally {
            Files.deleteIfExists(alias);
        }
    }

    @Test
    void realWindowsAclDenialDisablesGlobalWithoutChangingSource() throws Exception {
        requireWindows();
        var root = Files.createDirectory(temp.resolve("denied"));
        var original = Files.writeString(root.resolve("original.zip"), "acl-original");
        var hash = hash(original);
        var account = command("whoami.exe").strip();
        command("icacls.exe", root.toString(), "/deny", account + ":(OI)(CI)(WD,AD)");
        try {
            assertThrows(IOException.class, () -> Files.writeString(root.resolve("must-not-create"), "x"));
            var paths = discover(root);
            assertFalse(paths.globalEnabled());
            assertFalse(paths.diagnostics().isEmpty());
            assertEquals(hash, hash(original));
            assertFalse(Files.exists(root.resolve("model")));
            assertEquals(java.util.List.of("original.zip"), inventory(root));
        } finally {
            command("icacls.exe", root.toString(), "/remove:d", account, "/T");
        }
    }

    @Test
    void globalProbeRejectsRepointedLogicalRootBeforePublishingLayout() throws Exception {
        var data = Files.createDirectory(temp.resolve("data"));
        var original = Files.writeString(data.resolve("original.mxc"), "original model bytes");
        var redirected = Files.createDirectory(temp.resolve("redirected"));
        var foreign = Files.writeString(redirected.resolve("foreign.mxc"), "foreign model bytes");
        var logical = temp.resolve("configured");
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        if (windows) {
            junction(logical, data);
        } else {
            try {
                Files.createSymbolicLink(logical, data);
            } catch (IOException | UnsupportedOperationException denied) {
                assumeTrue(false, "Cannot create a symbolic link: " + denied);
            }
        }
        try {
            var paths = changeDirectoriesBeforeFinalProbeDelete(logical, () -> {
                Files.delete(logical);
                if (windows)
                    junction(logical, redirected);
                else
                    Files.createSymbolicLink(logical, redirected);
            });
            assertIdentityFailure(paths, logical);
            assertEquals(redirected.toRealPath(), logical.toRealPath());
            assertEquals("original model bytes", Files.readString(original));
            assertEquals("foreign model bytes", Files.readString(foreign));
            assertEquals(java.util.List.of("foreign.mxc"), inventory(redirected));
        } finally {
            Files.deleteIfExists(logical);
        }
    }

    @Test
    void globalProbeRejectsReplacedObservedIdentityBeforePublishingLayout() throws Exception {
        var data = Files.createDirectory(temp.resolve("data"));
        var models = Files.createDirectory(data.resolve("model"));
        var original = Files.writeString(models.resolve("original.mxc"), "original model bytes");
        var retired = data.resolve("retired-models");
        var originalKey = fileKey(models);
        assumeTrue(originalKey != null, "Provider does not supply file keys");
        var paths = changeDirectoriesBeforeFinalProbeDelete(data, () -> {
            Files.move(models, retired);
            Files.createDirectory(models);
            Files.writeString(models.resolve("foreign.mxc"), "foreign model bytes");
        });
        assertNotEquals(originalKey, fileKey(models));
        assertIdentityFailure(paths, models);
        assertEquals("original model bytes", Files.readString(retired.resolve(original.getFileName())));
        assertEquals("foreign model bytes", Files.readString(models.resolve("foreign.mxc")));
    }

    private static void assertIdentityFailure(AssetPaths paths, Path expectedPath) {
        assertFalse(paths.globalEnabled());
        assertTrue(
            paths.diagnostics().stream().anyMatch(
                diagnostic -> diagnostic.operation().equals("IDENTITY") && expectedPath.equals(diagnostic.path())),
            paths.diagnostics().toString());
    }

    private static Object fileKey(Path path) throws IOException {
        return Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS).fileKey();
    }

    @SuppressWarnings("removal")
    private AssetPaths changeDirectoriesBeforeFinalProbeDelete(Path logical, ProbeChange change) {
        var previous = System.getSecurityManager();
        var changed = new java.util.concurrent.atomic.AtomicBoolean();
        var trigger = new SecurityManager() {
            @Override
            public void checkPermission(java.security.Permission permission) {}

            @Override
            public void checkDelete(String file) {
                var name = Path.of(file).getFileName();
                if (name == null || !name.toString().startsWith(".ysm-probe-") || !name.toString().endsWith("-target")
                    || !changed.compareAndSet(false, true))
                    return;
                try {
                    change.run();
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
            }
        };
        final AssetPaths paths;
        try {
            System.setSecurityManager(trigger);
            paths = discover(logical);
        } finally {
            System.setSecurityManager(previous);
        }
        assertTrue(changed.get(), paths.diagnostics().toString());
        return paths;
    }

    @FunctionalInterface
    private interface ProbeChange {
        void run() throws Exception;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"READ", "DELETE", "LOCK"})
    @SuppressWarnings("removal")
    void probeFailuresDisableTheWholeLayoutAndPreserveExistingModel(String failure) throws Exception {
        var shared = temp.resolve("shared");
        var source = Files.writeString(Files.createDirectories(shared.resolve("model")).resolve("default.mxc"),
            "original model bytes");
        var expected = hash(source);
        var previous = System.getSecurityManager();
        var sourceWrites = new java.util.concurrent.atomic.AtomicInteger();
        var fault = new SecurityManager() {
            private boolean stagingOpened;

            @Override
            public void checkPermission(java.security.Permission permission) {}

            @Override
            public void checkWrite(String file) {
                if (file.equals(source.toString()))
                    sourceWrites.incrementAndGet();
                var name = Path.of(file).getFileName().toString();
                if (name.startsWith(".ysm-probe-") && name.endsWith("-staging"))
                    stagingOpened = true;
                if (failure.equals("LOCK") && name.startsWith(".sqlite-probe-"))
                    throw new SecurityException("Coordination directory unavailable");
            }

            @Override
            public void checkRead(String file) {
                if (failure.equals("READ") && stagingOpened && file.endsWith("-target")
                    && StackWalker.getInstance().walk(
                        frames -> frames.anyMatch(frame -> frame.getClassName().equals("java.nio.channels.FileChannel")
                            && frame.getMethodName().equals("open"))))
                    throw new SecurityException("Cannot reopen replaced probe");
            }

            @Override
            public void checkDelete(String file) {
                if (file.equals(source.toString()))
                    sourceWrites.incrementAndGet();
                if (failure.equals("DELETE") && Path.of(file).getFileName().toString().startsWith(".ysm-probe-"))
                    throw new SecurityException("Cannot remove probe");
            }
        };
        final AssetPaths paths;
        try {
            System.setSecurityManager(fault);
            paths = discover(shared);
        } finally {
            System.setSecurityManager(previous);
        }
        assertFalse(paths.globalEnabled());
        assertTrue(paths.diagnostics().stream().anyMatch(diagnostic -> failure.equals(diagnostic.operation())),
            paths.diagnostics().toString());
        assertEquals(0, sourceWrites.get());
        assertEquals(expected, hash(source));
    }

    private static void requireWindows() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows"));
    }

    private static void junction(Path alias, Path target) throws Exception {
        command("cmd.exe", "/c", "mklink", "/J", alias.toString(), target.toString());
        assertEquals(target.toRealPath(), alias.toRealPath());
    }

    private static String command(String... args) throws Exception {
        var process = new ProcessBuilder(args).redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes(), java.nio.charset.Charset.defaultCharset());
        assertTrue(process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(0, process.exitValue(), output);
        return output;
    }

    private static String hash(Path path) throws Exception {
        return java.util.HexFormat.of()
            .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }

    private static java.util.List<String> inventory(Path root) throws IOException {
        try (var paths = Files.walk(root)) {
            return paths.filter(p -> !p.equals(root))
                .map(p -> root.relativize(p).toString().replace('\\', '/') + (Files.isDirectory(p) ? "/" : "")).sorted()
                .toList();
        }
    }
}
