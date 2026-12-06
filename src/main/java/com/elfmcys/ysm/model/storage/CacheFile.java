package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.diagnostics.StorageTrace;
import com.elfmcys.ysm.diagnostics.StorageTrace.Event;
import com.elfmcys.ysm.util.DirectoryAccess.CreatedFile;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Path;

/** Borrowed file I/O; its cache operation owns creation, commit and close. */
public final class CacheFile implements SeekableByteChannel {
    private final FileChannel channel;
    private final CreatedFile created;
    private final StorageTrace.Origin trace;
    private boolean released;

    CacheFile(CreatedFile created, StorageTrace.Origin trace) {
        this.created = created;
        this.channel = created.channel();
        this.trace = trace;
    }

    private CacheFile(FileChannel channel) {
        this.created = null;
        this.channel = channel;
        this.trace = null;
    }

    public static CacheFile borrow(FileChannel channel) {
        return new CacheFile(channel);
    }

    Path path() {
        return created.path();
    }

    void publish() throws IOException {
        created.parent().publishStaging(created.name(), created.identity());
    }

    private FileChannel ownedChannel() throws IOException {
        if (released)
            throw new ClosedChannelException();
        return channel;
    }

    void release() throws IOException {
        if (released)
            return;
        released = true;
        try {
            channel.close();
            StorageTrace.report(trace, Event.FILE_CLOSE, "staging", created.name());
        } catch (IOException failure) {
            StorageTrace.report(trace, Event.FILE_CLOSE_FAILED, "staging", created.name());
            throw failure;
        }
    }

    void delete() throws IOException {
        created.parent().delete(created.name(), created.identity());
    }

    public InputStream inputStream() throws IOException {
        position(0);
        return Channels.newInputStream(this);
    }

    public OutputStream outputStream() throws IOException {
        position(0);
        truncate(0);
        return Channels.newOutputStream(this);
    }

    public byte[] readNBytes(int maximum) throws IOException {
        return inputStream().readNBytes(maximum);
    }

    public byte[] readAllBytes() throws IOException {
        return inputStream().readAllBytes();
    }

    public void writeBytes(byte[] bytes) throws IOException {
        var data = ByteBuffer.wrap(bytes);
        while (data.hasRemaining())
            write(data);
    }

    public void force() throws IOException {
        ownedChannel().force(true);
    }

    @Override
    public int read(ByteBuffer dst) throws IOException {
        return ownedChannel().read(dst);
    }

    @Override
    public int write(ByteBuffer src) throws IOException {
        return ownedChannel().write(src);
    }

    @Override
    public long position() throws IOException {
        return ownedChannel().position();
    }

    @Override
    public CacheFile position(long value) throws IOException {
        ownedChannel().position(value);
        return this;
    }

    @Override
    public long size() throws IOException {
        return ownedChannel().size();
    }

    @Override
    public CacheFile truncate(long value) throws IOException {
        ownedChannel().truncate(value);
        return this;
    }

    @Override
    public boolean isOpen() {
        return !released && channel.isOpen();
    }

    @Override
    public void close() { /* The operation retains the same object through validation and commit. */ }
}
