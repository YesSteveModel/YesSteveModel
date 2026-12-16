package com.elfmcys.ysm.model.session.client;

import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.ModelFileIdentity;
import java.io.IOException;
import java.util.Optional;

/** Each successful probe or admission transfers an independently owned representation. */
public interface RemoteMetadataStore {
    Optional<? extends ModelContent> probeMetadata(ModelFileIdentity identity, String modelPath) throws IOException;

    ModelContent commitMetadataPrefix(ModelFileIdentity identity, UniBuffer metadataPrefix, String modelPath)
        throws IOException;
}
