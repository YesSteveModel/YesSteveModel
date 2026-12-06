package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.util.DirectoryAccess;
import com.elfmcys.ysm.util.DirectoryAccess.CreatedFile;
import com.elfmcys.ysm.util.DirectoryAccess.ObservedDirectory;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;

/**
 * Pins the actual CACHE root and keeps immutable directory observations for later file operations.
 *
 * <p>
 * Seam: [directory observations](docs/architecture/model-management/storage/overview.md#固定区域与目录观察).
 */
public final class CacheDirectoryGuard {
    private final ObservedDirectory rootObservation;

    private CacheDirectoryGuard(ObservedDirectory rootObservation) {
        this.rootObservation = rootObservation;
    }

    public static CacheDirectoryGuard open(Path configuredRoot) throws IOException {
        return fromObservation(DirectoryAccess.ensureDirectory(configuredRoot));
    }

    public static CacheDirectoryGuard fromObservation(ObservedDirectory rootObservation) {
        return new CacheDirectoryGuard(rootObservation);
    }

    public Path root() {
        return rootObservation.label();
    }

    public void verify() throws IOException {
        rootObservation.verify();
    }

    public FileChannel openRead(Path target) throws IOException {
        return rootObservation.openRead(relativeTarget(target));
    }

    Path ensureLayout() throws IOException {
        return rootObservation.directory(root().getFileSystem().getPath("f"), true).label();
    }

    CreatedFile reserve(Path target) throws IOException {
        return rootObservation.reserveStaging(relativeTarget(target), "s");
    }

    void deleteFileIfPresent(Path target) throws IOException {
        rootObservation.deleteFileIfPresent(relativeTarget(target));
    }

    private Path relativeTarget(Path target) throws IOException {
        var absolute = target.toAbsolutePath();
        var root = root();
        if (!absolute.startsWith(root) || absolute.equals(root))
            throw new IOException("Cache target escapes fixed root: " + target);
        return absolute.subpath(root.getNameCount(), absolute.getNameCount());
    }
}
