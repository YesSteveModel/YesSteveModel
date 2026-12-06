package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace.Event;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.jetbrains.annotations.Nullable;

/** Owns a scoped read through providers that need only implement {@link SeekableByteChannel}. */
public final class StorageByteChannel implements AutoCloseable {
    private final SeekableByteChannel delegate;
    private final StorageTrace.Origin trace;
    private final Path path;

    private StorageByteChannel(SeekableByteChannel delegate, @Nullable StorageTrace.Origin trace, Path path) {
        this.delegate = delegate;
        this.trace = trace;
        this.path = path;
    }

    public static StorageByteChannel openRead(Path path, @Nullable StorageTrace.Origin trace) throws IOException {
        final SeekableByteChannel channel;
        try {
            channel = Files.newByteChannel(path, StandardOpenOption.READ);
        } catch (IOException | RuntimeException failure) {
            StorageTrace.report(trace, Event.FILE_OPEN_FAILED, "file", path);
            throw failure;
        }
        StorageTrace.report(trace, Event.FILE_OPEN, "file", path);
        return new StorageByteChannel(channel, trace, path);
    }

    public int read(ByteBuffer target) throws IOException {
        return delegate.read(target);
    }

    public void position(long position) throws IOException {
        delegate.position(position);
    }

    @Override
    public void close() throws IOException {
        try {
            delegate.close();
        } catch (IOException | RuntimeException failure) {
            StorageTrace.report(trace, Event.FILE_CLOSE_FAILED, "file", path);
            throw failure;
        }
        StorageTrace.report(trace, Event.FILE_CLOSE, "file", path);
    }
}
