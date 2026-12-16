package com.elfmcys.ysm.model.catalog.source;

import com.elfmcys.ysm.format.legacy.LegacyContainerHeader;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.storage.StorageFileChannel;
import com.elfmcys.ysm.natives.Blake3;
import com.elfmcys.ysm.natives.NativeArchive;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.Optional;

/** Change hints, never a proof of source payload integrity. */
final class SourceReuseObservation {
    private SourceReuseObservation() {}

    static Optional<Hash256> capture(SourceObservation source) throws IOException {
        if (standardArchive(source)) {
            try (var archive = NativeArchive.open(source.logicalPath().toString())) {
                return capture(source, archive);
            }
        }
        return capture(source, null);
    }

    static boolean standardArchive(SourceObservation source) {
        return source.key().sourceKind() == ModelSourceKind.CURRENT_RAW_ARCHIVE
            && !source.logicalPath().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".ysm");
    }

    static Optional<Hash256> capture(SourceObservation source, NativeArchive archive) throws IOException {
        if (source.key().sourceKind() != ModelSourceKind.LEGACY_ARCHIVE
            && source.key().sourceKind() != ModelSourceKind.CURRENT_RAW_ARCHIVE
            && source.key().sourceKind() != ModelSourceKind.CURRENT_RAW_DIRECTORY)
            return Optional.empty();
        var members = standardArchive(source) ? archive.members() : java.util.List.<NativeArchive.Member>of();
        if (members.stream().anyMatch(member -> member.name() == null || member.crc().isEmpty()))
            return Optional.empty();
        return Optional.of(new Hash256(Blake3.digest(out -> {
            // Raw observations predating chain inertia would bypass expansion and replay stale diagnostics.
            out.writeInt(source.key().sourceKind() == ModelSourceKind.LEGACY_ARCHIVE ? 11 : 12);
            out.writeUTF(source.logicalPath().toString());
            out.writeUTF(source.absolutePath().toString());
            out.writeUTF(source.key().sourceKind().name());
            if (source.key().sourceKind() == ModelSourceKind.LEGACY_ARCHIVE) {
                try (var channel =
                    StorageFileChannel.open(source.absolutePath(), "legacy-footer", StandardOpenOption.READ)) {
                    if (channel.size() < 8)
                        throw new IOException("Legacy container has no checksum footer");
                    var footer = ByteBuffer.allocate(8);
                    channel.position(channel.size() - 8);
                    while (footer.hasRemaining())
                        if (channel.read(footer) < 0)
                            throw new IOException("Legacy footer changed while reading");
                    out.write(footer.array());
                }
            } else if (source.key().sourceKind() == ModelSourceKind.CURRENT_RAW_ARCHIVE) {
                if (standardArchive(source)) {
                    out.writeInt(members.size());
                    for (var member : members.stream()
                        .sorted(java.util.Comparator.comparing(NativeArchive.Member::name)).toList()) {
                        var name = member.name().getBytes(StandardCharsets.UTF_8);
                        out.writeInt(name.length);
                        out.write(name);
                        out.writeLong(member.size());
                        out.writeInt((int)member.crc().orElseThrow());
                    }
                } else {
                    out.write(LegacyContainerHeader.rawDigest(source.absolutePath()));
                }
            } else {
                var stamp = (SourceStamp.RawDirectory)source.stamp();
                out.write(stamp.metadataDigest().bytes());
                out.writeInt(stamp.fileCount());
                out.writeLong(stamp.totalBytes());
            }
        })));
    }
}
