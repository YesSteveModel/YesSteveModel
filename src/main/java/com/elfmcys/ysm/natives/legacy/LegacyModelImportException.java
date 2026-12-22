package com.elfmcys.ysm.natives.legacy;

import org.jetbrains.annotations.Nullable;

/** Stable disposition for one failed legacy import operation. */
public final class LegacyModelImportException extends RuntimeException {
    private final int statusCode;
    private final @Nullable String textureDiagnostic;

    LegacyModelImportException(NativeLegacyStatus status, String diagnostic) {
        this(status, diagnostic, null);
    }

    LegacyModelImportException(NativeLegacyStatus status, String diagnostic, Throwable cause) {
        super(status.name() + (diagnostic == null || diagnostic.isBlank() ? "" : ": " + diagnostic), cause);
        statusCode = status.code();
        // Only archive ordinals and dimensions are suitable for a public scan report.
        textureDiagnostic =
            (status == NativeLegacyStatus.RESOURCE_LIMIT || status == NativeLegacyStatus.INVALID_CONTENT)
                && diagnostic != null
                && diagnostic.matches("(player/textures|vehicles|projectiles)\\[\\d+]/image\\[\\d+] "
                    + "\\d+x\\d+ outside 1\\.\\.16384 per side or 16777216 pixels") ? diagnostic : null;
    }

    public @Nullable String textureDiagnostic() {
        return textureDiagnostic;
    }

    public int statusCode() {
        return statusCode;
    }

    public static LegacyModelImportException publicationFailure(String diagnostic, Throwable cause) {
        return new LegacyModelImportException(NativeLegacyStatus.PUBLICATION_FAILED, diagnostic, cause);
    }
}
