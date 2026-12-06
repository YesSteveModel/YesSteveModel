package com.elfmcys.gradle.releasesources;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipFile;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

@DisableCachingByDefault(because = "The release gate checks the actual archives and produces no files")
public abstract class VerifyReleaseAttachments extends DefaultTask {
    @InputFile
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract RegularFileProperty getMainArchive();

    @InputFile
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract RegularFileProperty getSourcesArchive();

    @InputFile
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract RegularFileProperty getJavadocArchive();

    @InputFiles
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSourceRoots();

    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getSourceLicense();

    @Input
    public abstract Property<String> getLicenseEntry();

    @TaskAction
    public void verify() throws IOException {
        Path main = getMainArchive().get().getAsFile().toPath();
        Path sources = getSourcesArchive().get().getAsFile().toPath();
        Path javadoc = getJavadocArchive().get().getAsFile().toPath();
        requireCompanion(main, sources, "sources");
        requireCompanion(main, javadoc, "javadoc");

        var expected = new HashSet<String>();
        for (var root : getSourceRoots()) {
            try (var files = Files.walk(root.toPath())) {
                files.filter(Files::isRegularFile)
                    .map(file -> root.toPath().relativize(file).toString().replace('\\', '/')).forEach(expected::add);
            }
        }
        try (var jar = new ZipFile(sources.toFile())) {
            var javaEntries = entries(jar);
            javaEntries.removeIf(name -> !name.endsWith(".java"));
            if (!javaEntries.equals(expected)) {
                var missing = new HashSet<>(expected);
                missing.removeAll(javaEntries);
                javaEntries.removeAll(expected);
                throw new GradleException(sources + " has missing source entries " + missing
                    + " and unexpected source entries " + javaEntries);
            }
            var license = jar.getEntry(getLicenseEntry().get());
            if (license == null) {
                throw new GradleException(sources + " is missing " + getLicenseEntry().get());
            }
            try (var archived = jar.getInputStream(license);
                var original = Files.newInputStream(getSourceLicense().get().getAsFile().toPath())) {
                if (!Arrays.equals(archived.readAllBytes(), original.readAllBytes())) {
                    throw new GradleException(sources + " contains the wrong license at " + license.getName());
                }
            }
        }
        try (var jar = new ZipFile(javadoc.toFile())) {
            var htmlEntries = entries(jar);
            for (String name : List.of("index.html", "allclasses-index.html", "type-search-index.js",
                "member-search-index.js")) {
                if (!htmlEntries.contains(name)) {
                    throw new GradleException(javadoc + " is missing " + name);
                }
            }
        }
    }

    private static void requireCompanion(Path main, Path companion, String classifier) {
        String name = main.getFileName().toString();
        Path expected =
            main.resolveSibling(name.substring(0, name.length() - ".jar".length()) + "-" + classifier + ".jar");
        if (!companion.equals(expected)) {
            throw new GradleException("Expected the " + classifier + " attachment at " + expected + " for " + main
                + " but received " + companion);
        }
    }

    private static Set<String> entries(ZipFile jar) {
        var names = new HashSet<String>();
        var entries = jar.entries();
        while (entries.hasMoreElements()) {
            var entry = entries.nextElement();
            if (!entry.isDirectory() && !names.add(entry.getName())) {
                throw new GradleException(jar.getName() + " contains duplicate entry " + entry.getName());
            }
        }
        return names;
    }
}
