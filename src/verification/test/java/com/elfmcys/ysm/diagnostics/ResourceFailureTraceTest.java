package com.elfmcys.ysm.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;

class ResourceFailureTraceTest {
    @Test
    void resourceLogPreservesCauseWithoutRepeatingWrappersOrBreakingLines() {
        try (var log = new TraceTestScope()) {
            log.client().set(TraceCategory.RESOURCE, true);
            var malformed = new IOException("bone root\nmissing parent");
            var wrapper = new IOException("Invalid geometry", new IOException("Invalid geometry", malformed));
            log.client().context().error(TraceCategory.RESOURCE, "sample.ysm / arm", new CompletionException(wrapper));
            assertEquals(1, log.events().size());
            assertTrue(log.events().get(0).getMessage().getFormattedMessage()
                .endsWith("sample.ysm / arm Invalid geometry / bone root\\nmissing parent"));
        }
    }

    @Test
    void disabledResourceTraceDropsPreparationFailuresButAdmitsInstallationErrors() {
        try (var log = new TraceTestScope()) {
            var trace = log.client().context();
            var failure = new IOException("missing");
            trace.error(TraceCategory.RESOURCE, "prepare", failure);
            trace.error(TraceCategory.ENTITY, "installation sample.ysm", failure);
            log.flush();
            assertEquals(1, log.events().size());
            assertTrue(log.events().get(0).getMessage().getFormattedMessage().contains("installation sample.ysm"));
        }
    }

    @Test
    void syncFailureSampleIncludesTheModelAndTheUnderlyingReason() {
        try (var log = new TraceTestScope()) {
            var failure = new IOException("bad function", new IOException("missing argument"));
            SyncTrace.failed(log.client().context(), "animals/fox.ysm", "player", "on_sync", failure, true);
            log.flush();
            assertEquals(1, log.events().size());
            assertTrue(log.events().get(0).getMessage().getFormattedMessage()
                .contains("animals/fox.ysm / player / on_sync bad function / missing argument"));
        }
    }

    @Test
    void verboseWrapperLeavesRoomForNativeFailure() {
        var text = new StringBuilder();
        TraceText.appendFailure(text, new IOException("\u2603".repeat(5000), new IOException("bad parent")), 512);
        assertTrue(text.toString().endsWith(" / bad parent"));
        assertTrue(text.toString().getBytes(StandardCharsets.UTF_8).length <= 512);
    }
}
