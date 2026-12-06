package com.elfmcys.ysm.geckolib3.core.keyframe;

import com.elfmcys.ysm.geckolib3.core.keyframe.bone.BoneKeyFrame;
import com.elfmcys.ysm.geckolib3.util.ArraySegmentSearcher;
import com.elfmcys.ysm.geckolib3.util.SegmentCursor;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.IntFunction;

/**
 * A shared channel index whose source is fixed when its animation is read.
 *
 * <p>
 * Ownership: the time array transfers to this index. Runtime segments belong to the current entity installation.
 */
public final class IndexedBoneKeyFrames {
    private final float[] rightBounds;
    private final int firstUnordered;
    private final IntFunction<BoneKeyFrame> materialize;

    public IndexedBoneKeyFrames(float[] rightBounds, int firstUnordered, IntFunction<BoneKeyFrame> materialize) {
        this.rightBounds = rightBounds;
        this.firstUnordered = firstUnordered;
        this.materialize = materialize;
    }

    /** Used inside the owning installation's serial frame window, including by independent player cursors. */
    public static final class Cache {
        private final Map<IndexedBoneKeyFrames, BoneKeyFrame[]> tracks = new IdentityHashMap<>();

        public SegmentCursor<BoneKeyFrame> open(IndexedBoneKeyFrames track) {
            // The resolved source identifies its animation, bone and channel, including fallback and hot replacement.
            var frames = tracks.computeIfAbsent(track, source -> new BoneKeyFrame[source.rightBounds.length]);
            return new ArraySegmentSearcher<>(track.rightBounds, 0, index -> {
                var frame = frames[index];
                if (frame == null) {
                    frame = track.materialize.apply(index);
                    frames[index] = frame;
                }
                return frame;
            }, track.firstUnordered);
        }
    }
}
