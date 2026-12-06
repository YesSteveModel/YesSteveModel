package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace.Event;
import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.OpenOption;
import java.nio.file.Files;
import java.nio.file.Path;

/** Keeps an opener's diagnostic ownership and any cache registration through synchronous close. */
public final class StorageFileChannel extends FileChannel {
    private final FileChannel delegate;
    private final CacheRootCoordinator.Use use;
    private final StorageTrace.Origin trace;
    private final Path path;
    private final String operation;

    StorageFileChannel(FileChannel delegate, CacheRootCoordinator.Use use, StorageTrace.Origin trace, Path path) {
        this(delegate, use, trace, path, "cache");
    }

    private StorageFileChannel(FileChannel delegate, CacheRootCoordinator.Use use, StorageTrace.Origin trace, Path path,
        String operation) {
        this.delegate = delegate;
        this.use = use;
        this.trace = trace;
        this.path = path;
        this.operation = operation;
    }

    public static FileChannel open(Path path, OpenOption... options) throws IOException {
        return open(path, "file", options);
    }

    public static FileChannel open(Path path, String operation, OpenOption... options) throws IOException {
        var trace = StorageTrace.capture();
        final FileChannel delegate;
        try {
            delegate = FileChannel.open(path, options);
        } catch (IOException | RuntimeException failure) {
            StorageTrace.report(trace, Event.FILE_OPEN_FAILED, operation, path);
            throw failure;
        }
        if (trace == null)
            return delegate;
        StorageTrace.report(trace, Event.FILE_OPEN, operation, path);
        return new StorageFileChannel(delegate, null, trace, path, operation);
    }

    public static InputStream input(Path path) throws IOException {
        var trace = StorageTrace.capture();
        final InputStream input;
        try {
            input = Files.newInputStream(path);
        } catch (IOException | RuntimeException failure) {
            StorageTrace.report(trace, Event.FILE_OPEN_FAILED, "stream", path);
            throw failure;
        }
        if (trace == null)
            return input;
        trace.report(Event.FILE_OPEN, "stream", path);
        return new FilterInputStream(input) {
            private boolean closed;

            @Override
            public void close() throws IOException {
                if (closed)
                    return;
                closed = true;
                try {
                    super.close();
                } catch (IOException | RuntimeException failure) {
                    trace.report(Event.FILE_CLOSE_FAILED, "stream", path);
                    throw failure;
                }
                trace.report(Event.FILE_CLOSE, "stream", path);
            }
        };
    }

    public static BufferedReader reader(Path path) throws IOException {
        return new BufferedReader(new InputStreamReader(input(path), StandardCharsets.UTF_8.newDecoder()));
    }

    @Override
    protected void implCloseChannel() throws IOException {
        try {
            delegate.close();
            StorageTrace.report(trace, Event.FILE_CLOSE, operation, path);
        } catch (IOException failure) {
            StorageTrace.report(trace, Event.FILE_CLOSE_FAILED, operation, path);
            if (use != null)
                throw new com.elfmcys.ysm.format.schema.file.ChannelReadPhase.CloseFailure(failure);
            throw failure;
        } finally {
            if (use != null)
                use.close();
        }
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
        return delegate.read(dst);
    }

    @Override
    public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
        return delegate.read(dsts, offset, length);
    }

    @Override
    public int write(ByteBuffer src) throws IOException {
        return delegate.write(src);
    }

    @Override
    public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
        return delegate.write(srcs, offset, length);
    }

    @Override
    public long position() throws IOException {
        return delegate.position();
    }

    @Override
    public FileChannel position(long position) throws IOException {
        delegate.position(position);
        return this;
    }

    @Override
    public long size() throws IOException {
        return delegate.size();
    }

    @Override
    public FileChannel truncate(long size) throws IOException {
        delegate.truncate(size);
        return this;
    }

    @Override
    public void force(boolean metadata) throws IOException {
        delegate.force(metadata);
    }

    @Override
    public long transferTo(long position, long count, WritableByteChannel target) throws IOException {
        return delegate.transferTo(position, count, target);
    }

    @Override
    public long transferFrom(ReadableByteChannel src, long position, long count) throws IOException {
        return delegate.transferFrom(src, position, count);
    }

    @Override
    public int read(ByteBuffer dst, long position) throws IOException {
        return delegate.read(dst, position);
    }

    @Override
    public int write(ByteBuffer src, long position) throws IOException {
        return delegate.write(src, position);
    }

    @Override
    public MappedByteBuffer map(MapMode mode, long position, long size) throws IOException {
        if (use != null)
            throw new UnsupportedOperationException("Cache channels support synchronous reads only");
        return delegate.map(mode, position, size);
    }

    @Override
    public FileLock lock(long position, long size, boolean shared) throws IOException {
        return delegate.lock(position, size, shared);
    }

    @Override
    public FileLock tryLock(long position, long size, boolean shared) throws IOException {
        return delegate.tryLock(position, size, shared);
    }
}
