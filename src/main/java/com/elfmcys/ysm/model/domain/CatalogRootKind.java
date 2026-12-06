package com.elfmcys.ysm.model.domain;

/** Scanner namespace; it carries no authorization. */
public enum CatalogRootKind {
    BUILTIN("builtin"), MODELS("models");

    private final String namespace;

    CatalogRootKind(String namespace) {
        this.namespace = namespace;
    }

    public String namespace() {
        return namespace;
    }
}
