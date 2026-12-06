package com.elfmcys.ysm.model.resource.client.asset;

import com.elfmcys.ysm.natives.image.ImageInput;
import java.util.Objects;

/** A validated image or the current server's successful empty preview result. */
public sealed interface PreviewResult permits PreviewResult.Data, PreviewResult.Absent, PreviewResult.Discarded {
    enum Discarded implements PreviewResult {
        INSTANCE
    }

    record Data(ImageInput image) implements PreviewResult {
        public Data {
            Objects.requireNonNull(image, "image");
        }
    }

    record Absent(java.util.function.BooleanSupplier current) implements PreviewResult {
        public static final Absent INSTANCE = new Absent(() -> true);
    }
}
