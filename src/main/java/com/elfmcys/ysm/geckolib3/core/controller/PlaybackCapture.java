package com.elfmcys.ysm.geckolib3.core.controller;

import com.elfmcys.ysm.geckolib3.core.AnimationState;
import java.util.ArrayList;
import java.util.List;
import org.jetbrains.annotations.Nullable;

/**
 * One recorded controller advance. The evaluation borrows it until the owner leaves the round.
 *
 * <p>
 * Execution: each controller selects its layer immediately before advancing that player. The entity runs these
 * calls serially, so the selection belongs here instead of on each long-lived player.
 *
 * <p>
 * Seam: implements [playback observation](docs/architecture/animation/controllers-and-playback.md#播放状态).
 */
public final class PlaybackCapture {
    private final List<Sample> samples = new ArrayList<>();
    private String controller;
    private @Nullable String hierarchy;
    private int layer;

    void select(String controller, @Nullable String hierarchy, int layer) {
        this.controller = controller;
        this.hierarchy = hierarchy;
        this.layer = layer;
    }

    void add(String animation, AnimationState phase, float ticks, @Nullable Float blendWeight) {
        Float clip = switch (phase) {
            case RUNNING -> ticks / 20f;
            case BEGINNING_TRANSITION -> 0f;
            case ENDING_TRANSITION -> null;
            case IDLE -> throw new IllegalStateException("Idle player has no clip");
        };
        samples.add(new Sample(controller, hierarchy, layer, animation, phase, clip,
            phase == AnimationState.RUNNING ? null : ticks / 20f, blendWeight));
    }

    /** Returns detached values in processing order after a successful advance, including an empty list if idle. */
    public List<Sample> samples() {
        return List.copyOf(samples);
    }

    public record Sample(String controller, @Nullable String hierarchy, int layer, String animation,
        AnimationState phase, @Nullable Float clipSeconds, @Nullable Float transitionSeconds,
        @Nullable Float blendWeight) {}
}
