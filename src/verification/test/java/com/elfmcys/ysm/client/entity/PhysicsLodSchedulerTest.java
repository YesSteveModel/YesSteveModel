package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.entity.PhysicsLodScheduler.Candidate;
import com.elfmcys.ysm.client.entity.PhysicsLodScheduler.Config;
import com.elfmcys.ysm.client.entity.PhysicsLodScheduler.LodMode;
import com.elfmcys.ysm.client.entity.PhysicsLodScheduler.Tracker;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PhysicsLodSchedulerTest {
    @Test
    void localAndDebugExemptBypassBudgetAndDistance() {
        var tracker = new Tracker();
        var config = new Config(true, 16.0, 8.0, 1, 10);
        var candidates = List.of(
            new Candidate(1, true, 10000.0, true),
            new Candidate(2, false, 4.0, false),
            new Candidate(3, false, 9.0, false));
        var modes = tracker.evaluate(candidates, config, 0, 100.0);
        assertEquals(List.of(LodMode.FULL, LodMode.FULL, LodMode.SUSPENDED), modes);
    }

    @Test
    void reducedRateStaggersEntitiesAcrossFramesAndRespectsMaxDistance() {
        var tracker = new Tracker();
        var config = new Config(true, 32.0, 16.0, 16, 30);
        var candidates = List.of(
            new Candidate(10, false, 10.0 * 10.0, false),
            new Candidate(11, false, 20.0 * 20.0, false),
            new Candidate(12, false, 20.0 * 20.0, false),
            new Candidate(13, false, 40.0 * 40.0, false));
        var even = tracker.evaluate(candidates, config, 0, 100.0);
        var odd = tracker.evaluate(candidates, config, 1, 101.0);
        assertEquals(List.of(LodMode.FULL, LodMode.REUSE_ONLY, LodMode.FULL, LodMode.SUSPENDED), even);
        assertEquals(List.of(LodMode.FULL, LodMode.FULL, LodMode.REUSE_ONLY, LodMode.SUSPENDED), odd);
    }

    @Test
    void behindCameraUsesGracePeriodBeforeSuspending() {
        var tracker = new Tracker();
        var config = new Config(true, 32.0, 16.0, 16, 20);
        var behind = List.of(new Candidate(7, false, 10.0 * 10.0, true));
        assertEquals(List.of(LodMode.FULL), tracker.evaluate(behind, config, 0, 100.0));
        assertEquals(List.of(LodMode.FULL), tracker.evaluate(behind, config, 1, 119.0));
        assertEquals(List.of(LodMode.SUSPENDED), tracker.evaluate(behind, config, 2, 120.0));

        // Returning to view resets the grace timer.
        var visible = List.of(new Candidate(7, false, 10.0 * 10.0, false));
        assertEquals(List.of(LodMode.FULL), tracker.evaluate(visible, config, 3, 121.0));
        assertEquals(List.of(LodMode.FULL), tracker.evaluate(behind, config, 4, 122.0));
    }

    @Test
    void disabledConfigSuspendsEveryone() {
        var tracker = new Tracker();
        var config = new Config(false, 32.0, 16.0, 16, 30);
        var candidates = List.of(
            new Candidate(1, true, 0.0, false),
            new Candidate(2, false, 1.0, false));
        assertEquals(List.of(LodMode.SUSPENDED, LodMode.SUSPENDED), tracker.evaluate(candidates, config, 0, 100.0));
    }
}
