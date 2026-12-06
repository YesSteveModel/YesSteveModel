package com.elfmcys.ysm.model.resource.client.preview;

import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.storage.PreviewStorage;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.*;

/** Observes local generation admission at the render-target seam. */
public final class PreviewGenerationProbe {
    private final IllegalStateException stop = new IllegalStateException("Generation target requested");
    private ModelContent requested;

    public ClientPreviewGenerator generator(PreviewStorage storage, Executor workers) {
        return new ClientPreviewGenerator(content -> {
            assertNull(requested);
            requested = content;
            throw stop;
        }, (request, lease) -> fail("The probe must stop before rendering"),
            pixels -> fail("The probe must stop before encoding"), Runnable::run, workers, storage,
            export -> fail("The probe must stop before exporting"), 1);
    }

    public void assertRequested(ModelContent content, Throwable pageFailure) {
        assertNotNull(requested);
        assertEquals(content.representation().identity(), requested.representation().identity());
        assertSame(stop, pageFailure);
    }
}
