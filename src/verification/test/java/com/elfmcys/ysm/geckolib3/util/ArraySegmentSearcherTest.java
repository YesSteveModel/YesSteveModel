package com.elfmcys.ysm.geckolib3.util;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ArraySegmentSearcherTest {
    @Test
    void keepsEndpointHistoryLocalToEachCursor() {
        float[] rightBounds = {0, 2, 4, 4};
        Object[] segments = {new Object(), new Object(), new Object(), new Object()};
        var visitingTail = new ArraySegmentSearcher<>(rightBounds, 0, index -> segments[index]);
        var enteringTail = new ArraySegmentSearcher<>(rightBounds, 0, index -> segments[index]);

        assertSame(segments[0], visitingTail.search(0));
        assertSame(segments[3], enteringTail.search(4));
        assertSame(segments[2], visitingTail.search(3));
        assertSame(segments[2], visitingTail.search(4));
        assertSame(segments[2], enteringTail.search(Math.nextDown(4f)));
        assertSame(segments[0], visitingTail.search(0));
        assertSame(segments[1], enteringTail.search(Math.nextUp(0f)));
        assertSame(segments[3], visitingTail.search(Math.nextUp(4f)));
    }

    @Test
    void resolvesOnlySelectedSegmentsAndReusesTheCurrentResult() {
        float[] rightBounds = new float[512];
        for (int index = 0; index < rightBounds.length; index++) {
            rightBounds[index] = index + 1;
        }
        var resolutions = new ArrayList<Integer>();
        var cursor = new ArraySegmentSearcher<>(rightBounds, 0, index -> {
            resolutions.add(index);
            return new Object();
        });

        assertEquals(List.of(), resolutions);
        Object first = cursor.search(0);
        assertSame(first, cursor.search(0.5f));
        cursor.search(1);
        cursor.search(0.5f);
        Object far = cursor.search(480.5f);
        assertSame(far, cursor.search(480));
        cursor.search(20.5f);
        assertEquals(List.of(0, 1, 0, 480, 20), resolutions);
    }

    @Test
    void preservesTheLastSuccessfulPositionWhenAcquisitionFails() {
        Object first = new Object();
        Object second = new Object();
        var attempts = new ArrayList<Integer>();
        var cursor = new ArraySegmentSearcher<>(new float[] {1, 2}, 0, index -> {
            attempts.add(index);
            if (index == 1 && attempts.size() == 2) {
                throw new IllegalStateException();
            }
            return index == 0 ? first : second;
        });

        assertSame(first, cursor.search(0));
        assertThrows(IllegalStateException.class, () -> cursor.search(1));
        assertSame(first, cursor.search(0.5f));
        assertSame(second, cursor.search(1));
        assertEquals(List.of(0, 1, 1), attempts);
    }

    @Test
    void preservesTheLegacyFailureBoundaryWhenFloatRoundingInvertsAdjacentBounds() {
        float[] rightBounds = reconstructBounds(0.09f, 0.66f, 0.66f, 1.5f, 2);
        var resolutions = new ArrayList<Integer>();
        var cursor = new ArraySegmentSearcher<>(rightBounds, 0, index -> {
            resolutions.add(index);
            return index;
        }, 2);

        assertEquals(4, cursor.search(2));
        assertThrows(IllegalArgumentException.class, () -> cursor.search(0.7f));
        assertThrows(IllegalArgumentException.class, () -> cursor.search(1.7f));
        assertEquals(1, cursor.search(0.5f));
        assertThrows(IllegalArgumentException.class, () -> cursor.search(0.7f));
        assertEquals(4, cursor.search(2));
        assertEquals(List.of(4, 1, 4), resolutions);
    }

    @Test
    void checksTheLastPairOnlyWhenTheLastSegmentShortcutIsTaken() {
        float[] rightBounds = reconstructBounds(0.09f, 0.66f, 0.66f);
        var cursor = new ArraySegmentSearcher<>(rightBounds, 0, index -> index, 2);

        assertThrows(IllegalArgumentException.class, () -> cursor.search(0.66f));
        assertEquals(1, cursor.search(0.5f));
        assertEquals(1, cursor.search(0.66f));
    }

    private static float[] reconstructBounds(float... ticks) {
        float[] rightBounds = new float[ticks.length];
        float prior = 0;
        for (int i = 0; i < ticks.length; i++) {
            rightBounds[i] = prior + (ticks[i] - prior);
            prior = ticks[i];
        }
        return rightBounds;
    }
}
