package com.elfmcys.gradle.releasesources;

import com.sun.source.doctree.ReferenceTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.PackageTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.DocTreePath;
import com.sun.source.util.DocTreePathScanner;
import com.sun.source.util.DocTrees;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import javax.lang.model.element.Element;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.PackageElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.TypeParameterElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;

/**
 * Captures javac's selected declarations as identities that survive a second compiler invocation.
 */
final class SourceBindings extends TreePathScanner<Void, Void> {
    private final DocTrees trees;
    private final Elements elements;
    private final Types types;
    private final UnaryOperator<String> binaryName;
    private final UnaryOperator<String> packageName;
    private final Set<Key> wanted;
    private final SourceTokens tokens;
    private final Map<Key, Site> sites = new LinkedHashMap<>();

    SourceBindings(DocTrees trees, Elements elements, Types types, UnaryOperator<String> binaryName,
        UnaryOperator<String> packageName, Set<Key> wanted, SourceTokens tokens) {
        this.trees = trees;
        this.elements = elements;
        this.types = types;
        this.binaryName = binaryName;
        this.packageName = packageName;
        this.wanted = wanted;
        this.tokens = tokens;
    }

    Map<Key, Site> read(CompilationUnitTree unit) {
        scan(unit, null);
        return sites;
    }

    @Override
    public Void visitIdentifier(IdentifierTree node, Void unused) {
        readName(node, Kind.NAME, null);
        return super.visitIdentifier(node, unused);
    }

    @Override
    public Void visitMemberSelect(MemberSelectTree node, Void unused) {
        readName(node, Kind.NAME, node.getExpression());
        return super.visitMemberSelect(node, unused);
    }

    @Override
    public Void visitMemberReference(MemberReferenceTree node, Void unused) {
        readName(node, Kind.METHOD_REFERENCE, node.getQualifierExpression());
        return super.visitMemberReference(node, unused);
    }

    @Override
    public Void visitNewClass(NewClassTree node, Void unused) {
        readName(node, Kind.CONSTRUCTOR, node.getEnclosingExpression());
        return super.visitNewClass(node, unused);
    }

    private void readName(Tree node, Kind kind, Tree qualifier) {
        var path = getCurrentPath();
        var unit = path.getCompilationUnit();
        var positions = trees.getSourcePositions();
        var key = new Key((int)positions.getEndPosition(unit, node), kind);
        if (wants(key)) {
            var element = trees.getElement(path);
            if (!(element instanceof PackageElement)) {
                var receiver = element instanceof ExecutableElement || element instanceof VariableElement
                    ? qualifierKind(path, qualifier) : Qualifier.NONE;
                put(key, (int)positions.getStartPosition(unit, node), element, receiver);
            }
        }
    }

    private Qualifier qualifierKind(TreePath path, Tree tree) {
        if (tree == null) {
            return Qualifier.NONE;
        }
        return switch (tree.getKind()) {
            case ARRAY_TYPE, PARAMETERIZED_TYPE, ANNOTATED_TYPE, PRIMITIVE_TYPE -> Qualifier.TYPE;
            default ->
                trees.getElement(new TreePath(path, tree)) instanceof TypeElement ? Qualifier.TYPE : Qualifier.VALUE;
        };
    }

    @Override
    public Void visitPackage(PackageTree node, Void unused) {
        readDoc();
        return super.visitPackage(node, unused);
    }

    @Override
    public Void visitClass(ClassTree node, Void unused) {
        readName(node, Kind.DECLARATION, null);
        readDoc();
        return super.visitClass(node, unused);
    }

    @Override
    public Void visitMethod(MethodTree node, Void unused) {
        readDoc();
        return super.visitMethod(node, unused);
    }

    @Override
    public Void visitVariable(VariableTree node, Void unused) {
        readDoc();
        return super.visitVariable(node, unused);
    }

    private void readDoc() {
        var path = getCurrentPath();
        var comment = trees.getDocCommentTree(path);
        if (comment == null) {
            return;
        }
        var unit = path.getCompilationUnit();
        var positions = trees.getSourcePositions();
        new DocTreePathScanner<Void, Void>() {
            @Override
            public Void visitReference(ReferenceTree reference, Void unused) {
                int end = (int)positions.getEndPosition(unit, comment, reference);
                var key = new Key(tokens.docEnd(end), Kind.DOCUMENTATION);
                if (wants(key)) {
                    put(key, (int)positions.getStartPosition(unit, comment, reference),
                        trees.getElement(getCurrentPath()), Qualifier.NONE);
                }
                return null;
            }
        }.scan(new DocTreePath(path, comment), null);
    }

    private boolean wants(Key key) {
        return key.end() >= 0 && (wanted == null || wanted.contains(key));
    }

    private void put(Key key, int start, Element element, Qualifier qualifier) {
        if (start >= 0 && element != null && element.asType().getKind() != TypeKind.ERROR) {
            String identity = identity(element);
            if (identity != null) {
                sites.put(key, new Site(start, new Binding(identity, qualifier)));
            }
        }
    }

    private String identity(Element element) {
        if (element instanceof TypeElement type) {
            return "type " + binary(type);
        }
        if (element instanceof ExecutableElement method) {
            var owner = (TypeElement)method.getEnclosingElement();
            var descriptor = new StringBuilder("(");
            for (var parameter : method.getParameters()) {
                descriptor.append(descriptor(parameter.asType()));
            }
            descriptor.append(')').append(descriptor(method.getReturnType()));
            String kind = method.getModifiers().contains(Modifier.STATIC) ? "static " : "";
            return kind + binary(owner) + "." + method.getSimpleName() + descriptor;
        }
        if (element instanceof VariableElement variable) {
            var owner = variable.getEnclosingElement();
            String prefix = owner instanceof TypeElement type ? binary(type) + "." : "";
            String kind = variable.getModifiers().contains(Modifier.STATIC) ? "static " : "";
            return kind + variable.getKind() + " " + prefix + variable.getSimpleName() + ":"
                + descriptor(variable.asType());
        }
        if (element instanceof TypeParameterElement parameter) {
            return "type parameter " + parameter.getSimpleName() + ":" + descriptor(parameter.asType());
        }
        if (element instanceof PackageElement pkg) {
            return "package " + packageName.apply(pkg.getQualifiedName().toString());
        }
        return null;
    }

    private String binary(TypeElement type) {
        return binaryName.apply(elements.getBinaryName(type).toString());
    }

    private String descriptor(TypeMirror type) {
        TypeMirror erased = types.erasure(type);
        return switch (erased.getKind()) {
            case ARRAY -> "[" + descriptor(((ArrayType)erased).getComponentType());
            case DECLARED, ERROR ->
                "L" + binary((TypeElement)((DeclaredType)erased).asElement()).replace('.', '/') + ";";
            case BOOLEAN -> "Z";
            case BYTE -> "B";
            case SHORT -> "S";
            case INT -> "I";
            case LONG -> "J";
            case CHAR -> "C";
            case FLOAT -> "F";
            case DOUBLE -> "D";
            case VOID -> "V";
            // Incompletely attributed input can reach this scanner before javac's diagnostics are reported.
            default -> erased.toString();
        };
    }

    enum Kind {
        NAME, DECLARATION, METHOD_REFERENCE, CONSTRUCTOR, DOCUMENTATION
    }

    private enum Qualifier {
        TYPE, VALUE, NONE
    }

    record Key(int end, Kind kind) {
        Key after(SourceEdits edits) {
            // The end of a name survives even when its tree changes from a select to an identifier.
            return new Key(edits.targetPosition(end), kind);
        }
    }

    record Site(int start, Binding binding) {
        boolean matches(Site candidate) {
            return candidate != null && binding.equals(candidate.binding);
        }

        String describe() {
            return binding.qualifier() == Qualifier.NONE ? binding.identity()
                : binding.identity() + " (" + binding.qualifier() + " qualifier)";
        }
    }

    private record Binding(String identity, Qualifier qualifier) {
    }
}
