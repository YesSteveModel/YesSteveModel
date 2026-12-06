package com.elfmcys.gradle.releasesources;

import com.elfmcys.gradle.releasesources.ClassInventory.Origin;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Properties;
import java.util.zip.ZipFile;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.Directory;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.file.RegularFile;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Nested;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.work.DisableCachingByDefault;

/**
 * Seals the source pairing and class origins against the finished main archive.
 *
 * <p>
 * Ownership: consumers use these outputs through task providers. A rebuild replaces the whole directory, and a failed
 * task leaves no consumable result for the current task graph.
 */
@DisableCachingByDefault(because = "The class inventory contains absolute paths to production inputs")
public abstract class PrepareReleaseSourceInputs extends DefaultTask {
    @Nested
    public abstract ListProperty<RelocationRule> getRelocations();

    @InputFile
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract RegularFileProperty getMainArchive();

    @InputFile
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract RegularFileProperty getPrimaryArchive();

    @InputFile
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract RegularFileProperty getBootstrapArchive();

    @InputFile
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract RegularFileProperty getPrivateDependency();

    @InputFiles
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract ConfigurableFileCollection getBundledDependencies();

    @InputFile
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract RegularFileProperty getSourcedDependency();

    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getDependencySources();

    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getDependencyPairing();

    @OutputDirectory
    public abstract DirectoryProperty getOutputDirectory();

    @Internal
    public Provider<RegularFile> getClassInventory() {
        return getOutputDirectory().file("class-inventory.tsv");
    }

    @Internal
    public Provider<Directory> getDependencyClasses() {
        return getOutputDirectory().dir("dependency-classes");
    }

    @Inject
    protected abstract FileSystemOperations getFileSystem();

    @TaskAction
    public void prepare() throws IOException {
        Path pairing = getDependencyPairing().get().getAsFile().toPath();
        var receipt = new Properties();
        try (var stream = Files.newInputStream(pairing)) {
            receipt.load(stream);
        }
        Path sourced = getSourcedDependency().get().getAsFile().toPath();
        verifyHash(pairing, receipt, "binarySha256", sourced);
        verifyHash(pairing, receipt, "sourcesSha256", getDependencySources().get().getAsFile().toPath());

        if (!getBundledDependencies().contains(sourced.toFile())) {
            throw new IOException("Paired dependency is absent from bundled dependencies: " + sourced);
        }

        getFileSystem().delete(spec -> spec.delete(getOutputDirectory()));
        var classes = new PackagedClasses(getRelocations().get());
        try (var published = new ZipFile(getMainArchive().get().getAsFile())) {
            classes.add(published, getBootstrapArchive().get().getAsFile().toPath(), Origin.BOOTSTRAP);
            classes.add(published, getPrimaryArchive().get().getAsFile().toPath(), Origin.PRIMARY);
            classes.add(published, getPrivateDependency().get().getAsFile().toPath(), Origin.PRIVATE_DEPENDENCY);
            for (var archive : getBundledDependencies()) {
                Path path = archive.toPath();
                classes.add(published, path,
                    sourced.equals(path) ? Origin.SOURCED_DEPENDENCY : Origin.BUNDLED_DEPENDENCY);
            }
            var inventory = classes.extract(published, getDependencyClasses().get().getAsFile().toPath());
            ClassInventory.write(getClassInventory().get().getAsFile().toPath(), inventory);
        }
    }

    private static void verifyHash(Path pairing, Properties receipt, String key, Path artifact) throws IOException {
        String expected = receipt.getProperty(key);
        if (expected == null || !expected.matches("[a-f0-9]{64}")) {
            throw new IOException("Source pairing " + pairing + " requires a SHA-256 value for " + key);
        }
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            String actual = HexFormat.of().formatHex(digest.digest(Files.readAllBytes(artifact)));
            if (!expected.equals(actual)) {
                throw new IOException("Source pairing mismatch for " + artifact + " per " + pairing
                    + ": expected SHA-256 " + expected + ", got " + actual);
            }
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
