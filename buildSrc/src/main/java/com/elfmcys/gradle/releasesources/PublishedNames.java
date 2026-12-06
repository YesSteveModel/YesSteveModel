package com.elfmcys.gradle.releasesources;

import com.elfmcys.gradle.releasesources.ClassInventory.ClassEntry;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.Tree;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class PublishedNames {
    private final Map<String, String> types = new HashMap<>();
    private final Map<String, Set<String>> packages = new HashMap<>();

    PublishedNames(List<ClassEntry> classes) {
        for (var entry : classes) {
            String original = packageOf(entry.originalBinaryName());
            String published = packageOf(entry.publishedBinaryName());
            types.put(entry.originalBinaryName(), entry.publishedBinaryName());
            packages.computeIfAbsent(original, ignored -> new HashSet<>()).add(published);
        }
    }

    String packageOfType(String original) {
        return packageOf(binaryName(original));
    }

    String binaryName(String original) {
        return types.getOrDefault(original, original);
    }

    String publishedPackage(String original) {
        var targets = targetsOfPackage(original);
        return targets.size() == 1 ? targets.iterator().next() : original;
    }

    Set<String> targetsOfPackage(String name) {
        return packages.getOrDefault(name, Set.of(name));
    }

    boolean affectedName(String qualifiedName) {
        for (int end = qualifiedName.length(); end >= 0; end = qualifiedName.lastIndexOf('.', end - 1)) {
            String prefix = qualifiedName.substring(0, end);
            if (!targetsOfPackage(prefix).equals(Set.of(prefix))) {
                return true;
            }
        }
        return false;
    }

    static String packageOf(String binaryName) {
        int dot = binaryName.lastIndexOf('.');
        return dot < 0 ? "" : binaryName.substring(0, dot);
    }

    static String qualifiedName(Tree tree) {
        if (tree instanceof IdentifierTree name) {
            return name.getName().toString();
        }
        var selection = (MemberSelectTree)tree;
        return qualifiedName(selection.getExpression()) + "." + selection.getIdentifier();
    }
}
