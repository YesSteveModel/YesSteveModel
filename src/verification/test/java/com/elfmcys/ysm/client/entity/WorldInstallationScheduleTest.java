package com.elfmcys.ysm.client.entity;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorldInstallationScheduleTest {
    @Test
    void firstBodyUpdateTakesTheOpportunityEvenWhenMutable() {
        for (int period : new int[] {0, 1, 4}) {
            for (int phase : new int[] {0, 100}) {
                for (boolean mutableFirst : new boolean[] {false, true}) {
                    var schedule = new WorldInstallationSchedule(period, phase);
                    assertTrue(schedule.check(10, 0, 0, !mutableFirst, false));
                    assertFalse(schedule.check(10, 0, 0.5f, mutableFirst, false));
                    assertFalse(schedule.check(11, 20, 0.5f, false, false));
                    assertTrue(schedule.check(11, 20, 0.5f, true, false));
                    assertFalse(schedule.check(11, 80, 0.5f, true, false));
                }
            }
        }
    }

    @Test
    void localChecksEachFrameAndScopedBodiesCheckTheirOwnPhase() {
        assertSequence(0, 0, new double[] {0, 0.25, 0.25}, new boolean[] {true, true, true});
        var remote = new double[] {0, 0.5, 1, 2.5, 3, 4.5, 5, 6.5, 7};
        assertSequence(4, 25, remote, new boolean[] {true, false, true, false, false, false, true, false, false});
        assertSequence(4, 75, remote, new boolean[] {true, false, false, false, true, false, false, false, true});
        assertSequence(1, 25, new double[] {0, 0.5, 0.9}, new boolean[] {true, true, false});
        assertSequence(1, 75, new double[] {0, 0.5, 0.9}, new boolean[] {true, false, true});
    }

    @Test
    void firstImmutableArrivalClosesTheFrameEvenBeforeItsPhase() {
        var schedule = new WorldInstallationSchedule(1, 75);
        assertTrue(schedule.check(1, 0, 0, true, false));
        assertFalse(schedule.check(2, 0, 0.5f, true, false));
        assertFalse(schedule.check(2, 0, 0.9f, true, false));
        assertTrue(schedule.check(3, 0, 0.9f, true, false));
    }

    @Test
    void pausedTextureCanBecomeReadyAcrossFramesWithTheSameTick() {
        var schedule = new WorldInstallationSchedule(4, 0);
        assertTrue(schedule.check(1, 12, 0, true, false));
        assertTrue(schedule.check(2, 12, 0, true, true));
        assertFalse(schedule.check(2, 12, 0, true, true));
        assertFalse(schedule.check(3, 12, 0, false, true));
        assertTrue(schedule.check(3, 12, 0, true, true));
        assertFalse(schedule.check(4, 12, 0, true, false));
        assertTrue(schedule.check(5, 16, 0, true, false));
    }

    private static void assertSequence(int period, int phase, double[] samples, boolean[] expected) {
        var schedule = new WorldInstallationSchedule(period, phase);
        for (int frame = 0; frame < samples.length; frame++) {
            int tick = (int)samples[frame];
            float partialTick = (float)(samples[frame] - tick);
            assertEquals(expected[frame], schedule.check(frame, tick, partialTick, true, false),
                "sample " + samples[frame]);
            assertFalse(schedule.check(frame, tick, partialTick, true, false));
        }
    }
}
