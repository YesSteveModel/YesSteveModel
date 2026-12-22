package com.elfmcys.ysm.model.resource.client.render;

/**
 * Borrowed under the target pin or a live host mapping. Resolve on the render thread before drawing. Zero means that
 * publication was replaced or reloaded after capture.
 */
@FunctionalInterface
public interface BaseTexture {
    int id();

    /** A host skin can be replaced or released before stage A. Reading its publication never allocates a GL name. */
    interface Host {
        int ysm$textureName();

        long ysm$textureRevision();
    }
}
