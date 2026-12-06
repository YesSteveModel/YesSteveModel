package com.elfmcys.gradle.releasesources;

import com.elfmcys.gradle.releasesources.ClassInventory.ClassEntry;
import com.elfmcys.gradle.releasesources.ClassInventory.Origin;
import com.elfmcys.gradle.releasesources.SourceBindings.Key;
import com.elfmcys.gradle.releasesources.SourceBindings.Kind;
import com.elfmcys.gradle.releasesources.SourceBindings.Site;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.util.DocTrees;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePathScanner;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.zip.ZipFile;
import javax.lang.model.element.TypeElement;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.StandardLocation;
import javax.tools.ToolProvider;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Resolves each published, sourced class inside the compilation that produced it.
 *
 * <p>
 * Ensures: all three input groups share one archive namespace, even though the host and dependency output have separate
 * roots. Conflicting origins fail before either root is written.
 */
final class PublishedSourceUnits {
    private static final List<String> JAVAC_OPTIONS = List.of("-proc:none", "-implicit:none", "--release", "17");

    private final Map<Origin, List<ClassEntry>> classesByOrigin;
    private final PublishedNames names;
    private final Map<String, CandidateUnit> outputs = new LinkedHashMap<>();

    PublishedSourceUnits(List<ClassEntry> classes) {
        classesByOrigin = classes.stream().collect(Collectors.groupingBy(ClassEntry::origin));
        names = new PublishedNames(classes);
    }

    void add(Origin origin, List<SourceInput> inputs, Collection<File> classpath) throws IOException {
        var expected = classesByOrigin.getOrDefault(origin, List.of());
        if (expected.isEmpty()) {
            return;
        }
        if (inputs.isEmpty()) {
            throw missing(expected.get(0));
        }

        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            files.setLocation(StandardLocation.CLASS_PATH, classpath);
            files.setLocationFromPaths(StandardLocation.SOURCE_PATH, List.of());
            var javac = (JavacTask)compiler.getTask(null, files, diagnostics, JAVAC_OPTIONS, null, inputs);
            var units = new ArrayList<CompilationUnitTree>();
            javac.parse().forEach(units::add);
            javac.analyze();
            var failure =
                diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR).findFirst();
            if (failure.isPresent()) {
                throw new IOException(
                    "Cannot resolve original " + origin + " source bindings: " + failure.get().toString());
            }

            var trees = DocTrees.instance(javac);
            var elements = javac.getElements();
            var sourcesByUri = inputs.stream().collect(Collectors.toMap(SourceInput::toUri, input -> input));
            var unitsByDeclaration = new HashMap<String, CompilationUnitTree>();
            var unitsByFile = new HashMap<String, List<CompilationUnitTree>>();
            for (var unit : units) {
                var input = sourcesByUri.get(unit.getSourceFile().toUri());
                String pkg = packageName(unit);
                unitsByFile.computeIfAbsent(pkg + "/" + input.fileName(), ignored -> new ArrayList<>()).add(unit);
                if (input.fileName().equals("package-info.java")) {
                    unitsByDeclaration.put(pkg + ".package-info", unit);
                }
                new TreePathScanner<Void, Void>() {
                    @Override
                    public Void visitClass(ClassTree node, Void unused) {
                        if (trees.getElement(getCurrentPath()) instanceof TypeElement type) {
                            unitsByDeclaration.put(elements.getBinaryName(type).toString(), unit);
                        }
                        return super.visitClass(node, unused);
                    }
                }.scan(unit, null);
            }

            var targets = new LinkedHashMap<CompilationUnitTree, String>();
            for (var entry : expected) {
                var unit = resolveUnit(entry, unitsByDeclaration, unitsByFile);
                String target = PublishedNames.packageOf(entry.publishedBinaryName());
                String previous = targets.putIfAbsent(unit, target);
                if (previous != null && !previous.equals(target)) {
                    throw new IOException(unit.getSourceFile().getName() + " is split between published packages "
                        + previous + " and " + target + " by " + entry.publishedBinaryName());
                }
            }
            for (var target : targets.entrySet()) {
                var unit = target.getKey();
                var source = sourcesByUri.get(unit.getSourceFile().toUri());
                String pkg = target.getValue();
                String relativePath = (pkg.isEmpty() ? "" : pkg.replace('.', '/') + "/") + source.fileName();
                var tokens = new SourceTokens(source.getCharContent(false));
                var plan = new BoundSourceEdits(unit, source, trees, elements, names, tokens).plan(pkg);
                var bindings = new SourceBindings(trees, elements, javac.getTypes(), names::binaryName,
                    names::publishedPackage, null, tokens).read(unit);
                var output = new CandidateUnit(origin.isHost(), plan, bindings);
                var previous = outputs.putIfAbsent(relativePath, output);
                if (previous != null && !previous.sameSource(output)) {
                    throw new IOException("Conflicting source path " + relativePath + ": " + previous.source().getName()
                        + " and " + source.getName());
                }
            }
        }
    }

    void verifyAndWrite(Collection<File> hostClasspath, Collection<File> dependencyClasspath, Path host,
        Path dependency) throws IOException {
        verify(true, hostClasspath);
        verify(false, dependencyClasspath);
        Files.createDirectories(host);
        Files.createDirectories(dependency);
        for (var entry : outputs.entrySet()) {
            var unit = entry.getValue();
            Path path = (unit.host ? host : dependency).resolve(entry.getKey());
            Files.createDirectories(path.getParent());
            Files.writeString(path, unit.rendered.text(), StandardCharsets.UTF_8);
        }
    }

    private void verify(boolean host, Collection<File> classpath) throws IOException {
        var group = outputs.entrySet().stream().filter(entry -> entry.getValue().host == host).toList();
        if (group.isEmpty()) {
            return;
        }
        if (attributeCandidates(group, classpath, true)) {
            attributeCandidates(group, classpath, false);
        }
    }

    private boolean attributeCandidates(List<Map.Entry<String, CandidateUnit>> group, Collection<File> classpath,
        boolean allowShortening) throws IOException {
        var candidates = new LinkedHashMap<SourceInput, CandidateUnit>();
        for (var entry : group) {
            var unit = entry.getValue();
            candidates.put(unit.source().withPublishedText(entry.getKey(), unit.rendered.text()), unit);
        }
        var byUri = candidates.entrySet().stream()
            .collect(Collectors.toMap(entry -> entry.getKey().toUri(), Map.Entry::getValue));
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        try (var files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
            files.setLocation(StandardLocation.CLASS_PATH, classpath);
            files.setLocationFromPaths(StandardLocation.SOURCE_PATH, List.of());
            var javac = (JavacTask)compiler.getTask(null, files, diagnostics, JAVAC_OPTIONS, null, candidates.keySet());
            var units = new ArrayList<CompilationUnitTree>();
            javac.parse().forEach(units::add);
            javac.analyze();
            var trees = DocTrees.instance(javac);
            IOException mismatch = null;
            boolean shortened = false;
            for (var unit : units) {
                var candidate = byUri.get(unit.getSourceFile().toUri());
                var rendered = candidate.rendered;
                var wanted = new HashSet<Key>();
                for (var key : candidate.bindings.keySet()) {
                    wanted.add(key.after(rendered));
                }
                var bindings =
                    new SourceBindings(trees, javac.getElements(), javac.getTypes(), UnaryOperator.identity(),
                        UnaryOperator.identity(), wanted, new SourceTokens(rendered.text())).read(unit);
                Set<Integer> shorten = new HashSet<>();
                for (var expected : candidate.bindings.entrySet()) {
                    var key = expected.getKey();
                    var before = expected.getValue();
                    var after = bindings.get(key.after(rendered));
                    if (before.matches(after)) {
                        continue;
                    }
                    if (allowShortening && key.kind() == Kind.NAME
                        && candidate.plan.shortenings().containsKey(key.end())) {
                        shorten.add(key.end());
                    }
                    if (mismatch == null) {
                        mismatch = new IOException(
                            candidate.source().location(before.start()) + ": Expected published binding "
                                + before.describe() + ", found " + (after == null ? "no binding" : after.describe()));
                    }
                }
                if (!shorten.isEmpty()) {
                    candidate.rendered = candidate.plan.render(shorten);
                    shortened = true;
                }
            }
            if (shortened) {
                return true;
            }
            var error =
                diagnostics.getDiagnostics().stream().filter(d -> d.getKind() == Diagnostic.Kind.ERROR).findFirst();
            if (mismatch != null) {
                if (error.isPresent()) {
                    throw new IOException(mismatch.getMessage() + System.lineSeparator() + error.get());
                }
                throw mismatch;
            }
            if (error.isPresent()) {
                throw new IOException("Cannot resolve published source bindings: " + error.get());
            }
            return false;
        }
    }

    private static CompilationUnitTree resolveUnit(ClassEntry entry, Map<String, CompilationUnitTree> declarations,
        Map<String, List<CompilationUnitTree>> files) throws IOException {
        var unit = declarations.get(entry.originalBinaryName());
        if (unit == null) {
            // A generated class can have no corresponding tree. Use the class's enclosing declaration rather
            // than treating every dollar in a binary name as a nesting boundary.
            unit = enclosingUnit(entry, declarations);
        }
        if (unit == null && !entry.sourceFile().isEmpty()) {
            var candidates = files.getOrDefault(
                PublishedNames.packageOf(entry.originalBinaryName()) + "/" + entry.sourceFile(), List.of());
            if (candidates.size() == 1) {
                unit = candidates.get(0);
            } else if (!candidates.isEmpty()) {
                throw new IOException("Ambiguous source for " + describe(entry) + ": " + candidates.stream()
                    .map(match -> match.getSourceFile().getName()).collect(Collectors.joining(", ")));
            }
        }
        if (unit == null) {
            throw missing(entry);
        }
        String path = unit.getSourceFile().toUri().getPath();
        String sourceFile = path.substring(path.lastIndexOf('/') + 1);
        if (!entry.sourceFile().isEmpty() && !entry.sourceFile().equals(sourceFile)) {
            throw new IOException(
                "Source file disagrees with " + describe(entry) + ": " + unit.getSourceFile().getName());
        }
        return unit;
    }

    private static CompilationUnitTree enclosingUnit(ClassEntry entry, Map<String, CompilationUnitTree> declarations)
        throws IOException {
        try (var zip = new ZipFile(entry.productionArchive().toFile());
            var bytes = zip.getInputStream(zip.getEntry(entry.productionEntry()))) {
            var reader = new ClassReader(bytes);
            class EnclosingClass extends ClassVisitor {
                String owner;

                EnclosingClass() {
                    super(Opcodes.ASM9);
                }

                @Override
                public void visitOuterClass(String owner, String name, String descriptor) {
                    this.owner = owner;
                }

                @Override
                public void visitInnerClass(String name, String outerName, String innerName, int access) {
                    if (name.equals(reader.getClassName()) && outerName != null) {
                        owner = outerName;
                    }
                }
            }
            var enclosing = new EnclosingClass();
            reader.accept(enclosing, ClassReader.SKIP_CODE | ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
            return enclosing.owner == null ? null : declarations.get(enclosing.owner.replace('/', '.'));
        }
    }

    static String packageName(CompilationUnitTree unit) {
        return unit.getPackageName() == null ? "" : PublishedNames.qualifiedName(unit.getPackageName());
    }

    private static IOException missing(ClassEntry entry) {
        return new IOException("Missing production source for " + describe(entry));
    }

    private static String describe(ClassEntry entry) {
        return entry.productionArchive() + "!/" + entry.productionEntry()
            + (entry.sourceFile().isEmpty() ? "" : " (" + entry.sourceFile() + ")");
    }

    private static final class CandidateUnit {
        final boolean host;
        final BoundSourceEdits.Plan plan;
        final Map<Key, Site> bindings;
        SourceEdits rendered;

        CandidateUnit(boolean host, BoundSourceEdits.Plan plan, Map<Key, Site> bindings) {
            this.host = host;
            this.plan = plan;
            this.bindings = bindings;
            rendered = plan.render(Set.of());
        }

        SourceInput source() {
            return plan.source();
        }

        boolean sameSource(CandidateUnit other) {
            return host == other.host && source().toUri().equals(other.source().toUri())
                && rendered.text().equals(other.rendered.text());
        }
    }
}
