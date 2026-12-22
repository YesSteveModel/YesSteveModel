package com.elfmcys.ysm.model.domain;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.format.parser.RawSourceFailure;
import com.elfmcys.ysm.format.schema.model.TextureDimensions;
import com.elfmcys.ysm.natives.legacy.LegacyModelImportException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Instant;
import java.util.Objects;

/** The command may display source, member and message. Detail contains private host diagnostics. */
public record ModelScanError(Instant occurredAt, CatalogRootKind rootKind, String source, Category category,
    String code, String message, String detail, String member) {
    public ModelScanError(Instant occurredAt, CatalogRootKind rootKind, String source, String message, String detail) {
        this(occurredAt, rootKind, source, Category.MODEL_SOURCE, "UNCLASSIFIED", message, detail, "");
    }

    public ModelScanError {
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(rootKind, "rootKind");
        source = Objects.requireNonNullElse(source, "");
        Objects.requireNonNull(category, "category");
        code = Objects.requireNonNullElse(code, "UNCLASSIFIED");
        message = Objects.requireNonNullElse(message, "Unknown model scan error");
        detail = Objects.requireNonNullElse(detail, "");
        member = Objects.requireNonNullElse(member, "");
    }

    public static ModelScanError from(CatalogRootKind rootKind, String source, Throwable error) {
        try {
            YesSteveModel.LOGGER.error("Model source failed location={}", source, error);
        } catch (RuntimeException | java.io.IOError | LinkageError | AssertionError ignored) {
            // Host logging is independent of the scan result.
        }
        return new ModelScanError(Instant.now(), rootKind, source, summary(error), privateDetail(error));
    }

    public static ModelScanError raw(CatalogLocation location, Throwable error) {
        // A manifest adapter can wrap an image or another asset. Prefer the innermost member.
        RawSourceFailure source = null;
        for (var cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof RawSourceFailure raw)
                source = raw;
        }
        var detail = source == null ? error.getMessage() : source.getMessage();
        return new ModelScanError(Instant.now(), location.rootKind(), location.value(), Category.MODEL_SOURCE,
            "RAW_MODEL", summary(error), Objects.requireNonNullElse(detail, error.getClass().getSimpleName()),
            source == null ? "" : ModelScanReport.publicMember(source.member()));
    }

    private static String summary(Throwable error) {
        for (var cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof TextureDimensions.Invalid dimensions)
                return dimensions.getMessage();
            if (cause instanceof LegacyModelImportException legacy && legacy.textureDiagnostic() != null)
                return legacy.textureDiagnostic();
            if (cause.getCause() == cause)
                break;
        }
        return PublicFailure.summary(error);
    }

    private static String privateDetail(Throwable error) {
        try {
            var text = new StringWriter();
            error.printStackTrace(new PrintWriter(text));
            return text.toString();
        } catch (RuntimeException | java.io.IOError | LinkageError | AssertionError ignored) {
            return error.getClass().getSimpleName();
        }
    }

    public static ModelScanError infrastructure(CatalogRootKind rootKind, String source, String code, Throwable error) {
        try {
            YesSteveModel.LOGGER.error("Model infrastructure failed location={} code={}", source, code, error);
        } catch (RuntimeException | java.io.IOError | LinkageError | AssertionError ignored) {
            // Infrastructure classification must survive a broken host logger.
        }
        return new ModelScanError(Instant.now(), rootKind, source, Category.INFRASTRUCTURE, code,
            "Source is inaccessible", privateDetail(error), "");
    }

    public static ModelScanError conflict(CatalogRootKind rootKind, String source) {
        return new ModelScanError(Instant.now(), rootKind, source, Category.CONFLICT, "DUPLICATE_IDENTITY",
            "Duplicate model identity", "", "");
    }

    public enum Category {
        MODEL_SOURCE, MODEL_PACK, CONFLICT, CACHE_HINT, INFRASTRUCTURE
    }
}
