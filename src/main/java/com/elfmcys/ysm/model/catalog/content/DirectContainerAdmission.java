package com.elfmcys.ysm.model.catalog.content;

import com.elfmcys.ysm.format.schema.model.ModelFileConstant;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.storage.DirectContainerIndex;
import com.elfmcys.ysm.proto.mixel.manifest.info.PreviewSource;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import org.jetbrains.annotations.Nullable;

/** Requires the preview declaration; payload integrity belongs to the later image read. */
public final class DirectContainerAdmission {
    private DirectContainerAdmission() {}

    public static ManagedContainer open(DirectContainerIndex index, Path file, CatalogLocation location,
        @Nullable ManagedContainer reusable) throws IOException {
        var admission = ManagedContainer.openDirect(file, location, reusable, index);
        var content = admission.content();
        if (admission.validated())
            return content;
        try {
            requireEmbeddedPreview(content);
            index.publish(content.representation().containerId(),
                content.representation().metadataPrefix().orElseThrow());
            return content;
        } catch (IOException | RuntimeException | Error failure) {
            content.representation().close();
            throw failure;
        }
    }

    public static void requireEmbeddedPreview(ModelContent content) throws IOException {
        Objects.requireNonNull(content, "content");
        var view = content.modelFile();
        if (view.getThumbnailPreviewSource() == PreviewSource.UNSPECIFIED) {
            throw new IOException("Direct model container has no embedded preview");
        }
        var chunk = view.getFileView().getAssetView().getChunkInfo(ModelFileConstant.THUMB_BUTTON_CHUNK_NAME);
        if (chunk == null) {
            throw new IOException("Direct model container preview is unavailable");
        }
    }
}
