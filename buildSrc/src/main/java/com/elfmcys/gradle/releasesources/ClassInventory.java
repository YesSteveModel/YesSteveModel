package com.elfmcys.gradle.releasesources;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Published class identities, with the actual production file supplying each class.
 *
 * <p>
 * Invariant: each published class entry has one origin. The original binary name is the name in the production archive.
 * An empty source file indicates absent debug information and leaves source ownership to the compiler-bound
 * declarations.
 */
public final class ClassInventory {
    private static final String HEADER =
        "origin\toriginalBinaryName\tpublishedBinaryName\tproductionArchive\tproductionEntry\tpublishedEntry\tsourceFile";

    private ClassInventory() {}

    public enum Origin {
        PRIMARY, BOOTSTRAP, SOURCED_DEPENDENCY, BUNDLED_DEPENDENCY, PRIVATE_DEPENDENCY;

        public boolean isHost() {
            return this == PRIMARY || this == BOOTSTRAP;
        }
    }

    public record ClassEntry(Origin origin, String originalBinaryName, String publishedBinaryName,
        Path productionArchive, String productionEntry, String publishedEntry, String sourceFile) {
    }

    public static List<ClassEntry> read(Path file) throws IOException {
        try (var reader = Files.newBufferedReader(file)) {
            if (!HEADER.equals(reader.readLine())) {
                throw new IOException("Unrecognized release class inventory: " + file);
            }
            List<ClassEntry> entries = new ArrayList<>();
            for (String line; (line = reader.readLine()) != null;) {
                String[] fields = line.split("\t", -1);
                entries.add(new ClassEntry(Origin.valueOf(fields[0]), fields[1], fields[2], Path.of(fields[3]),
                    fields[4], fields[5], fields[6]));
            }
            return List.copyOf(entries);
        }
    }

    static void write(Path file, List<ClassEntry> entries) throws IOException {
        try (var writer = Files.newBufferedWriter(file)) {
            writer.write(HEADER);
            writer.newLine();
            for (var entry : entries) {
                writer.write(String.join("\t", entry.origin().name(), entry.originalBinaryName(),
                    entry.publishedBinaryName(), entry.productionArchive().toString(), entry.productionEntry(),
                    entry.publishedEntry(), entry.sourceFile()));
                writer.newLine();
            }
        }
    }
}
