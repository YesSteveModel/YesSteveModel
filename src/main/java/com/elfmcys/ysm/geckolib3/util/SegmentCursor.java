package com.elfmcys.ysm.geckolib3.util;

/**
 * A playback-local cursor whose selection at shared endpoints can depend on query history.
 */
@FunctionalInterface
public interface SegmentCursor<T> {
    T search(float point);
}
