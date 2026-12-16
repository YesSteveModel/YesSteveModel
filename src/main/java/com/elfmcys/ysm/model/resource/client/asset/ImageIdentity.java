package com.elfmcys.ysm.model.resource.client.asset;

import java.util.List;

/** Resource-issued content proof. Presentation code cannot construct or inspect its key. */
public final class ImageIdentity {
    private final List<?> key;

    // An identical image may be published under a different path without invalidating its pixels.
    private final String modelPath;

    ImageIdentity(Object... parts) {
        this(null, List.of(parts));
    }

    private ImageIdentity(String modelPath, List<?> key) {
        this.modelPath = modelPath;
        this.key = key;
    }

    static ImageIdentity model(String modelPath, Object... parts) {
        return new ImageIdentity(modelPath, List.of(parts));
    }

    static String describe(String modelPath, ModelAssetSelector selector) {
        if (selector instanceof ModelAssetSelector.ModelPresentation image)
            return modelPath + " / " + image.asset().name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ') + "["
                + image.index() + "]";
        return modelPath + " / preview";
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof ImageIdentity identity && key.equals(identity.key);
    }

    @Override
    public int hashCode() {
        return key.hashCode();
    }

    @Override
    public String toString() {
        return modelPath == null ? key.get(0).toString() : describe(modelPath, (ModelAssetSelector)key.get(1));
    }
}
