package com.elfmcys.ysm.util;

import java.nio.file.attribute.BasicFileAttributes;

/** A best-effort replacement observation; a provider need not expose a stable file key. */
record FileIdentity(Object fileKey, boolean directory) {
    static FileIdentity observe(BasicFileAttributes attributes) {
        return new FileIdentity(attributes.fileKey(), attributes.isDirectory());
    }
}
