package com.elfmcys.ysm.util;

import com.elfmcys.ysm.diagnostics.TraceCategory;
import com.elfmcys.ysm.diagnostics.RuntimeTrace;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.junit.jupiter.api.Test;

import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ResourceDiagnosticsTest {
    @Test
    void distinguishesEqualOwnersAndUpdatesOneIdentity() {
        var registry = new ResourceDiagnostics.Registry();
        var first = new String("equal");
        var second = new String("equal");
        registry.track(ResourceDiagnostics.Kind.GEO, first, "first");
        registry.track(ResourceDiagnostics.Kind.GEO, second, "second");
        registry.track(ResourceDiagnostics.Kind.GEO, first, "updated");
        assertEquals(2, registry.snapshot(ResourceDiagnostics.Kind.GEO).size());
        assertEquals("updated", registry.untrack(ResourceDiagnostics.Kind.GEO, first));
        assertEquals(1, registry.snapshot(ResourceDiagnostics.Kind.GEO).size());
        assertEquals("second", registry.untrack(ResourceDiagnostics.Kind.GEO, second));
        assertTrue(registry.snapshot(ResourceDiagnostics.Kind.GEO).isEmpty());
        Reference.reachabilityFence(first);
        Reference.reachabilityFence(second);
    }

    @Test
    void explicitDumpObservesLiveObjectsWhileResourceTraceIsOff() {
        var logger = (Logger)LogManager.getLogger("ysm");
        var previousLevel = logger.getLevel();
        logger.setLevel(Level.INFO);
        var capture = new Capture();
        capture.start();
        logger.addAppender(capture);
        var trace = RuntimeTrace.client();
        var previous = trace.setting(TraceCategory.RESOURCE);
        var owner = new Object();
        try {
            trace.set(TraceCategory.RESOURCE, false);
            ResourceDiagnostics.track(ResourceDiagnostics.Kind.GEO, owner, "known geometry");
            ResourceDiagnostics.dump(ResourceDiagnostics.Kind.GEO);
            assertTrue(capture.messages.stream().anyMatch(message -> message.contains("known geometry")));
            ResourceDiagnostics.untrack(ResourceDiagnostics.Kind.GEO, owner);
            capture.messages.clear();
            ResourceDiagnostics.dump(ResourceDiagnostics.Kind.GEO);
            assertFalse(capture.messages.stream().anyMatch(message -> message.contains("known geometry")));
        } finally {
            trace.set(TraceCategory.RESOURCE, previous);
            ResourceDiagnostics.untrack(ResourceDiagnostics.Kind.GEO, owner);
            logger.removeAppender(capture);
            logger.setLevel(previousLevel);
            capture.stop();
        }
    }

    private static final class Capture extends AbstractAppender {
        private final List<String> messages = new ArrayList<>();

        private Capture() {
            super("resource-diagnostics-test", null, null, true);
        }

        @Override
        public void append(LogEvent event) {
            messages.add(event.getMessage().getFormattedMessage());
        }
    }
}
