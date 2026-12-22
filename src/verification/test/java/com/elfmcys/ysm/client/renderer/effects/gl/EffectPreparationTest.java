package com.elfmcys.ysm.client.renderer.effects.gl;

import java.util.ArrayDeque;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EffectPreparationTest {
    private static final class Work extends EffectPreparation.Request<EffectPreparation.Job> {
        private final long size;
        private int started;

        Work(long size) {
            this.size = size;
        }

        @Override
        long peakBytes() {
            return size;
        }

        @Override
        EffectPreparation.Job createJob() {
            return new EffectPreparation.Job() {
                @Override
                void prepare() {
                    started++;
                }

                @Override
                void dispose() {}
            };
        }
    }

    @Test
    void alternateReadyClasses() {
        var budget = new EffectPreparation.Budget();
        var queue = new EffectPreparation(Runnable::run, budget);
        for (int frame = 1; frame <= 3; frame++) {
            budget.beginFrame();
            assertEquals(frame != 2, queue.imagesFirst(true, true));
        }
    }

    @Test
    void cancellationCannotAdmitSmallWorkAroundAnOversizedHead() {
        var pending = new ArrayDeque<Runnable>();
        var budget = new EffectPreparation.Budget();
        var old = new EffectPreparation(pending::add, budget);
        var first = new Work(1);
        assertTrue(old.offer(first));
        old.dispatch();
        first.withdraw(old);
        var queue = new EffectPreparation(pending::add, budget);
        var large = new Work(65L << 20);
        var small = new Work(1);
        assertTrue(queue.offer(large));
        assertTrue(queue.offer(small));
        queue.dispatch();
        assertEquals(1, pending.size());
        pending.remove().run();
        assertEquals(0, first.started);
        queue.dispatch();
        assertEquals(1, pending.size());
        pending.remove().run();
        assertEquals(1, large.started);
        queue.dispatch();
        assertTrue(pending.isEmpty());
        large.withdraw(queue);
        queue.dispatch();
        pending.remove().run();
        assertEquals(1, small.started);
        small.withdraw(queue);
    }

    @Test
    void intermittentPrefixCannotHideAContinuousSource() {
        for (int width : new int[] {127, 128, 256}) {
            var budget = new EffectPreparation.Budget();
            var queue = new EffectPreparation(Runnable::run, budget);
            var prefix = new Work[width];
            for (int i = 0; i < width; i++) {
                prefix[i] = new Work(1);
                assertEquals(i < 128, queue.offer(prefix[i]));
            }
            var first = new Work(1);
            assertEquals(width < 128, queue.offer(first));
            first.withdraw(queue);
            for (var work : prefix)
                work.withdraw(queue);
            budget.beginFrame();
            assertTrue(queue.offer(new Work(1)));
        }
    }

    @Test
    void retainQueueOrderAcrossExecutorRefusal() {
        var budget = new EffectPreparation.Budget();
        var rejected = new java.util.concurrent.atomic.AtomicBoolean();
        var queue = new EffectPreparation(job -> {
            if (!rejected.getAndSet(true))
                throw new java.util.concurrent.RejectedExecutionException();
            job.run();
        }, budget);
        var occupied = new Work[128];
        for (int i = 0; i < occupied.length; i++) {
            occupied[i] = new Work(1);
            assertTrue(queue.offer(occupied[i]));
        }
        assertFalse(queue.offer(new Work(1)));
        budget.beginFrame();
        assertFalse(queue.offer(new Work(1)));
        occupied[0].withdraw(queue);
        var target = new Work(65L << 20);
        assertTrue(queue.offer(target));
        for (var work : occupied)
            work.withdraw(queue);
        var small = new Work(1);
        assertTrue(queue.offer(small));
        queue.dispatch();
        assertEquals(0, target.started);
        queue.dispatch();
        assertEquals(1, target.started);
        assertEquals(0, small.started);
        target.withdraw(queue);
        queue.dispatch();
        assertEquals(1, small.started);
        small.withdraw(queue);
    }

    @Test
    void reloadCannotRefreshTimeOrTransferBudgets() {
        var budget = new EffectPreparation.Budget();
        var queue = new EffectPreparation(Runnable::run, budget);
        for (int i = 0; i < 4; i++)
            assertTrue(queue.upload(4L << 20));
        queue = new EffectPreparation(Runnable::run, budget);
        assertFalse(queue.upload(1));
        budget.beginFrame();
        assertTrue(queue.upload(17L << 20));
        assertFalse(queue.upload(1));
        budget.beginFrame();
        budget.charge(System.nanoTime() - 3_000_000);
        assertFalse(queue.upload(1));
        budget.beginFrame();
        assertTrue(queue.upload(1));
    }
}
