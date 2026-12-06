package com.elfmcys.ysm.model.catalog;

import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.CapturedModel;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.parser.RawCompileResult;
import com.elfmcys.ysm.format.parser.RawModelDiagnostic;
import com.elfmcys.ysm.format.schema.model.ModelOriginVersion;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.format.vfs.VirtualFileSystem;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.ModelHashing;
import com.elfmcys.ysm.natives.NativeArchive;
import com.elfmcys.ysm.util.DirectoryAccess;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;

/**
 * Converts stable raw inputs or independently owned captures into a staged current container.
 *
 * <p>
 * Execution: capture and conversion perform synchronous I/O. A capture must remain open and be exclusively available to
 * its compilation; the caller owns the output directory and staging lifetime.
 *
 * <p>
 * Seam: implements [frozen conversion](docs/architecture/asset-pipeline/overview.md#冻结输入与单向转换); storage revalidation
 * and publication remain with the receiving owner.
 */
public final class RawModelImporter {
    private final DefaultAnimationFilter defaultAnimations;

    public RawModelImporter(DefaultAnimationFilter defaultAnimations) {
        this.defaultAnimations = Objects.requireNonNull(defaultAnimations, "defaultAnimations");
    }

    /** Returns an independently owned capture after closing this call's directory or archive handle. */
    public CapturedModel capture(Path source) {
        if (Files.isDirectory(source)) {
            try (var vfs = new Directory(source)) {
                return ModelParser.capture(vfs);
            }
        }
        try (var vfs = NativeArchive.open(source.toString())) {
            return ModelParser.capture(vfs);
        }
    }

    /**
     * Writes a fresh staging entry in the admitted physical output directory.
     *
     * <p>
     * Ensures: normal return transfers ownership of the completed staging entry to the caller for publication.
     *
     * <p>
     * Failure: closes the channel and attempts to remove only this call's identified entry. Throws
     * {@link UncheckedIOException} for I/O failures and retains cleanup failures as suppressed exceptions.
     */
    public RawCompileResult convert(CapturedModel captured, Path outputDirectory) {
        Objects.requireNonNull(captured, "captured");
        var name = ModelHashing.blake3(captured.modelId().bytes()) + "-" + UUID.randomUUID() + ".mxc";
        try {
            var output = DirectoryAccess.createFile(outputDirectory, name);
            try (output) {
                var compiled = ModelParser.compile(captured.data().asVirtualFileSystem(), output.channel(),
                    output.path(), defaultAnimations, captured.originVer());
                verifyCapture(captured, compiled);
                return compiled;
            } catch (IOException | RuntimeException | Error failure) {
                try {
                    output.parent().delete(name, output.identity());
                } catch (IOException | RuntimeException cleanup) {
                    failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    /** Borrows caller-owned short staging without creating an intermediate cache file. */
    public RawCompileResult convert(CapturedModel captured, AtomicSharedCache.Staging output) {
        var compiled = ModelParser.compile(captured.data().asVirtualFileSystem(), output.file(), output.path(),
            defaultAnimations, captured.originVer());
        verifyCapture(captured, compiled);
        return compiled;
    }

    /** Borrows a stable VFS until the synchronous parse completes; no capture or preliminary parse occurs. */
    public RawCompileResult convert(VirtualFileSystem source, AtomicSharedCache.Staging output) {
        return ModelParser.compile(source, output.file(), output.path(), defaultAnimations,
            ModelOriginVersion.CURRENT_RELEASE);
    }

    private static void verifyCapture(CapturedModel captured, RawCompileResult compiled) {
        if (!captured.modelId().equals(compiled.modelHash())) {
            throw new IllegalStateException("Captured and compiled model identities do not match");
        }
        // Capture freezes source bytes. Syntax is checked once when the frozen input is compiled.
        if (!captured.diagnostics().equals(compiled.diagnostics())
            && !captured.diagnostics().equals(compiled.diagnostics().stream()
                .filter(diagnostic -> diagnostic.kind() != RawModelDiagnostic.Kind.MOLANG_SYNTAX_DEGRADED).toList())) {
            throw new IllegalStateException("Captured and compiled source scan diagnostics do not match");
        }
    }

}
