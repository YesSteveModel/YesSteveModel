package com.elfmcys.ysm.client.gui;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.CountDownLatch;
import com.elfmcys.ysm.client.animation.FrameEffects;

/** Accepted jobs always return ownership before this render invocation exits. */
public final class GuiFrameTasks {
    private GuiFrameTasks() {}

    /**
     * The caller reserves each job once. The frame runs accepted jobs once and transfers all worker writes, including
     * failures, through the batch latch. On the main thread, every reservation is either rejected or completed before
     * any successful job publishes. Both paths end in finish.
     */
    public interface Job extends Runnable {
        /** Returns ownership without waiting. The frame retains the original failure even if handled here. */
        void complete(Throwable failure);

        void reject();

        void publish();

        void finish();
    }

    public record Admission(boolean[] admitted, int nextCursor) {
    }

    public static Admission admit(boolean[] pending, int cursor, int maximumPoolSize) {
        var admitted = new boolean[pending.length];
        if (pending.length == 0)
            return new Admission(admitted, 0);
        int checked = 0;
        int count = 0;
        int index = Math.floorMod(cursor, pending.length);
        while (checked < pending.length && count < maximumPoolSize + 1) {
            if (pending[index]) {
                admitted[index] = true;
                count++;
            }
            index = (index + 1) % pending.length;
            checked++;
        }
        return new Admission(admitted, index);
    }

    public static Throwable execute(List<? extends Job> jobs, Executor executor) {
        if (jobs.isEmpty())
            return null;
        var rejected = new boolean[jobs.size()];
        var done = new CountDownLatch(jobs.size() - 1);
        var workerFailures = new Throwable[jobs.size()];
        Throwable failure = null;
        var frame = FrameEffects.open();
        try {
            for (int index = 1; index < jobs.size(); index++) {
                var job = jobs.get(index);
                int workerIndex = index;
                try {
                    var work = FrameEffects.borrow(job);
                    executor.execute(() -> {
                        try {
                            work.run();
                        } catch (Throwable error) {
                            workerFailures[workerIndex] = error;
                        } finally {
                            done.countDown();
                        }
                    });
                } catch (Throwable error) {
                    done.countDown();
                    rejected[index] = true;
                    failure = append(failure, error);
                }
            }
            try {
                jobs.get(0).run();
            } catch (Throwable error) {
                workerFailures[0] = error;
            }
            boolean interrupted = false;
            while (true) {
                try {
                    done.await();
                    break;
                } catch (InterruptedException retry) {
                    interrupted = true;
                }
            }
            if (interrupted)
                Thread.currentThread().interrupt();
            for (int index = 0; index < jobs.size(); index++) {
                try {
                    if (rejected[index])
                        jobs.get(index).reject();
                    else
                        jobs.get(index).complete(workerFailures[index]);
                } catch (Throwable error) {
                    workerFailures[index] = append(workerFailures[index], error);
                }
                if (workerFailures[index] != null)
                    failure = append(failure, workerFailures[index]);
            }
            for (int index = 0; index < jobs.size(); index++) {
                if (rejected[index] || workerFailures[index] != null)
                    continue;
                try {
                    jobs.get(index).publish();
                } catch (Throwable error) {
                    failure = append(failure, error);
                }
            }
        } finally {
            try {
                frame.close();
            } catch (Throwable error) {
                failure = append(failure, error);
            }
            for (var job : jobs) {
                try {
                    job.finish();
                } catch (Throwable error) {
                    failure = append(failure, error);
                }
            }
        }
        return failure;
    }

    public static Throwable append(Throwable primary, Throwable next) {
        if (primary == null)
            return next;
        if ((next instanceof VirtualMachineError || next instanceof ThreadDeath)
            && !(primary instanceof VirtualMachineError || primary instanceof ThreadDeath)) {
            next.addSuppressed(primary);
            return next;
        }
        if (primary != next)
            primary.addSuppressed(next);
        return primary;
    }
}
