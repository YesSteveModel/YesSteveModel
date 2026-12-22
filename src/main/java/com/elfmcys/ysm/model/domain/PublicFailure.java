package com.elfmcys.ysm.model.domain;

import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.diagnostics.TraceText;
import com.elfmcys.ysm.natives.NativeShaderValidator;
import java.nio.file.FileSystemException;

/** Failure categories suitable for a publication, without host exception text. */
public final class PublicFailure {
    private PublicFailure() {}

    public static String summary(Throwable failure) {
        for (var cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof com.elfmcys.ysm.model.catalog.source.ModelSelector.Failure address)
                return new com.elfmcys.ysm.model.catalog.source.ModelSelector.Result(address.status(), null).message();
            if (cause instanceof AssetLoadException asset
                && asset.getCause() instanceof NativeShaderValidator.Rejected rejected) {
                var request = rejected.request;
                var path = rejected.line > 0 ? request.sourcePath(rejected.stage.ordinal()) : null;
                return "Invalid shader " + TraceText.field(request.target(), 256) + "/"
                    + TraceText.field(request.effect(), 256) + " " + request.passName() + " " + rejected.stage
                    + (path == null ? "" : " " + TraceText.field(path, 2048) + ":" + rejected.line);
            }
            if (cause instanceof AssetLoadException asset)
                return asset.reason() == AssetLoadException.Reason.ACCESS ? "Source is inaccessible"
                    : "Content validation failed";
            if (cause instanceof FileSystemException || cause instanceof SecurityException
                || cause instanceof com.elfmcys.ysm.model.catalog.source.CatalogInfrastructureException)
                return "Source is inaccessible";
            if (cause.getCause() == cause)
                break;
        }
        return "Content validation failed";
    }
}
