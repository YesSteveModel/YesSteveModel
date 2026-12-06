package com.elfmcys.ysm.model.resource.client.preview;

import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.storage.PreviewStore;

import java.io.IOException;
import java.nio.file.Path;

/** Integrated export ownership and worker admission needed by preview generation. */
public interface PreviewExport {
    void requireActive();

    boolean beginWorker();

    void endWorker();

    Prepared prepare() throws Exception;

    interface Prepared {
        ModelContent content();

        Path completed();

        Path finish(PreviewStore.EncodedPreview generated) throws IOException;

        Throwable closeOwned(Throwable failure);
    }
}
