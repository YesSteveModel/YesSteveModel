package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.format.vfs.VirtualFileSystem;
import com.google.gson.Gson;
import com.google.gson.stream.JsonReader;
import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiConsumer;

/** Owns raw-model VFS reads, path normalization and canonical source hashing. */
final class RawModelSource {
    private final VirtualFileSystem vfs;
    private final ModelHashCanonicalizer canonicalizer = new ModelHashCanonicalizer();

    RawModelSource(VirtualFileSystem vfs) {
        this.vfs = Objects.requireNonNull(vfs, "vfs");
    }

    boolean hasFile(String path) {
        try {
            return vfs.hasFile(path);
        } catch (RuntimeException failure) {
            throw at("file", path, failure);
        }
    }

    byte[] aggregateHash() {
        return canonicalizer.aggregate();
    }

    Optional<NativeBuffer> readFile(String path, String type, boolean required) throws IOException {
        if (!StringUtils.isBlank(path)) {
            try {
                var borrowed = vfs.getFile(path);
                if (borrowed != null) {
                    canonicalizer.add(type, path, borrowed);
                    return Optional.of(borrowed);
                }
            } catch (RuntimeException failure) {
                throw at(type, path, failure);
            }
        }
        if (required) {
            throw new RawSourceFailure(path, "Missing " + type + " file: " + path, null);
        }
        return Optional.empty();
    }

    Optional<String> readText(String path, String type, boolean required) throws IOException {
        return readFile(path, type, required).map(RawModelSource::readUtf8);
    }

    <T> Optional<T> readJson(String path, String type, Gson gson, Class<T> typeClass, boolean required)
        throws IOException {
        return readFile(path, type, required).map(file -> {
            try (var reader =
                new JsonReader(new InputStreamReader(new ByteBufferInputStream(file.nio()), StandardCharsets.UTF_8))) {
                try {
                    return gson.fromJson(reader, typeClass);
                } catch (RuntimeException failure) {
                    // Tree adapters can lose their enclosing stream path when they throw.
                    var field = reader.getPath();
                    throw at(type, path, field.equals("$") ? "" : "#" + field, failure);
                }
            } catch (IOException error) {
                throw new UncheckedIOException("Cannot read " + type + " JSON " + path + ": " + error.getMessage(),
                    error);
            }
        });
    }

    // Nested keys describe a field within a member. Only the file reader can name the member itself.
    static RuntimeException atField(String field, RuntimeException failure) {
        if (failure instanceof java.util.concurrent.CancellationException)
            return failure;
        return new IllegalStateException(field + ": " + failure.getMessage(), failure);
    }

    // Preserve the failure categories used by source resolution and keep the original cause chain.
    static RuntimeException at(String role, String path, RuntimeException failure) {
        return at(role, path, "", failure);
    }

    private static RuntimeException at(String role, String path, String field, RuntimeException failure) {
        if (failure instanceof java.util.concurrent.CancellationException)
            return failure;
        var message = role + " " + path + field + ": "
            + Objects.requireNonNullElse(failure.getMessage(), failure.getClass().getSimpleName());
        var cause = new RawSourceFailure(path, message, failure);
        if (failure instanceof UncheckedIOException)
            return new UncheckedIOException(message, cause);
        if (failure instanceof com.google.gson.JsonSyntaxException)
            return new com.google.gson.JsonSyntaxException(message, cause);
        if (failure instanceof com.google.gson.JsonParseException)
            return new com.google.gson.JsonParseException(message, cause);
        if (failure instanceof SecurityException)
            return new SecurityException(message, cause);
        return new IllegalStateException(message, cause);
    }

    @FunctionalInterface
    interface FileConsumer {
        void accept(String name, String path, NativeBuffer data);
    }

    void collectFiles(String directory, String extension, String type, boolean recursive, FileConsumer consumer) {
        collectFileNames(directory, extension, recursive, (name, path) -> {
            try {
                var file = readFile(path, type, true).orElseThrow();
                try {
                    consumer.accept(name, path, file);
                } catch (RuntimeException failure) {
                    throw at(type, path, failure);
                }
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        });
    }

    void collectFileNames(String directory, String extension, boolean recursive, BiConsumer<String, String> consumer) {
        var root = normalizePath(directory);
        collectFilesImpl(root, root, extension.toLowerCase(Locale.ROOT), recursive, consumer);
    }

    static String readUtf8(NativeBuffer buffer) {
        return StandardCharsets.UTF_8.decode(buffer.nio()).toString();
    }

    private void collectFilesImpl(String root, String directory, String extension, boolean recursive,
        BiConsumer<String, String> consumer) {
        var files = sortedEntries(directory, false);
        for (var file : files) {
            if (!file.toLowerCase(Locale.ROOT).endsWith(extension)) {
                continue;
            }
            var fullPath = joinPath(directory, file);
            var relativePath = StringUtils.isBlank(root) ? fullPath : fullPath.substring(root.length() + 1);
            consumer.accept(removeExtension(relativePath), fullPath);
        }
        if (!recursive) {
            return;
        }
        var children = sortedEntries(directory, true);
        for (var child : children) {
            collectFilesImpl(root, joinPath(directory, child), extension, true, consumer);
        }
    }

    private java.util.List<String> sortedEntries(String directory, boolean directories) {
        var path = StringUtils.isBlank(directory) ? null : directory;
        try {
            var entries = directories ? vfs.listDirectories(path) : vfs.listFiles(path);
            var sorted = new java.util.ArrayList<>(java.util.Arrays.asList(entries));
            sorted.sort(String::compareTo);
            return sorted;
        } catch (RuntimeException failure) {
            throw at("directory", path == null ? "." : path, failure);
        }
    }

    private static String normalizePath(String path) {
        if (path == null) {
            return "";
        }
        var normalized = path.replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/") && normalized.length() > 1) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    private static String joinPath(String directory, String name) {
        return StringUtils.isBlank(directory) ? name : directory + "/" + name;
    }

    private static String removeExtension(String path) {
        var index = path.lastIndexOf('.');
        return index >= 0 ? path.substring(0, index) : path;
    }

    private static final class ByteBufferInputStream extends InputStream {
        private final ByteBuffer buffer;

        private ByteBufferInputStream(ByteBuffer buffer) {
            this.buffer = buffer.duplicate();
        }

        @Override
        public int read() {
            return buffer.hasRemaining() ? Byte.toUnsignedInt(buffer.get()) : -1;
        }

        @Override
        public int read(byte[] target, int offset, int length) {
            if (!buffer.hasRemaining()) {
                return -1;
            }
            var count = Math.min(length, buffer.remaining());
            buffer.get(target, offset, count);
            return count;
        }
    }
}
