package com.elfmcys.ysm;

import com.elfmcys.ysm.model.storage.CacheDirectoryGuard;
import com.elfmcys.ysm.natives.NativeCancellation;
import com.elfmcys.ysm.natives.storage.StorageProbe;
import com.elfmcys.ysm.util.DirectoryAccess;
import com.elfmcys.ysm.util.DirectoryAccess.ObservedDirectory;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** All mutable startup state stays in this factory; consumers see only a completed layout. */
final class AssetDirectoryProbe {
    private AssetDirectoryProbe() {}

    private enum Operation {
        SELECT, LOCATION, CREATE, LIST, WRITE, READ, DELETE, ATOMIC_REPLACE, LOCK, IDENTITY
    }

    static AssetPaths discover(Path game, Path config, Path builtin, Map<String, String> environment,
        AssetDirectoryPlatform.Kind platform, AssetDirectoryPlatform.MacDirectories mac) {
        var diagnostics = new ArrayList<AssetPaths.Diagnostic>();
        var gameRoot = game.toAbsolutePath().normalize();
        var candidates = new ArrayList<Candidate>();
        try {
            if (environment.containsKey("YSM_HOME")) {
                var data = absolute(environment.get("YSM_HOME"), "YSM_HOME");
                candidates.add(new Candidate(data, data.resolve("cache")));
            } else {
                switch (platform) {
                    case WINDOWS -> {
                        var data = absolute(environment.get("LOCALAPPDATA"), "LOCALAPPDATA").resolve("ysm");
                        candidates.add(new Candidate(data, data.resolve("cache")));
                    }
                    case LINUX -> {
                        var data = absolute(environment.get("XDG_DATA_HOME"), "XDG_DATA_HOME").resolve("ysm");
                        var cache = absolute(environment.get("XDG_CACHE_HOME"), "XDG_CACHE_HOME").resolve("ysm/cache");
                        candidates.add(new Candidate(data, cache));
                    }
                    case ANDROID -> {
                        try {
                            var data = absolute(environment.get("HOME"), "HOME").resolve("ysm");
                            candidates.add(new Candidate(data, data.resolve("cache")));
                        } catch (IllegalArgumentException invalid) {
                            diagnostics.add(new AssetPaths.Diagnostic("SELECT", null, invalid.getMessage()));
                        }
                        var data = gameRoot.resolve("../../ysm").normalize();
                        if (data.getParent() != null && data.getParent().getFileName() != null
                            && data.getParent().getFileName().toString().equals(".minecraft")) {
                            candidates.add(new Candidate(data, data.resolve("cache")));
                        } else {
                            // Record this only if the first candidate does not succeed.
                            candidates.add(new Candidate(null, null));
                        }
                    }
                    case MACOS -> {
                        if (mac == null)
                            throw new IllegalArgumentException("macOS directory query unavailable");
                        var data = absolute(mac.applicationSupport(), "Application Support").resolve("ysm");
                        var cache = mac.caches() == null ? data.resolve("cache")
                            : absolute(mac.caches(), "Caches").resolve("ysm/cache");
                        candidates.add(new Candidate(data, cache));
                    }
                    case UNSUPPORTED -> throw new IllegalArgumentException("Unsupported directory platform");
                }
            }
        } catch (RuntimeException error) {
            diagnostics.add(new AssetPaths.Diagnostic("SELECT", null, error.getMessage()));
        }
        for (var candidate : candidates) {
            if (candidate.data == null) {
                diagnostics.add(new AssetPaths.Diagnostic("SELECT", null,
                    "Android second candidate is not directly below .minecraft"));
                continue;
            }
            try {
                var global = probe(candidate, gameRoot, diagnostics);
                return new AssetPaths(gameRoot, config, builtin, global, diagnostics);
            } catch (ProbeFailure error) {
                diagnostics
                    .add(new AssetPaths.Diagnostic(error.operation.name(), error.path, error.getCause().toString()));
            }
        }
        return new AssetPaths(gameRoot, config, builtin, null, diagnostics);
    }

    private static Path absolute(String value, String name) {
        if (value == null || value.isBlank())
            throw new IllegalArgumentException(name + " is empty or unset");
        return absolute(Path.of(value), name);
    }

    private static Path absolute(Path value, String name) {
        if (value == null || !value.isAbsolute())
            throw new IllegalArgumentException(name + " must be absolute");
        return value.normalize();
    }

    private static AssetPaths.GlobalDirectories probe(Candidate candidate, Path game,
        List<AssetPaths.Diagnostic> diagnostics) throws ProbeFailure {
        var models = AssetPaths.modelsRoot(candidate.data);
        var preferences = AssetPaths.globalPreferencesRoot(candidate.data);
        var roots = List.of(candidate.data, models, preferences, candidate.cache);
        var observedRoots = new LinkedHashMap<Path, ObservedDirectory>();
        for (var root : roots) {
            run(Operation.LOCATION, root, () -> {
                var realGame = DirectoryAccess.prospectiveRealPath(game);
                if (root.startsWith(game) || DirectoryAccess.prospectiveRealPath(root).startsWith(realGame)) {
                    throw new IOException("Global directory is inside the game directory: " + root);
                }
            });
        }
        run(Operation.LOCATION, preferences,
            () -> checkPreferencesLocation(DirectoryAccess.prospectiveRealPath(preferences),
                DirectoryAccess.prospectiveRealPath(candidate.data), DirectoryAccess.prospectiveRealPath(models)));
        for (var root : roots) {
            final ObservedDirectory observed;
            try {
                observed = DirectoryAccess.ensureDirectory(root);
            } catch (IOException | RuntimeException error) {
                throw new ProbeFailure(Operation.CREATE, root, error);
            }
            run(Operation.LOCATION, root, () -> {
                if (observed.label().startsWith(DirectoryAccess.prospectiveRealPath(game))) {
                    throw new IOException("Global directory moved inside the game directory: " + root);
                }
                if (root.equals(preferences))
                    checkPreferencesLocation(observed.label(), observedRoots.get(candidate.data).label(),
                        observedRoots.get(models).label());
            });
            observedRoots.put(root, observed);
            probeDirectory(root, observed, diagnostics);
        }
        var cache = observedRoots.get(candidate.cache);
        var guard = CacheDirectoryGuard.fromObservation(cache);
        probeSharedStorage(guard, cache, diagnostics);
        for (var observed : observedRoots.entrySet()) {
            run(Operation.IDENTITY, observed.getKey(),
                () -> DirectoryAccess.verifyLocation(observed.getKey(), observed.getValue()));
        }
        var preferencesGuard = CacheDirectoryGuard.fromObservation(observedRoots.get(preferences));
        return new AssetPaths.GlobalDirectories(candidate.data, guard.root(), guard, preferencesGuard);
    }

    private static void checkPreferencesLocation(Path preferences, Path global, Path models) throws IOException {
        if (preferences.equals(global) || preferences.startsWith(models))
            throw new IOException("Preference directory aliases the global root or model sources: " + preferences);
    }

    private static void probeDirectory(Path logical, ObservedDirectory directory,
        List<AssetPaths.Diagnostic> diagnostics) throws ProbeFailure {
        run(Operation.LIST, logical, directory::names);
        var file = new OwnedProbe(logical.resolve(".ysm-probe-" + UUID.randomUUID()));
        var bytes = UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8);
        ProbeFailure failure = null;
        try {
            create(directory, file, bytes);
        } catch (ProbeFailure error) {
            failure = error;
        } finally {
            failure = delete(directory, file, failure, diagnostics);
        }
        if (failure != null)
            throw failure;
    }

    private static void probeSharedStorage(CacheDirectoryGuard guard, ObservedDirectory directory,
        List<AssetPaths.Diagnostic> diagnostics) throws ProbeFailure {
        var prefix = ".ysm-probe-" + UUID.randomUUID();
        var target = new OwnedProbe(directory.label().resolve(prefix + "-target"));
        var staging = new OwnedProbe(directory.label().resolve(prefix + "-staging"));
        ProbeFailure failure = null;
        var oldBytes = new byte[] {1, 2, 3};
        var newBytes = new byte[] {4, 5, 6, 7};
        try {
            create(directory, target, oldBytes);
            create(directory, staging, newBytes);
            run(Operation.ATOMIC_REPLACE, target.path, () -> {
                directory.replace(staging.name(), staging.identity, target.name(), target.identity);
                target.identity = staging.identity;
                staging.identity = null;
            });
            run(Operation.READ, target.path, () -> {
                try (var channel = directory.openOwnedRead(target.name(), target.identity)) {
                    check(channel, newBytes);
                }
            });
            run(Operation.LOCK, guard.root(), () -> {
                try (var cancelled = NativeCancellation.create()) {
                    guard.verify();
                    StorageProbe.check(guard.root(), cancelled);
                }
            });
        } catch (ProbeFailure error) {
            failure = error;
        } finally {
            failure = delete(directory, target, failure, diagnostics);
            failure = delete(directory, staging, failure, diagnostics);
        }
        if (failure != null)
            throw failure;
    }

    private static void create(ObservedDirectory parent, OwnedProbe file, byte[] bytes) throws ProbeFailure {
        try (var created = parent.createFile(file.name())) {
            file.identity = created.identity();
            run(Operation.WRITE, file.path, () -> write(created.channel(), bytes));
            run(Operation.READ, file.path, () -> check(created.channel(), bytes));
        } catch (IOException | RuntimeException error) {
            throw new ProbeFailure(Operation.CREATE, file.path, error);
        }
    }

    private static ProbeFailure delete(ObservedDirectory parent, OwnedProbe file, ProbeFailure failure,
        List<AssetPaths.Diagnostic> diagnostics) {
        if (file.identity != null) {
            try {
                run(Operation.DELETE, file.path, () -> parent.delete(file.name(), file.identity));
            } catch (ProbeFailure cleanup) {
                diagnostics.add(new AssetPaths.Diagnostic("DELETE", file.path, cleanup.getCause().toString()));
                if (failure == null)
                    return cleanup;
            }
        }
        return failure;
    }

    private static void write(FileChannel channel, byte[] bytes) throws IOException {
        var buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining())
            channel.write(buffer);
        channel.force(true);
    }

    private static void check(FileChannel channel, byte[] expected) throws IOException {
        if (channel.size() != expected.length)
            throw new IOException("Probe size mismatch");
        channel.position(0);
        var buffer = ByteBuffer.allocate(expected.length);
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0)
                throw new IOException("Probe ended early");
        }
        if (!Arrays.equals(expected, buffer.array()))
            throw new IOException("Probe content mismatch");
    }

    private static void run(Operation operation, Path path, IoOperation action) throws ProbeFailure {
        try {
            action.run();
        } catch (IOException | RuntimeException error) {
            throw new ProbeFailure(operation, path, error);
        }
    }

    private record Candidate(Path data, Path cache) {
    }

    private static final class OwnedProbe {
        private final Path path;
        private Object identity;

        private OwnedProbe(Path path) {
            this.path = path;
        }

        private String name() {
            return path.getFileName().toString();
        }
    }

    @FunctionalInterface
    private interface IoOperation {
        void run() throws IOException;
    }

    private static final class ProbeFailure extends Exception {
        private final Operation operation;
        private final Path path;

        ProbeFailure(Operation operation, Path path, Throwable cause) {
            super(cause);
            this.operation = operation;
            this.path = path;
        }
    }
}
