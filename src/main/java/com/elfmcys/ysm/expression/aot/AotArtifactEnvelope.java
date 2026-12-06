package com.elfmcys.ysm.expression.aot;

import com.elfmcys.ysm.model.storage.CacheFile;
import dev.semaweave.compilation.ArtifactCodecs;
import dev.semaweave.program.ReadOnlyBytes;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.security.MessageDigest;

/** Private AOT-only layout; its exact domain excludes the former combined animation files. */
final class AotArtifactEnvelope {
    private static final long MAGIC = 0x59534d414f540002L;
    static final int HEADER_BYTES = Long.BYTES * 2 + 32 * 2;

    private AotArtifactEnvelope() {}

    static void write(CacheFile file, ExpressionArtifactLookup lookup, ExpressionArtifactIdentity identity,
        ReadOnlyBytes artifact) throws IOException {
        var payload = artifact.asReadOnlyBuffer();
        var header =
            ByteBuffer.allocate(HEADER_BYTES).putLong(MAGIC).put(lookup.fingerprint().value().bytes().toByteArray())
                .put(identity.fingerprint().value().bytes().toByteArray()).putLong(payload.remaining());
        header.flip();
        file.position(0).truncate(0);
        while (header.hasRemaining())
            file.write(header);
        while (payload.hasRemaining())
            file.write(payload);
    }

    static ReadOnlyBytes read(SeekableByteChannel file, ExpressionArtifactLookup lookup,
        ExpressionArtifactIdentity identity) throws IOException {
        file.position(0);
        var header = ByteBuffer.allocate(HEADER_BYTES);
        readFully(file, header);
        header.flip();
        var lookupHash = new byte[32];
        var artifactIdentityHash = new byte[32];
        if (header.getLong() != MAGIC)
            throw new Corrupt("Unsupported expression artifact envelope");
        header.get(lookupHash).get(artifactIdentityHash);
        var length = header.getLong();
        if (!MessageDigest.isEqual(lookupHash, lookup.fingerprint().value().bytes().toByteArray())
            || !MessageDigest.isEqual(artifactIdentityHash, identity.fingerprint().value().bytes().toByteArray()))
            throw new Corrupt("Expression artifact envelope identity mismatch");
        if (length <= 0 || length > Integer.MAX_VALUE
            || length > ArtifactCodecs.v1().maximumEncodedBytes(lookup.expected())
            || file.size() != HEADER_BYTES + length)
            throw new Corrupt("Expression artifact exceeds its bounded envelope");
        var payload = ByteBuffer.allocate((int)length);
        readFully(file, payload);
        return ReadOnlyBytes.copyOf(payload.array());
    }

    private static void readFully(SeekableByteChannel channel, ByteBuffer target) throws IOException {
        while (target.hasRemaining()) {
            if (channel.read(target) < 0)
                throw new Corrupt("Truncated expression artifact envelope");
        }
    }

    static final class Corrupt extends IOException {
        Corrupt(String message) {
            super(message);
        }
    }
}
