package com.elfmcys.ysm.geckolib3.util;

import java.util.function.IntFunction;

/**
 * Shares a track's immutable time index while acquiring segments only for the selected ordinal.
 */
public final class ArraySegmentSearcher<T> implements SegmentCursor<T> {
    private final float[] rightBounds;
    private final float leftBound;
    private final float firstRight;
    private final float lastRight;
    private final IntFunction<T> segmentAt;
    private final int firstUnordered;

    private int currentIndex = -1;
    private float currentLeft;
    private float currentRight;
    private T currentSegment;

    /**
     * The caller owns the nonempty, nondecreasing array and keeps it immutable.
     */
    public ArraySegmentSearcher(float[] rightBounds, float leftBound, IntFunction<T> segmentAt) {
        this(rightBounds, leftBound, segmentAt, rightBounds.length);
    }

    /**
     * Accepts right bounds that can decrease after reconstructing ticks with float arithmetic. {@code firstUnordered}
     * is the first ordinal whose right bound is less than its predecessor's, or the array length when every pair is
     * ordered. The caller keeps the array immutable.
     */
    public ArraySegmentSearcher(float[] rightBounds, float leftBound, IntFunction<T> segmentAt, int firstUnordered) {
        this.rightBounds = rightBounds;
        this.leftBound = leftBound;
        this.firstRight = rightBounds[0];
        this.lastRight = rightBounds[rightBounds.length - 1];
        this.segmentAt = segmentAt;
        this.firstUnordered = firstUnordered;
        if (leftBound > firstRight || leftBound > lastRight || firstRight > lastRight) {
            throw new IllegalArgumentException();
        }
        this.currentLeft = leftBound;
        this.currentRight = firstRight;
    }

    @Override
    public T search(float point) {
        if (point < currentLeft && currentIndex > 0) {
            return rewind(point);
        }

        // Retain the current segment at its left endpoint or once it reaches the track's end.
        if (point == currentLeft || point < currentRight || currentRight == lastRight) {
            return currentIndex >= 0 ? currentSegment : moveTo(0, leftBound, firstRight);
        }
        return advance(point);
    }

    private T rewind(float point) {
        // A rewind uses the same endpoint selection as a fresh cursor at the start.
        if (point <= leftBound || point < firstRight) {
            return moveTo(0, leftBound, firstRight);
        }
        if (currentIndex >= firstUnordered) {
            // Only the last-segment shortcut can place the cursor beyond a descending bound.
            currentIndex = -1;
            currentLeft = leftBound;
            currentRight = firstRight;
            currentSegment = null;
            return advance(point);
        }
        int previous = currentIndex - 1;
        float previousLeft = rightBounds[previous - 1];
        if (point >= previousLeft) {
            return moveTo(previous, previousLeft, currentLeft);
        }
        return moveTo(upperBound(point, 1, previous - 1));
    }

    private T advance(float point) {
        if (point >= lastRight) {
            int last = rightBounds.length - 1;
            float lastLeft = rightBounds[last - 1];
            if (lastLeft > lastRight) {
                throw new IllegalArgumentException();
            }
            return moveTo(last, lastLeft, lastRight);
        }

        int next = Math.max(0, currentIndex) + 1;
        float nextRight = rightBounds[next];
        if (point < nextRight) {
            return moveTo(next, currentRight, nextRight);
        }
        int target = upperBound(point, next + 1, firstUnordered);
        if (target >= firstUnordered && firstUnordered < rightBounds.length) {
            throw new IllegalArgumentException();
        }
        return moveTo(target);
    }

    private int upperBound(float point, int low, int high) {
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (point < rightBounds[middle]) {
                high = middle;
            } else {
                low = middle + 1;
            }
        }
        return low;
    }

    private T moveTo(int index) {
        return moveTo(index, rightBounds[index - 1], rightBounds[index]);
    }

    private T moveTo(int index, float left, float right) {
        T segment = segmentAt.apply(index);
        currentIndex = index;
        currentLeft = left;
        currentRight = right;
        currentSegment = segment;
        return segment;
    }
}
