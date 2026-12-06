package com.elfmcys.ysm.benchmark;

import com.elfmcys.ysm.model.storage.CacheDirectoryGuard;
import com.elfmcys.ysm.util.DirectoryAccess;
import com.elfmcys.ysm.util.DirectoryAccess.ObservedDirectory;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;

@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class CacheDirectoryAccessBenchmark {
    private static final Path CHUNK = Path.of("chunk");

    @Param({"1", "4", "8"})
    public int depth;

    private Path root;
    private Path target;
    private CacheDirectoryGuard guard;
    private ObservedDirectory observedParent;
    private final ByteBuffer byteBuffer = ByteBuffer.allocate(1);

    @Setup(Level.Trial)
    public void setup() throws IOException {
        root = Files.createTempDirectory("ysm-directory-benchmark-").toRealPath();
        var parent = root;
        for (int index = 0; index < depth; index++)
            parent = parent.resolve("level-" + index);
        Files.createDirectories(parent);
        target = Files.write(parent.resolve(CHUNK), new byte[] {42});
        guard = CacheDirectoryGuard.open(root);
        observedParent = DirectoryAccess.observe(root).directory(root.relativize(parent), false);
    }

    @Benchmark
    public int readFromFixedRoot() throws IOException {
        try (var channel = guard.openRead(target)) {
            return read(channel);
        }
    }

    @Benchmark
    public int readFromObservedParent() throws IOException {
        try (var channel = observedParent.openRead(CHUNK)) {
            return read(channel);
        }
    }

    private int read(FileChannel channel) throws IOException {
        byteBuffer.clear();
        return channel.read(byteBuffer);
    }

    @TearDown(Level.Trial)
    public void cleanup() throws IOException {
        try (var paths = Files.walk(root)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList())
                Files.delete(path);
        }
    }
}
