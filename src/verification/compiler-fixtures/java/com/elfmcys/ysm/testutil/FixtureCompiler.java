package com.elfmcys.ysm.testutil;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;

public final class FixtureCompiler implements AutoCloseable {
    private final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    private final StandardJavaFileManager fileManager;

    public FixtureCompiler(Path... leadingClasspath) throws IOException {
        var classpath = new ArrayList<>(List.of(leadingClasspath));
        Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator)).map(Path::of)
            .forEach(classpath::add);
        fileManager = compiler.getStandardFileManager(null, Locale.ROOT, null);
        try {
            // Reassigning the classpath for each task discards javac's archive lookup cache.
            fileManager.setLocationFromPaths(StandardLocation.CLASS_PATH, classpath);
        } catch (IOException | RuntimeException | Error failure) {
            try (fileManager) {
                throw failure;
            }
        }
    }

    public JavaCompiler.CompilationTask task(DiagnosticCollector<JavaFileObject> diagnostics, List<String> options,
        JavaFileObject source) {
        return compiler.getTask(null, fileManager, diagnostics, options, null, List.of(source));
    }

    @Override
    public void close() throws IOException {
        fileManager.close();
    }
}
