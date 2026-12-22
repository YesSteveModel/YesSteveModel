package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.natives.Blake3;
import com.elfmcys.ysm.natives.NativeShaderValidator;
import com.elfmcys.ysm.natives.NativeShaderValidator.Program;
import com.elfmcys.ysm.natives.NativeShaderValidator.Sources;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.*;
import com.google.common.hash.Hashing;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Objects;
import org.jetbrains.annotations.Nullable;

/**
 * Regional persistence for admitted programs. The renderer owns scheduling, cancellation and GL. A write accepted by
 * the storage worker retains the immutable stages and their original destination independently of the subscription.
 *
 * <p>
 * Seam: [shader sources](docs/architecture/model-management/storage/derived-artifacts.md#特效阶段源码).
 */
public final class ShaderSourceStore {
    static final String SHADER_SOURCE_CACHE_VERSION = "2." + NativeShaderValidator.TEMPLATE_VERSION + ".0-unstable";
    private static final String PURPOSE = "gl-program-source";
    private static final String CAPABILITY = "glsl410-core";
    private static final String ENGINE = "ysm.shader.templates." + NativeShaderValidator.TEMPLATE_VERSION;
    private static final String COMPILATION = "preprocess-v1:vertex+fragment:monolithic:";
    private static final Hash256 BUILTIN = digest("ysm.shader.builtin");
    private static final String BUILTIN_BINDING = "builtin";

    private final Source builtin;

    public ShaderSourceStore(CacheRegion local) {
        builtin = new Source(local, BUILTIN, BUILTIN_BINDING);
    }

    public Source builtin() {
        return builtin;
    }

    /** Capture at source admission. Never infer this from whichever model currently uses a shared GL object. */
    public record Source(CacheRegion region, Hash256 container, String binding) {
        public Source {
            Objects.requireNonNull(region);
            Objects.requireNonNull(container);
            Objects.requireNonNull(binding);
        }
    }

    public Entry entry(Source source, Program program) {
        if (source.container.equals(BUILTIN) && !source.equals(builtin))
            throw new IllegalArgumentException("Reserved shader container");
        var partition = new Partition(BakeKind.SHADER_PROGRAM, SHADER_SOURCE_CACHE_VERSION, source.container,
            source.binding, PURPOSE);
        var compilation = COMPILATION + program.variant.name();
        var exact = digest("ysm.shader.source", partition.kind().name(), partition.cacheVersion(),
            partition.container().toString(), partition.binding(), partition.purpose(), CAPABILITY, ENGINE, compilation,
            program.digest);
        var key = new BakeKey(partition, exact.toString(), SHADER_SOURCE_CACHE_VERSION, CAPABILITY, ENGINE, compilation,
            program.digest);
        return new Entry(source.region.cache(), key, program);
    }

    static boolean isBuiltin(Partition partition) {
        return partition.kind() == BakeKind.SHADER_PROGRAM && partition.container().equals(BUILTIN)
            && partition.binding().equals(BUILTIN_BINDING) && partition.purpose().equals(PURPOSE)
            && partition.cacheVersion().equals(SHADER_SOURCE_CACHE_VERSION);
    }

    private static Hash256 digest(String... fields) {
        var hasher = Hashing.sha256().newHasher();
        for (var field : fields) {
            var bytes = field.getBytes(StandardCharsets.UTF_8);
            hasher.putInt(bytes.length).putBytes(bytes);
        }
        return new Hash256(hasher.hash().asBytes());
    }

    public static final class Entry {
        private final AtomicSharedCache cache;
        private final BakeKey key;

        private final int vertexBytes;
        private final int fragmentBytes;
        private final int variant;

        private Entry(AtomicSharedCache cache, BakeKey key, Program program) {
            this.cache = cache;
            this.key = key;
            vertexBytes = program.vertexBytes;
            fragmentBytes = program.fragmentBytes;
            variant = program.variant.ordinal();
        }

        public BakeKey key() {
            return key;
        }

        @Override
        public boolean equals(Object value) {
            return value instanceof Entry other && cache == other.cache && key.equals(other.key);
        }

        @Override
        public int hashCode() {
            return 31 * cache.hashCode() + key.hashCode();
        }

        /** Blocking worker operation. A null result authorizes fallback to another region or assembly. */
        public @Nullable Sources read() {
            try {
                var location = cache.bakeIndex().find(key);
                if (location.isEmpty())
                    return null;
                try (var file = cache.openRead(cache.path(Pool.BAKE, location.get().fileId()))) {
                    return decode(file);
                }
            } catch (IOException | RuntimeException unavailable) {
                // Neither a bad read nor a stale observation grants permission to revoke a newer publication.
                return null;
            }
        }

        /** A null job declined the write. Only a successful job has published the stages. */
        public @Nullable DerivedStorageWork.Job write(Sources stages) {
            try {
                return cache.derivedWork().submit(gate -> {
                    try (var staged = cache.reserve(Pool.BAKE)) {
                        encode(staged.file(), stages);
                        staged.publish(file -> decode(file) != null, move -> gate.commit(() -> {
                            move.run();
                            cache.bakeIndex().publish(key, staged.location());
                        }));
                    }
                });
            } catch (RuntimeException unavailable) {
                return null;
            }
        }

        private static final int MAGIC = 0x59534753;
        private static final int ENVELOPE = 1;
        private static final int HEADER_SIZE = 4 * Integer.BYTES + Hash256.SIZE;

        private byte[] header() {
            return ByteBuffer.allocate(HEADER_SIZE).putInt(MAGIC).putInt(ENVELOPE).putInt(vertexBytes)
                .putInt(fragmentBytes).put(Hash256.parse(key.exact()).bytes()).array();
        }

        private void encode(CacheFile file, Sources stages) throws IOException {
            var header = header();
            file.writeBytes(header);
            file.writeBytes(stages.vertex());
            file.writeBytes(stages.fragment());
            file.writeBytes(checksum(header, stages));
        }

        private static byte[] checksum(byte[] header, Sources stages) {
            return Hashing.sha256().newHasher().putBytes(header).putBytes(stages.vertex()).putBytes(stages.fragment())
                .hash().asBytes();
        }

        private @Nullable Sources decode(SeekableByteChannel file) throws IOException {
            var header = new byte[HEADER_SIZE];
            if (file.size() != (long)HEADER_SIZE + vertexBytes + fragmentBytes + Hash256.SIZE || !fill(file, header)
                || !Arrays.equals(header, header()))
                return null;
            var stages = new Sources(new byte[vertexBytes], new byte[fragmentBytes]);
            var checksum = new byte[Hash256.SIZE];
            if (!fill(file, stages.vertex()) || !fill(file, stages.fragment()) || !fill(file, checksum)
                || file.size() != file.position() || !Arrays.equals(checksum, checksum(header, stages)))
                return null;
            // The envelope can be re-signed. Match the validator's independent LE64-framed program digest.
            byte[] digest = Blake3.digest(out -> {
                out.writeLong(Long.reverseBytes(NativeShaderValidator.TEMPLATE_VERSION));
                out.writeLong(Long.reverseBytes(variant));
                out.writeLong(Long.reverseBytes(vertexBytes));
                out.write(stages.vertex());
                out.writeLong(Long.reverseBytes(fragmentBytes));
                out.write(stages.fragment());
            });
            return Hash256.parse(key.frozen()).matches(digest, 0, digest.length) ? stages : null;
        }

        private static boolean fill(SeekableByteChannel file, byte[] bytes) throws IOException {
            var buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining())
                if (file.read(buffer) <= 0)
                    return false;
            return true;
        }
    }
}
