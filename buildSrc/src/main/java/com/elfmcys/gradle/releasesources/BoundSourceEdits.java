package com.elfmcys.gradle.releasesources;

import com.elfmcys.gradle.releasesources.SourceTokens.Token;
import com.sun.source.doctree.ReferenceTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.PackageTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.DocSourcePositions;
import com.sun.source.util.DocTreePath;
import com.sun.source.util.DocTreePathScanner;
import com.sun.source.util.DocTrees;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.TypeKind;
import javax.lang.model.util.Elements;
import javax.tools.Diagnostic;

/**
 * Edits only the spelling of bound package qualifiers. The scanner uses compiler positions in the original source, so
 * changing the number of package segments does not move a comment, line break, or executable token.
 */
final class BoundSourceEdits extends TreePathScanner<Void, Void> {
    private final CompilationUnitTree unit;
    private final SourceInput source;
    private final DocTrees trees;
    private final DocSourcePositions positions;
    private final Elements elements;
    private final PublishedNames names;
    private final SourceTokens locator;
    private final TreeMap<Integer, SourceEdits.Edit> edits = new TreeMap<>();
    private final Map<Integer, Shortening> shortenings = new HashMap<>();
    private final Set<String> singleImports = new HashSet<>();

    BoundSourceEdits(CompilationUnitTree unit, SourceInput source, DocTrees trees, Elements elements,
        PublishedNames names, SourceTokens locator) {
        this.unit = unit;
        this.source = source;
        this.trees = trees;
        this.positions = trees.getSourcePositions();
        this.elements = elements;
        this.names = names;
        this.locator = locator;
    }

    Plan plan(String targetPackage) {
        String original = PublishedSourceUnits.packageName(unit);
        if (!original.equals(targetPackage)) {
            rewriteQualifier(unit.getPackageName(), original, targetPackage);
        }
        scan(unit, null);
        var imports = unit.getImports();
        Tree header = imports.isEmpty() ? unit.getPackage() : imports.get(imports.size() - 1);
        int importPosition = header == null ? 0 : end(header);
        return new Plan(source, edits, shortenings, singleImports, importPosition);
    }

    @Override
    public Void visitImport(ImportTree node, Void unused) {
        Tree qualifier = node.getQualifiedIdentifier();
        boolean wildcard = qualifier instanceof MemberSelectTree select && select.getIdentifier().contentEquals("*");
        if (node.isStatic() || wildcard) {
            qualifier = ((MemberSelectTree)qualifier).getExpression();
        }
        // Import qualifiers are resolved in the import scope, where a type name has its canonical spelling.
        String spelling = PublishedNames.qualifiedName(qualifier);
        var type = elements.getTypeElement(spelling);
        if (type != null) {
            String originalPackage = elements.getPackageOf(type).getQualifiedName().toString();
            String binary = elements.getBinaryName(type).toString();
            String targetPackage = names.packageOfType(binary);
            rewriteQualifier(qualifier, originalPackage, targetPackage);
            if (!node.isStatic() && !wildcard) {
                singleImports.add(targetPackage + spelling.substring(originalPackage.length()));
            }
        } else if (wildcard && !node.isStatic()) {
            rewriteQualifier(qualifier, spelling, packageTarget(spelling, start(qualifier)));
        }
        return null;
    }

    @Override
    public Void visitMemberSelect(MemberSelectTree node, Void unused) {
        if (end(node) != Diagnostic.NOPOS && trees.getElement(getCurrentPath()) instanceof TypeElement type
            && trees.getElement(new TreePath(getCurrentPath(), node.getExpression())) instanceof PackageElement pkg) {
            String original = pkg.getQualifiedName().toString();
            String published = names.packageOfType(elements.getBinaryName(type).toString());
            if (!original.equals(published)) {
                List<Token> tokens = tokens(start(node), end(node), false);
                replacePackage(tokens, original, published);
                int packageTokens = original.split("\\.").length * 2;
                if (tokens.size() <= packageTokens || !tokens.get(packageTokens - 1).text().equals(".")) {
                    throw failure(start(node), "Cannot locate type qualifier " + node);
                }
                shortenings.put(end(node), new Shortening(List.copyOf(tokens.subList(0, packageTokens)),
                    published + "." + type.getSimpleName()));
            }
        }
        return super.visitMemberSelect(node, unused);
    }

    @Override
    public Void visitPackage(PackageTree node, Void unused) {
        scanDoc();
        return super.visitPackage(node, unused);
    }

    @Override
    public Void visitClass(ClassTree node, Void unused) {
        scanDoc();
        return super.visitClass(node, unused);
    }

    @Override
    public Void visitMethod(MethodTree node, Void unused) {
        scanDoc();
        return super.visitMethod(node, unused);
    }

    @Override
    public Void visitVariable(VariableTree node, Void unused) {
        scanDoc();
        return super.visitVariable(node, unused);
    }

    private void scanDoc() {
        var path = getCurrentPath();
        var comment = trees.getDocCommentTree(path);
        if (comment == null) {
            return;
        }
        new DocTreePathScanner<Void, Void>() {
            @Override
            public Void visitReference(ReferenceTree reference, Void unused) {
                int start = (int)positions.getStartPosition(unit, comment, reference);
                int end = (int)positions.getEndPosition(unit, comment, reference);
                List<Token> tokens = tokens(start, end, true);
                for (int first = 0; first < tokens.size(); first++) {
                    if (!tokens.get(first).isIdentifier()) {
                        continue;
                    }
                    int last = first;
                    var spelling = new StringBuilder(tokens.get(first).text());
                    while (last + 2 < tokens.size() && tokens.get(last + 1).text().equals(".")
                        && tokens.get(last + 2).isIdentifier()) {
                        spelling.append('.').append(tokens.get(last + 2).text());
                        last += 2;
                    }
                    String qualifier = spelling.toString();
                    if (last > first && names.affectedName(qualifier)) {
                        rewriteDocQualifier(getCurrentPath(), reference, qualifier, tokens.subList(first, last + 1));
                    }
                    first = last;
                }
                return null;
            }
        }.scan(new DocTreePath(path, comment), null);
    }

    private void rewriteDocQualifier(DocTreePath path, ReferenceTree reference, String spelling, List<Token> tokens) {
        // A resolved member need not be declared on the written owner. Attribute each written owner or parameter
        // type in the same doc scope, including inherited links and parameters inside generic types.
        var fragment = trees.getDocTreeFactory().newReferenceTree(spelling);
        var target = trees.getElement(new DocTreePath(path, fragment));
        int start = tokens.get(0).start();
        if (trees.getElement(path) == null || target == null || target.asType().getKind() == TypeKind.ERROR) {
            throw failure(start, "Cannot resolve documentation reference " + reference.getSignature());
        }
        if (target instanceof TypeElement type) {
            String originalPackage = elements.getPackageOf(type).getQualifiedName().toString();
            if (spelling.startsWith(originalPackage + ".")) {
                replacePackage(tokens, originalPackage, names.packageOfType(elements.getBinaryName(type).toString()));
            }
        } else if (target instanceof PackageElement pkg) {
            String originalPackage = pkg.getQualifiedName().toString();
            if (spelling.equals(originalPackage)) {
                replacePackage(tokens, originalPackage, packageTarget(originalPackage, start));
            }
        }
    }

    private String packageTarget(String original, int position) {
        var targets = names.targetsOfPackage(original);
        if (targets.size() != 1) {
            throw failure(position, "Ambiguous published package for " + original + ": " + targets);
        }
        return targets.iterator().next();
    }

    private void rewriteQualifier(Tree tree, String original, String published) {
        if (!original.equals(published)) {
            replacePackage(tokens(start(tree), end(tree), false), original, published);
        }
    }

    private void replacePackage(List<Token> tokens, String original, String published) {
        if (original.equals(published)) {
            return;
        }
        String[] before = original.split("\\.");
        String[] after = published.split("\\.");
        int start = tokens.isEmpty() ? -1 : tokens.get(0).start();
        if (original.isEmpty() || published.isEmpty() || tokens.size() < before.length * 2 - 1) {
            throw failure(start, "Cannot locate package " + original);
        }
        for (int i = 0; i < before.length; i++) {
            if (!tokens.get(2 * i).text().equals(before[i]) || i > 0 && !tokens.get(2 * i - 1).text().equals(".")) {
                throw failure(start, "Cannot locate package " + original);
            }
        }

        int removed = Math.max(0, before.length - after.length);
        int added = Math.max(0, after.length - before.length);
        for (int i = 0; i < removed * 2; i++) {
            edit(tokens.get(i), "");
        }
        edit(tokens.get(removed * 2), String.join(".", Arrays.copyOfRange(after, 0, added + 1)));
        for (int i = removed + 1; i < before.length; i++) {
            edit(tokens.get(i * 2), after[i + added - removed]);
        }
    }

    private List<Token> tokens(int start, int end, boolean documentation) {
        var tokens = locator.tokens(start, end, documentation);
        if (tokens.isEmpty() && !documentation) {
            throw failure(start, "Cannot locate source name");
        }
        return tokens;
    }

    private void edit(Token token, String replacement) {
        if (!token.text().equals(replacement)) {
            var edit = new SourceEdits.Edit(token.end(), locator.replacement(token, replacement));
            var previous = edits.putIfAbsent(token.start(), edit);
            if (previous != null && !previous.equals(edit)) {
                throw failure(token.start(), "Conflicting package edits");
            }
        }
    }

    private int start(Tree tree) {
        return (int)positions.getStartPosition(unit, tree);
    }

    private int end(Tree tree) {
        return (int)positions.getEndPosition(unit, tree);
    }

    private IllegalStateException failure(int position, String message) {
        var lines = unit.getLineMap();
        String location =
            position < 0 ? "" : ":" + lines.getLineNumber(position) + ":" + lines.getColumnNumber(position);
        return new IllegalStateException(source.getName() + location + ": " + message);
    }

    record Plan(SourceInput source, TreeMap<Integer, SourceEdits.Edit> edits, Map<Integer, Shortening> shortenings,
        Set<String> singleImports, int importPosition) {
        SourceEdits render(Set<Integer> shortenedEnds) {
            var replacements = new TreeMap<>(edits);
            var addedImports = new TreeSet<String>();
            for (int end : shortenedEnds) {
                var shortening = shortenings.get(end);
                for (var token : shortening.prefix()) {
                    replacements.put(token.start(), new SourceEdits.Edit(token.end(), ""));
                }
                if (!singleImports.contains(shortening.canonicalName())) {
                    addedImports.add(shortening.canonicalName());
                }
            }
            if (!addedImports.isEmpty()) {
                var imports = new StringBuilder(" ");
                for (String name : addedImports) {
                    imports.append("import ").append(name).append("; ");
                }
                replacements.put(importPosition, new SourceEdits.Edit(importPosition, imports.toString()));
            }
            return new SourceEdits(source, replacements);
        }
    }

    private record Shortening(List<Token> prefix, String canonicalName) {
    }

}
