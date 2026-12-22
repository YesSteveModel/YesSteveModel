package com.elfmcys.ysm.client.renderer.effects;

import com.elfmcys.ysm.util.Closeable;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FrameReferencesTest {
    @Test
    void onlyIdenticalPublicationsShareAReferenceAndEachPlanIsConsumedOnce() {
        var order = new ArrayList<String>();
        var local = new String("body");
        var other = new String("body");
        var version = new Object();
        var held = new FrameReferences<Closeable>();
        try (held) {
            assertFalse(held.retain(local, () -> null));
            assertTrue(held.retain(local, () -> () -> order.add("local")));
            assertTrue(held.retain(local, () -> fail("Already retained")));
            assertTrue(held.retain(other, () -> () -> order.add("other")));
            Closeable plan = () -> order.add("plan");
            held.throughHand(local, version, plan);
            assertEquals(List.of("other"), order);
            assertSame(plan, held.claim(version));
            assertNull(held.claim(version));
        }
        held.close();
        assertEquals(List.of("other", "plan", "local"), order);
    }

    @Test
    void skippedOrReplacedWindowClosesWithoutRetry() {
        for (boolean skipped : new boolean[] {false, true}) {
            var order = new ArrayList<String>();
            var target = new Object();
            var version = new String("same");
            try (var held = new FrameReferences<Closeable>()) {
                assertTrue(held.retain(target, () -> () -> order.add("local")));
                held.throughHand(target, version, () -> order.add("plan"));
                if (!skipped) {
                    assertNull(held.claim(new String("same")));
                    assertNull(held.claim(version));
                }
            }
            assertEquals(List.of("plan", "local"), order);
        }
    }

    @Test
    void cleanupFailureCannotOrphanThePlanOrOtherTargets() {
        var a = new IllegalStateException("early");
        var b = new IllegalStateException("late");
        var order = new ArrayList<String>();
        var target = new Object();
        var held = new FrameReferences<Closeable>();
        assertTrue(held.retain(target, () -> () -> order.add("local")));
        assertTrue(held.retain(new Object(), () -> () -> {
            order.add("other");
            throw a;
        }));
        assertSame(a, assertThrows(IllegalStateException.class, () -> held.throughHand(target, new Object(), () -> {
            order.add("plan");
            throw b;
        })));
        assertSame(b, assertThrows(IllegalStateException.class, held::close));
        held.close();
        assertEquals(List.of("other", "plan", "local"), order);
    }
}
