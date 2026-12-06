package com.elfmcys.gradle.releasesources;

import com.elfmcys.gradle.releasesources.ClassInventory.Origin;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.Directory;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.FileSystemOperations;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Nested;
import org.gradle.api.tasks.OutputDirectory;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.jvm.toolchain.JavaLauncher;
import org.gradle.work.DisableCachingByDefault;
import org.gradle.workers.WorkAction;
import org.gradle.workers.WorkParameters;
import org.gradle.workers.WorkerExecutor;

/**
 * Builds the two validated source trees from the original compile environments and the finished class inventory.
 *
 * <p>
 * Ownership: consumers use the directory providers and wait for this task to succeed. Both roots are replaced on
 * rebuild. Paths within the roots are ready for archive use, with uniqueness checked across both roots.
 */
@DisableCachingByDefault(because = "The inventory and source origins identify this workspace's production inputs")
public abstract class RewriteReleaseSources extends DefaultTask {
    @Nested
    public abstract Property<JavaLauncher> getJavaLauncher();

    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getClassInventory();

    @InputFiles
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract ConfigurableFileCollection getPrimarySources();

    @InputFiles
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract ConfigurableFileCollection getBootstrapSources();

    // Full content snapshots also cover constants and debug metadata that an ABI snapshot could miss.
    @InputFiles
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract ConfigurableFileCollection getProductionClasses();

    @Classpath
    public abstract ConfigurableFileCollection getPrimaryClasspath();

    @Classpath
    public abstract ConfigurableFileCollection getBootstrapClasspath();

    @InputFile
    @PathSensitive(PathSensitivity.ABSOLUTE)
    public abstract RegularFileProperty getDependencySources();

    @Classpath
    public abstract ConfigurableFileCollection getSourcedDependencyClasspath();

    @Classpath
    public abstract ConfigurableFileCollection getTargetHostClasspath();

    @OutputDirectory
    public abstract DirectoryProperty getOutputDirectory();

    @Internal
    public Provider<Directory> getHostSources() {
        return getOutputDirectory().dir("host");
    }

    @Internal
    public Provider<Directory> getQuickBuffersSources() {
        return getOutputDirectory().dir("quickbuffers");
    }

    @Inject
    protected abstract FileSystemOperations getFileSystem();

    @Inject
    protected abstract WorkerExecutor getWorkers();

    @TaskAction
    public void rewrite() {
        getFileSystem().delete(spec -> spec.delete(getOutputDirectory()));
        var queue = getWorkers().processIsolation(
            spec -> spec.getForkOptions().setExecutable(getJavaLauncher().get().getExecutablePath().getAsFile()));
        queue.submit(Rewrite.class, parameters -> {
            parameters.getClassInventory().set(getClassInventory());
            parameters.getPrimarySources().from(getPrimarySources());
            parameters.getBootstrapSources().from(getBootstrapSources());
            parameters.getPrimaryClasspath().from(getPrimaryClasspath());
            parameters.getBootstrapClasspath().from(getBootstrapClasspath());
            parameters.getDependencySources().set(getDependencySources());
            parameters.getSourcedDependencyClasspath().from(getSourcedDependencyClasspath());
            parameters.getTargetHostClasspath().from(getTargetHostClasspath());
            parameters.getHostSources().set(getHostSources());
            parameters.getQuickBuffersSources().set(getQuickBuffersSources());
        });
    }

    public interface Parameters extends WorkParameters {
        RegularFileProperty getClassInventory();

        ConfigurableFileCollection getPrimarySources();

        ConfigurableFileCollection getBootstrapSources();

        ConfigurableFileCollection getPrimaryClasspath();

        ConfigurableFileCollection getBootstrapClasspath();

        RegularFileProperty getDependencySources();

        ConfigurableFileCollection getSourcedDependencyClasspath();

        ConfigurableFileCollection getTargetHostClasspath();

        DirectoryProperty getHostSources();

        DirectoryProperty getQuickBuffersSources();
    }

    public abstract static class Rewrite implements WorkAction<Parameters> {
        @Override
        public void execute() {
            var parameters = getParameters();
            try {
                var sources = new PublishedSourceUnits(ClassInventory.read(path(parameters.getClassInventory())));
                sources.add(Origin.PRIMARY, SourceInput.files(parameters.getPrimarySources().getFiles()),
                    parameters.getPrimaryClasspath().getFiles());
                sources.add(Origin.BOOTSTRAP, SourceInput.files(parameters.getBootstrapSources().getFiles()),
                    parameters.getBootstrapClasspath().getFiles());
                sources.add(Origin.SOURCED_DEPENDENCY, SourceInput.archive(path(parameters.getDependencySources())),
                    parameters.getSourcedDependencyClasspath().getFiles());
                sources.verifyAndWrite(parameters.getTargetHostClasspath().getFiles(),
                    parameters.getSourcedDependencyClasspath().getFiles(),
                    parameters.getHostSources().get().getAsFile().toPath(),
                    parameters.getQuickBuffersSources().get().getAsFile().toPath());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        private static Path path(RegularFileProperty property) {
            return property.get().getAsFile().toPath();
        }
    }
}
