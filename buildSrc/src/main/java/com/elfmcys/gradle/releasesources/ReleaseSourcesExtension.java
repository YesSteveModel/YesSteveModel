package com.elfmcys.gradle.releasesources;

import java.util.List;
import javax.inject.Inject;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.ListProperty;
import org.gradle.api.provider.Property;
import org.gradle.jvm.toolchain.JavaLauncher;

/**
 * Host-owned inputs for the original bindings and the published dependency view.
 *
 * <p>
 * Requires: primary and bootstrap inputs come from their actual production Java compilations, including generated
 * sources, in compiler classpath order. The bootstrap archive supplies the classes that supersede primary archive
 * entries at the same paths.
 *
 * <p>
 * Ensures: the development classpath consumes the prepared published dependencies and the remaining development
 * dependencies, with all host outputs and replaced archives removed.
 */
public abstract class ReleaseSourcesExtension {
    private final JavaInputs primaryJava;
    private final JavaInputs bootstrapJava;
    final ConfigurableFileCollection developmentClasspath;

    @Inject
    public ReleaseSourcesExtension(ObjectFactory objects) {
        primaryJava = objects.newInstance(JavaInputs.class);
        bootstrapJava = objects.newInstance(JavaInputs.class);
        developmentClasspath = objects.fileCollection();
        getRelocations().convention(List.of());
    }

    public JavaInputs getPrimaryJava() {
        return primaryJava;
    }

    public JavaInputs getBootstrapJava() {
        return bootstrapJava;
    }

    public FileCollection getDevelopmentClasspath() {
        return developmentClasspath;
    }

    public abstract ListProperty<RelocationRule> getRelocations();

    public abstract Property<JavaLauncher> getJavaLauncher();

    public abstract RegularFileProperty getMainArchive();

    public abstract RegularFileProperty getPrimaryArchive();

    public abstract RegularFileProperty getBootstrapArchive();

    public abstract RegularFileProperty getPrivateDependency();

    public abstract ConfigurableFileCollection getBundledDependencies();

    public abstract ConfigurableFileCollection getHostOutputs();

    public abstract RegularFileProperty getSourcedDependency();

    public abstract RegularFileProperty getDependencySources();

    public abstract RegularFileProperty getDependencyPairing();

    /**
     * External compiler dependencies shared by both views of the sourced dependency.
     *
     * <p>
     * Requires: the collection excludes the original and published dependency classes, so missing sources cannot be
     * substituted by binaries.
     */
    public abstract ConfigurableFileCollection getSourcedDependencyClasspath();

    public abstract static class JavaInputs {
        public abstract ConfigurableFileCollection getSources();

        public abstract ConfigurableFileCollection getClasses();

        public abstract ConfigurableFileCollection getClasspath();
    }
}
