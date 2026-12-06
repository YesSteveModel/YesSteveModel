package com.elfmcys.ysm.model.resource.client.asset;

import com.elfmcys.ysm.natives.image.ImageInput;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** A new use must pass authority independently of its content proof. */
public final class ImageRequest {
    @FunctionalInterface
    interface Load {
        /** Returns null while pending. Only the page owner reads the slot. */
        PreviewResult poll();
    }

    private final Function<ImageInput, ImageIdentity> identity;
    private final BooleanSupplier allowed;
    private final Predicate<ImageInput> current;
    private final Supplier<Load> acquisition;

    private final Runnable onDisplay;

    ImageRequest(Function<ImageInput, ImageIdentity> identity, BooleanSupplier allowed, Predicate<ImageInput> current,
        Supplier<Load> acquisition) {
        this(identity, allowed, current, acquisition, () -> {
        });
    }

    ImageRequest(Function<ImageInput, ImageIdentity> identity, BooleanSupplier allowed, Predicate<ImageInput> current,
        Supplier<Load> acquisition, Runnable onDisplay) {
        this.onDisplay = onDisplay;
        this.identity = identity;
        this.allowed = allowed;
        this.current = current;
        this.acquisition = acquisition;
    }

    public ImageIdentity identity() {
        return identity.apply(null);
    }

    ImageIdentity identity(ImageInput source) {
        return identity.apply(source);
    }

    void displayed() {
        onDisplay.run();
    }

    public boolean allowed() {
        return allowed.getAsBoolean();
    }

    boolean current(ImageInput source) {
        return allowed() && current.test(source);
    }

    Load acquire() {
        if (!allowed())
            return () -> PreviewResult.Discarded.INSTANCE;
        return acquisition.get();
    }
}
