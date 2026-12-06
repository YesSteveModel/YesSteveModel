package com.elfmcys.gradle.releasesources;

import org.gradle.api.Plugin;
import org.gradle.api.Project;

public final class ReleaseSourcesPlugin implements Plugin<Project> {
    @Override
    public void apply(Project project) {
        var extension = project.getExtensions().create("releaseSources", ReleaseSourcesExtension.class);
        var prepare =
            project.getTasks().register("prepareReleaseSourceInputs", PrepareReleaseSourceInputs.class, task -> {
                task.setGroup("build setup");
                task.setDescription(
                    "Checks source pairing and indexes the actual release classes for the source and documentation attachments.");
                task.getRelocations().set(extension.getRelocations());
                task.getMainArchive().set(extension.getMainArchive());
                task.getPrimaryArchive().set(extension.getPrimaryArchive());
                task.getBootstrapArchive().set(extension.getBootstrapArchive());
                task.getPrivateDependency().set(extension.getPrivateDependency());
                task.getBundledDependencies().from(extension.getBundledDependencies());
                task.getSourcedDependency().set(extension.getSourcedDependency());
                task.getDependencySources().set(extension.getDependencySources());
                task.getDependencyPairing().set(extension.getDependencyPairing());
                task.getOutputDirectory().set(project.getLayout().getBuildDirectory().dir("release-sources/inputs"));
            });

        var replaced = project.files(extension.getHostOutputs(), extension.getBundledDependencies(),
            extension.getPrivateDependency(), extension.getMainArchive(), extension.getPrimaryArchive(),
            extension.getBootstrapArchive());
        var originalClasspath =
            extension.getPrimaryJava().getClasspath().plus(extension.getBootstrapJava().getClasspath());
        extension.developmentClasspath.from(prepare.flatMap(PrepareReleaseSourceInputs::getDependencyClasses),
            originalClasspath.minus(replaced));

        project.getTasks().register("rewriteReleaseSources", RewriteReleaseSources.class, task -> {
            task.setGroup("build");
            task.setDescription("Rewrites the production Java sources against the published class identities.");
            task.getJavaLauncher().set(extension.getJavaLauncher());
            task.getClassInventory().set(prepare.flatMap(PrepareReleaseSourceInputs::getClassInventory));
            task.getPrimarySources().from(extension.getPrimaryJava().getSources().getAsFileTree()
                .matching(patterns -> patterns.include("**/*.java")));
            task.getBootstrapSources().from(extension.getBootstrapJava().getSources().getAsFileTree()
                .matching(patterns -> patterns.include("**/*.java")));
            task.getProductionClasses().from(extension.getPrimaryArchive(), extension.getBootstrapArchive(),
                extension.getSourcedDependency());
            task.getPrimaryClasspath().from(extension.getPrimaryJava().getClasspath());
            task.getBootstrapClasspath().from(extension.getBootstrapJava().getClasspath());
            task.getDependencySources().set(extension.getDependencySources());
            task.getSourcedDependencyClasspath().from(extension.getSourcedDependencyClasspath());
            task.getTargetHostClasspath().from(extension.getDevelopmentClasspath());
            task.getOutputDirectory().set(project.getLayout().getBuildDirectory().dir("release-sources/rewritten"));
        });
    }
}
