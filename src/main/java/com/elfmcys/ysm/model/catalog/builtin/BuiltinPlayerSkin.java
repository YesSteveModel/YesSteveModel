package com.elfmcys.ysm.model.catalog.builtin;

import com.elfmcys.ysm.model.domain.CatalogRoot;
import org.jetbrains.annotations.Nullable;

/** The same two placeholders need dynamic geometry at bake time and the host skin at draw time. */
public enum BuiltinPlayerSkin {
    STEVE("misc/2_steve"), ALEX("misc/1_alex");

    private final String path;

    BuiltinPlayerSkin(String path) {
        this.path = CatalogRoot.BUILTIN.prefix() + path;
    }

    public static @Nullable BuiltinPlayerSkin select(String path) {
        if (STEVE.path.equals(path))
            return STEVE;
        if (ALEX.path.equals(path))
            return ALEX;
        return null;
    }
}
