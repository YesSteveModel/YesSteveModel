package com.elfmcys.gradle.releasesources;

import com.elfmcys.gradle.releasesources.ClassInventory.ClassEntry;
import com.elfmcys.gradle.releasesources.ClassInventory.Origin;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;

final class PackagedClasses {
    private static final String VERSIONED = "META-INF/versions/";

    private final List<RelocationRule> rules;
    private final Set<String> bootstrapEntries = new HashSet<>();
    private final Map<String, ClassEntry> entries = new HashMap<>();

    PackagedClasses(List<RelocationRule> rules) {
        this.rules = rules;
    }

    /** Bootstrap must be indexed before primary because it supersedes matching primary entries. */
    void add(ZipFile published, Path production, Origin origin) throws IOException {
        try (var archive = new ZipFile(production.toFile())) {
            var inputEntries = archive.entries();
            while (inputEntries.hasMoreElements()) {
                var input = inputEntries.nextElement();
                if (!isClass(input)) {
                    continue;
                }
                String originalEntry = input.getName();
                if (origin == Origin.BOOTSTRAP) {
                    bootstrapEntries.add(originalEntry);
                }
                if (origin == Origin.PRIMARY && bootstrapEntries.contains(originalEntry)) {
                    continue;
                }
                int nameStart =
                    originalEntry.startsWith(VERSIONED) ? originalEntry.indexOf('/', VERSIONED.length()) + 1 : 0;
                String originalName = originalEntry.substring(nameStart, originalEntry.length() - ".class".length());
                String publishedName = RelocationRule.relocate(originalName, rules);
                String publishedEntry = originalEntry.substring(0, nameStart) + publishedName + ".class";
                if (published.getEntry(publishedEntry) == null) {
                    continue;
                }
                String sourceFile;
                try (var bytes = archive.getInputStream(input)) {
                    sourceFile = sourceFile(new ClassReader(bytes));
                }
                var candidate = new ClassEntry(origin, originalName.replace('/', '.'), publishedName.replace('/', '.'),
                    production, originalEntry, publishedEntry, sourceFile);
                var previous = entries.putIfAbsent(publishedEntry, candidate);
                if (previous != null) {
                    throw new IOException("Multiple production classes map to " + publishedEntry + ": "
                        + previous.productionArchive() + "!/" + previous.productionEntry() + " and "
                        + candidate.productionArchive() + "!/" + candidate.productionEntry());
                }
            }
        }
    }

    List<ClassEntry> extract(ZipFile published, Path dependencies) throws IOException {
        List<ClassEntry> inventory = new ArrayList<>();
        Files.createDirectories(dependencies);
        var publishedEntries = published.entries();
        Set<String> seen = new HashSet<>();
        while (publishedEntries.hasMoreElements()) {
            var entry = publishedEntries.nextElement();
            if (!isClass(entry)) {
                continue;
            }
            String name = entry.getName();
            if (!seen.add(name)) {
                throw new IOException("Duplicate published class " + published.getName() + "!/" + name);
            }
            var item = entries.get(name);
            if (item == null) {
                throw new IOException("No production class accounts for " + published.getName() + "!/" + name);
            }
            byte[] bytes;
            try (var stream = published.getInputStream(entry)) {
                bytes = stream.readAllBytes();
            }
            if (!new ClassReader(bytes).getClassName().replace('/', '.').equals(item.publishedBinaryName())) {
                throw new IOException(
                    "Published class identity differs from its entry: " + published.getName() + "!/" + name);
            }
            if (!item.origin().isHost()) {
                if (name.startsWith(VERSIONED)) {
                    // A classpath directory cannot reproduce version selection performed by a multi-release JAR.
                    throw new IOException(
                        "Versioned dependency class requires a JAR classpath: " + published.getName() + "!/" + name);
                }
                Path output = dependencies.resolve(name).normalize();
                if (!output.startsWith(dependencies)) {
                    throw new IOException("Invalid published class path: " + published.getName() + "!/" + name);
                }
                Files.createDirectories(output.getParent());
                Files.write(output, bytes);
            }
            inventory.add(item);
        }
        inventory.sort(Comparator.comparing(ClassEntry::publishedEntry));
        return inventory;
    }

    private static boolean isClass(ZipEntry entry) {
        return !entry.isDirectory() && entry.getName().endsWith(".class");
    }

    private static String sourceFile(ClassReader reader) {
        class SourceAttribute extends ClassVisitor {
            private String file = "";

            SourceAttribute() {
                super(Opcodes.ASM9);
            }

            @Override
            public void visitSource(String source, String debug) {
                if (source != null) {
                    file = source;
                }
            }
        }
        var attribute = new SourceAttribute();
        reader.accept(attribute, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES);
        return attribute.file;
    }
}
