package com.elfmcys.ysm.model.catalog.source;

import com.elfmcys.ysm.expression.frontend.MolangFrontend.SourceFailure;
import com.elfmcys.ysm.expression.frontend.MolangFrontend.SourceLocation;
import com.elfmcys.ysm.format.parser.RawModelDiagnostic;
import com.elfmcys.ysm.model.storage.StorageFileChannel;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.SharedArrayBuffer;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.StandardOpenOption;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import com.elfmcys.ysm.natives.NativeArchive;
import com.elfmcys.ysm.format.legacy.LegacyContainerHeader;

/** Change hints, never a proof of source payload integrity. */
final class SourceReuseObservation {
    private SourceReuseObservation() {}

    static Optional<SharedArrayBuffer> capture(SourceObservation source) throws IOException {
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

    static SharedArrayBuffer retainDiagnostics(SharedArrayBuffer observation, List<RawModelDiagnostic> diagnostics)
        throws IOException {
        if (diagnostics.isEmpty()) {
            return observation;
        }
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.write(observation.array(), observation.arrayOffset(), observation.size());
            for (var diagnostic : diagnostics) {
                out.writeUTF(diagnostic.kind().name());
                var failure = diagnostic.sourceFailure();
                if (failure != null) {
                    writeString(out, failure.location().value());
                    out.writeInt(failure.segmentIndex());
                    out.writeInt(failure.sourceOffset());
                    writeString(out, failure.detail());
                } else if (diagnostic.physicsBone() != null) {
                    writeString(out, diagnostic.physicsBone());
                }
            }
        }
        return ArrayBuffer.move(bytes.toByteArray()).shareArray();
    }

    static Optional<List<RawModelDiagnostic>> match(SharedArrayBuffer stored, SharedArrayBuffer observation) {
        // The observation already encodes its own shape. A diagnostic suffix cannot make a different source match.
        int mismatch = stored.nio().mismatch(observation.nio());
        if (mismatch == -1) {
            return Optional.of(List.of());
        }
        if (mismatch != observation.size() || stored.size() <= mismatch) {
            return Optional.empty();
        }
        var diagnostics = new ArrayList<RawModelDiagnostic>();
        var suffix =
            new ByteArrayInputStream(stored.array(), stored.arrayOffset() + mismatch, stored.size() - mismatch);
        try (var in = new DataInputStream(suffix)) {
            while (suffix.available() > 0) {
                var kind = RawModelDiagnostic.Kind.valueOf(in.readUTF());
                if (kind == RawModelDiagnostic.Kind.MOLANG_SYNTAX_DEGRADED) {
                    var location = new SourceLocation(readString(in));
                    var segment = in.readInt();
                    var offset = in.readInt();
                    diagnostics.add(
                        RawModelDiagnostic.molangSyntax(new SourceFailure(location, segment, offset, readString(in))));
                } else if (kind == RawModelDiagnostic.Kind.PHYSICS_MODE2_UNANCHORED) {
                    diagnostics.add(RawModelDiagnostic.unanchoredMode2(readString(in)));
                } else {
                    diagnostics.add(new RawModelDiagnostic(kind));
                }
            }
        } catch (IOException | IllegalArgumentException invalidRecord) {
            return Optional.empty();
        }
        return Optional.of(diagnostics);
    }

    private static void writeString(DataOutputStream out, String text) throws IOException {
        var utf8 = text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(utf8.length);
        out.write(utf8);
    }

    private static String readString(DataInputStream in) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > in.available()) {
            throw new IOException("Invalid converted diagnostic string length");
        }
        return new String(in.readNBytes(size), StandardCharsets.UTF_8);
    }

    static Optional<SharedArrayBuffer> capture(SourceObservation source, NativeArchive archive) throws IOException {
        if (source.key().sourceKind() != ModelSourceKind.LEGACY_ARCHIVE
            && source.key().sourceKind() != ModelSourceKind.CURRENT_RAW_ARCHIVE
            && source.key().sourceKind() != ModelSourceKind.CURRENT_RAW_DIRECTORY)
            return Optional.empty();
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            // Recompile raw sources to apply the current angular admission and chain group expansion.
            out.writeInt(source.key().sourceKind() == ModelSourceKind.LEGACY_ARCHIVE ? 4 : 6);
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
                    var members = archive.members();
                    if (members.stream().anyMatch(member -> member.name() == null || member.crc().isEmpty()))
                        return Optional.empty();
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
        }
        return Optional.of(ArrayBuffer.move(bytes.toByteArray()).shareArray());
    }
}
