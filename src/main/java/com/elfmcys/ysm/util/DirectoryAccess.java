package com.elfmcys.ysm.util;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * A directory label and its reusable observation.
 *
 * <p>
 * Execution: checked paths stay inside one synchronous filesystem operation. The caller keeps directory structure
 * stable during that operation.
 *
 * <p>
 * Seam: implements [directory observations](docs/architecture/model-management/storage/overview.md#固定区域与目录观察).
 */
public sealed interface DirectoryAccess {
    Path label();

    ObservedDirectory observation();

    static ObservedDirectory observe(Path path) throws IOException {
        return ObservedDirectory.observe(path);
    }

    /** Configured directory names may resolve through links; the resulting observation fixes the actual directory. */
    static ObservedDirectory ensureDirectory(Path path) throws IOException {
        return ObservedDirectory.ensureDirectory(path);
    }

    static CreatedFile createFile(Path directory, String name) throws IOException {
        return ObservedDirectory.createFileAtPath(directory, name);
    }

    /** Resolves the logical name again after probing and compares the selected directory's identity. */
    static void verifyLocation(Path logical, ObservedDirectory expected) throws IOException {
        ObservedDirectory.verifyLocation(logical, expected);
    }

    /** Resolves an existing prefix without treating dangling links as missing tails. */
    static Path prospectiveRealPath(Path path) throws IOException {
        return ObservedDirectory.prospectiveRealPath(path);
    }

    /** Ownership transfers with the channel and the observations needed for a later cleanup operation. */
    record CreatedFile(FileChannel channel, ObservedDirectory parent, String name,
        Object identity) implements AutoCloseable {
        public Path path() {
            return parent.label.resolve(name);
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }

    final class ObservedDirectory implements DirectoryAccess {
        private final Path label;
        private final List<Entry> entries;

        private ObservedDirectory(Path label, List<Entry> entries) {
            this.label = label;
            this.entries = entries;
        }

        @Override
        public Path label() {
            return label;
        }

        @Override
        public ObservedDirectory observation() {
            return this;
        }

        public void verify() throws IOException {
            check(this, null, false);
        }

        public ObservedDirectory directory(Path relative, boolean create) throws IOException {
            requireRelative(relative);
            return check(this, relative, create).observation();
        }

        public FileChannel openRead(Path relative) throws IOException {
            requireFilePath(relative);
            var parent = check(this, relative.getParent(), false);
            return FileChannel.open(parent.label.resolve(relative.getFileName().toString()), StandardOpenOption.READ,
                LinkOption.NOFOLLOW_LINKS);
        }

        public FileChannel openOwnedRead(String name, Object expected) throws IOException {
            requireSegment(name);
            var child = check(this, null, false).label.resolve(name);
            requireIdentity(child, expected);
            return FileChannel.open(child, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        }

        public CreatedFile createFile(String name) throws IOException {
            requireSegment(name);
            return createFile(check(this, null, false), name);
        }

        /** The staging directory is a direct child of the final name's parent. A name collision returns null. */
        public CreatedFile reserveStaging(Path relativeTarget, String stagingDirectory) throws IOException {
            requireFilePath(relativeTarget);
            requireSegment(stagingDirectory);
            var name = relativeTarget.getFileName().toString();
            var stagingParent = check(this, relativeTarget.resolveSibling(stagingDirectory), true);
            final CreatedFile created;
            try {
                created = createFile(stagingParent, name);
            } catch (FileAlreadyExistsException collision) {
                return null;
            }
            try {
                var target = stagingParent.label.getParent().resolve(name);
                if (!exists(target))
                    return created;
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    discard(created);
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
            discard(created);
            return null;
        }

        /** Publishes from a reserved direct child, whose observation also includes the final parent. */
        public void publishStaging(String name, Object expected) throws IOException {
            requireSegment(name);
            if (entries.size() < 2)
                throw new IllegalArgumentException("Staging observation requires a recorded parent");
            var staging = check(this, null, false);
            var from = staging.label.resolve(name);
            requireIdentity(from, expected);
            var target = staging.label.getParent().resolve(name);
            checkFileIfPresent(target);
            Files.move(from, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }

        public void replace(String source, Object sourceIdentity, String target, Object targetIdentity)
            throws IOException {
            requireSegment(source);
            requireSegment(target);
            var parent = check(this, null, false);
            var from = parent.label.resolve(source);
            var to = parent.label.resolve(target);
            requireIdentity(from, sourceIdentity);
            requireIdentity(to, targetIdentity);
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }

        /** The caller holds the indexed object's deletion authority throughout this operation. */
        public void deleteFileIfPresent(Path relative) throws IOException {
            requireFilePath(relative);
            try {
                var child = check(this, relative.getParent(), false).label.resolve(relative.getFileName().toString());
                fileIdentityAt(child);
                Files.delete(child);
            } catch (NoSuchFileException absent) {
                // The indexed instance already has no physical backing.
            }
        }

        public void delete(String name, Object expected) throws IOException {
            requireSegment(name);
            var child = check(this, null, false).label.resolve(name);
            requireIdentity(child, expected);
            Files.delete(child);
        }

        public List<String> names() throws IOException {
            var checked = check(this, null, false);
            try (var children = Files.list(checked.label)) {
                return children.map(child -> child.getFileName().toString()).toList();
            }
        }

        private static ObservedDirectory observe(Path path) throws IOException {
            var absolute = path.toAbsolutePath().normalize();
            var entry = directoryEntry(absolute);
            requireRealPath(absolute);
            return new ObservedDirectory(absolute, List.of(entry));
        }

        private static ObservedDirectory ensureDirectory(Path path) throws IOException {
            return ensureChecked(path).observation();
        }

        private static CreatedFile createFileAtPath(Path directory, String name) throws IOException {
            requireSegment(name);
            return createFile(ensureChecked(directory), name);
        }

        private static void verifyLocation(Path logical, ObservedDirectory expected) throws IOException {
            var current = resolvedRoot(logical.toRealPath());
            if (!current.label.equals(expected.label)
                || !current.entries.get(0).equals(expected.entries.get(expected.entries.size() - 1))) {
                throw new IOException("Directory changed during startup: " + logical);
            }
        }

        private static Path prospectiveRealPath(Path path) throws IOException {
            var existing = existingPrefix(path);
            var real = existing.directory.label;
            for (var name : existing.missing)
                real = real.resolve(name);
            return real;
        }

        private static CreatedFile createFile(CheckedDirectory parent, String name) throws IOException {
            var child = parent.label.resolve(name);
            var channel = FileChannel.open(child, StandardOpenOption.READ, StandardOpenOption.WRITE,
                StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS);
            try {
                return new CreatedFile(channel, parent.observation(), name, fileIdentityAt(child));
            } catch (IOException | RuntimeException | Error failure) {
                // A failed identity observation grants no deletion authority over the path.
                try {
                    channel.close();
                } catch (IOException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        private static void discard(CreatedFile created) throws IOException {
            created.close();
            created.parent.delete(created.name, created.identity);
        }

        private static CheckedDirectory check(ObservedDirectory directory, Path relative, boolean create)
            throws IOException {
            for (var entry : directory.entries) {
                if (!entry.equals(directoryEntry(entry.path)))
                    throw new IOException("Directory changed: " + entry.path);
            }
            return descend(directory.label, directory.entries, relative, create, false);
        }

        private static CheckedDirectory descend(Path current, List<Entry> entries, Path relative, boolean create,
            boolean resolved) throws IOException {
            if (relative != null && !relative.toString().isEmpty()) {
                entries = new ArrayList<>(entries);
                for (var part : relative) {
                    var child = current.resolve(part.toString());
                    Entry entry;
                    try {
                        entry = directoryEntry(child);
                    } catch (NoSuchFileException absent) {
                        if (!create)
                            throw absent;
                        // Check the existing prefix before creating anything through it.
                        if (!resolved)
                            requireRealPath(current);
                        try {
                            Files.createDirectory(child);
                        } catch (FileAlreadyExistsException raced) {
                            // Another producer may create the same directory before this one.
                        }
                        entry = directoryEntry(child);
                    }
                    entries.add(entry);
                    current = child;
                    resolved = false;
                }
            }
            if (!resolved)
                requireRealPath(current);
            return new CheckedDirectory(current, entries);
        }

        private static CheckedDirectory ensureChecked(Path path) throws IOException {
            var existing = existingPrefix(path);
            var directory = existing.directory;
            if (existing.missing.isEmpty())
                return directory;
            var relative = directory.label.getFileSystem().getPath("", existing.missing.toArray(String[]::new));
            requireRelative(relative);
            var created = descend(directory.label, directory.entries, relative, true, true);
            // Admission starts a new fixed root at the configured directory's actual location.
            return new CheckedDirectory(created.label, List.of(created.entries.get(created.entries.size() - 1)));
        }

        private static ExistingPrefix existingPrefix(Path path) throws IOException {
            var current = path.toAbsolutePath().normalize();
            var missing = new ArrayDeque<String>();
            while (true) {
                final Path real;
                try {
                    real = current.toRealPath();
                } catch (NoSuchFileException absent) {
                    if (current.getParent() == null || exists(current))
                        throw absent;
                    missing.addFirst(current.getFileName().toString());
                    current = current.getParent();
                    continue;
                }
                return new ExistingPrefix(resolvedRoot(real), missing);
            }
        }

        private static CheckedDirectory resolvedRoot(Path real) throws IOException {
            return new CheckedDirectory(real, List.of(directoryEntry(real)));
        }

        private static boolean exists(Path path) throws IOException {
            try {
                Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                return true;
            } catch (NoSuchFileException absent) {
                return false;
            }
        }

        private static Entry directoryEntry(Path path) throws IOException {
            var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isDirectory() || attrs.isOther() || attrs.isSymbolicLink())
                throw new IOException("Unexpected directory type: " + path);
            return new Entry(path, FileIdentity.observe(attrs));
        }

        private static Object fileIdentityAt(Path path) throws IOException {
            var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            checkRegularFile(path, attrs);
            return FileIdentity.observe(attrs);
        }

        private static void checkFileIfPresent(Path path) throws IOException {
            final BasicFileAttributes attrs;
            try {
                attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException absent) {
                return;
            }
            checkRegularFile(path, attrs);
        }

        private static void checkRegularFile(Path path, BasicFileAttributes attrs) throws IOException {
            if (!attrs.isRegularFile() || attrs.isOther() || attrs.isSymbolicLink())
                throw new IOException("Unexpected file type: " + path);
            // The default provider's NOFOLLOW attributes already distinguish ordinary files from links and reparse
            // points.
            if (path.getFileSystem() != FileSystems.getDefault())
                requireRealPath(path);
        }

        private static void requireIdentity(Path path, Object expected) throws IOException {
            if (!fileIdentityAt(path).equals(expected))
                throw new IOException("Filesystem entry changed: " + path);
        }

        private static void requireRealPath(Path path) throws IOException {
            if (!path.equals(path.toRealPath()))
                throw new IOException("Linked filesystem path: " + path);
        }

        private static void requireFilePath(Path path) throws IOException {
            if (path.toString().isEmpty())
                throw new IOException("Expected a relative file path");
            requireRelative(path);
        }

        private static void requireRelative(Path relative) throws IOException {
            if (relative.getRoot() != null)
                throw new IOException("Expected a relative filesystem path");
            if (!relative.toString().isEmpty()) {
                for (var part : relative)
                    requireSegment(part.toString());
            }
        }

        private static void requireSegment(String name) throws IOException {
            if (name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('/') >= 0
                || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0 || name.indexOf('\0') >= 0)
                throw new IOException("Invalid filesystem segment");
        }

        private record Entry(Path path, Object identity) {
        }

        private record ExistingPrefix(CheckedDirectory directory, ArrayDeque<String> missing) {
        }

        private record CheckedDirectory(Path label, List<Entry> entries) implements DirectoryAccess {
            @Override
            public ObservedDirectory observation() {
                return new ObservedDirectory(label, List.copyOf(entries));
            }
        }
    }
}
