package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.entity.PhysicsLodScheduler.Candidate;
import com.elfmcys.ysm.client.entity.PhysicsLodScheduler.Config;
import com.elfmcys.ysm.client.entity.PhysicsLodScheduler.LodMode;
import com.elfmcys.ysm.client.entity.PhysicsLodScheduler.Tracker;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PhysicsLodSchedulerTest {
    private final List<LodMode> modes = new ArrayList<>();

    @Test
    void releasedObservationReturnsToTheBudgetWithFreshCameraGrace() {
        var tracker = new Tracker();
        var config = new Config(true, 32, 16, 1, 3);
        var selected = new Candidate(1, true, 81, true);
        var ordinary = new Candidate(1, false, 81, true);
        var other = new Candidate(2, false, 121, false);
        tracker.evaluate(List.of(ordinary, other), config, 1, 0, modes);
        tracker.evaluate(List.of(selected, other), config, 2, 8, modes);
        assertEquals(List.of(LodMode.FULL, LodMode.FULL), modes);
        tracker.evaluate(List.of(ordinary, other), config, 3, 10, modes);
        assertEquals(List.of(LodMode.FULL, LodMode.SUSPENDED), modes);
        tracker.evaluate(List.of(ordinary, other), config, 4, 13, modes);
        assertEquals(List.of(LodMode.SUSPENDED, LodMode.FULL), modes);
    }

    @Test
    void localAndDebugExemptBypassBudgetAndDistance() {
        var tracker = new Tracker();
        var config = new Config(true, 16.0, 8.0, 1, 10);
        var candidates = List.of(new Candidate(1, true, 10000.0, true), new Candidate(2, false, 4.0, false),
            new Candidate(3, false, 9.0, false));
        tracker.evaluate(candidates, config, 0, 100.0, modes);
        assertEquals(List.of(LodMode.FULL, LodMode.FULL, LodMode.SUSPENDED), modes);
    }

    @Test
    void reducedRateStaggersEntitiesAcrossFramesAndRespectsMaxDistance() {
        var tracker = new Tracker();
        var config = new Config(true, 32.0, 16.0, 16, 30);
        var candidates =
            List.of(new Candidate(10, false, 10.0 * 10.0, false), new Candidate(11, false, 20.0 * 20.0, false),
                new Candidate(12, false, 20.0 * 20.0, false), new Candidate(13, false, 40.0 * 40.0, false));
        tracker.evaluate(candidates, config, 0, 100.0, modes);
        assertEquals(List.of(LodMode.FULL, LodMode.REUSE_ONLY, LodMode.FULL, LodMode.SUSPENDED), modes);
        tracker.evaluate(candidates, config, 1, 101.0, modes);
        assertEquals(List.of(LodMode.FULL, LodMode.FULL, LodMode.REUSE_ONLY, LodMode.SUSPENDED), modes);
    }

    @Test
    void behindCameraUsesGracePeriodBeforeSuspending() {
        var tracker = new Tracker();
        var config = new Config(true, 32.0, 16.0, 16, 20);
        var behind = List.of(new Candidate(7, false, 10.0 * 10.0, true));
        tracker.evaluate(behind, config, 0, 100.0, modes);
        assertEquals(List.of(LodMode.FULL), modes);
        tracker.evaluate(behind, config, 1, 119.0, modes);
        assertEquals(List.of(LodMode.FULL), modes);
        tracker.evaluate(behind, config, 2, 120.0, modes);
        assertEquals(List.of(LodMode.SUSPENDED), modes);

        // Returning to view resets the grace timer.
        var visible = List.of(new Candidate(7, false, 10.0 * 10.0, false));
        tracker.evaluate(visible, config, 3, 121.0, modes);
        assertEquals(List.of(LodMode.FULL), modes);
        tracker.evaluate(behind, config, 4, 122.0, modes);
        assertEquals(List.of(LodMode.FULL), modes);
    }

    @Test
    void equalDistanceKeepsRegistrationOrderAndEmptyFrameForgetsGrace() {
        var tracker = new Tracker();
        var config = new Config(true, 32, 16, 1, 10);
        var first = new Candidate(9, false, 100, true);
        var tied = List.of(new Candidate(1, false, 121, false), first, new Candidate(2, false, 100, false));
        tracker.evaluate(tied, config, 0, 100, modes);
        assertEquals(List.of(LodMode.SUSPENDED, LodMode.FULL, LodMode.SUSPENDED), modes);
        tracker.evaluate(List.of(), config, 1, 101, modes);
        assertTrue(modes.isEmpty());
        tracker.evaluate(List.of(first), config, 2, 120, modes);
        assertEquals(List.of(LodMode.FULL), modes);
        tracker.clear();
        tracker.evaluate(List.of(first), config, 3, 140, modes);
        assertEquals(List.of(LodMode.FULL), modes);
    }

    @Test
    void zeroGraceSuspendsOnFirstBehindFrame() {
        var tracker = new Tracker();
        var config = new Config(true, 32, 16, 1, 0);
        tracker.evaluate(List.of(new Candidate(7, false, 100, true)), config, 0, 100, modes);
        assertEquals(List.of(LodMode.SUSPENDED), modes);
    }

    @Test
    void disabledConfigSuspendsEveryone() {
        var tracker = new Tracker();
        var config = new Config(false, 32.0, 16.0, 16, 30);
        var candidates = List.of(new Candidate(1, true, 0.0, false), new Candidate(2, false, 1.0, false));
        tracker.evaluate(candidates, config, 0, 100.0, modes);
        assertEquals(List.of(LodMode.SUSPENDED, LodMode.SUSPENDED), modes);
    }
}
