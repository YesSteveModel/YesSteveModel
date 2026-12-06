package com.elfmcys.gradle.releasesources;

import org.gradle.api.tasks.Input;
import java.util.List;

public record RelocationRule(String sourcePackage, String targetPackage) {
    @Input
    public String getSourcePackage() {
        return sourcePackage;
    }

    @Input
    public String getTargetPackage() {
        return targetPackage;
    }

    static String relocate(String internalName, List<RelocationRule> rules) {
        // Shadow's unfiltered relocators match a path prefix, even within a package segment.
        for (var rule : rules) {
            String prefix = rule.sourcePackage.replace('.', '/');
            if (internalName.startsWith(prefix)) {
                return rule.targetPackage.replace('.', '/') + internalName.substring(prefix.length());
            }
        }
        return internalName;
    }
}
