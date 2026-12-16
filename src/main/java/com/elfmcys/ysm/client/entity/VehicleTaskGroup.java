package com.elfmcys.ysm.client.entity;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

/**
 * One queue entry for a vehicle and its dependent riders. The main thread reserves the vehicle first, then riders in
 * priority order, all on the same scheduler. It must dispatch once before joining any member, even after an admission
 * failure.
 *
 * <p>
 * The executor publishes the complete list. The vehicle hands its snapshot to the inline rider by program order and to
 * the others by queue submission. Each owner still returns independently through its own FutureTask.
 */
public final class VehicleTaskGroup implements Runnable {
    private EntityExecutionLifecycle.Scheduler scheduler;
    private Member<?> vehicle;
    private Member<?> tail;
    private Member<?> inline;
    // Main-thread only. A nested host callback cannot wait for work this call still has to submit or run.
    private boolean mainOwnsProgress = true;

    <T> Member<T> add(EntityExecutionLifecycle.Scheduler scheduler, Callable<T> operation, boolean isVehicle) {
        var member = new Member<>(this, operation);
        if (isVehicle) {
            this.scheduler = scheduler;
            vehicle = member;
        } else {
            tail.next = member;
            if (inline == null)
                inline = member;
        }
        tail = member;
        return member;
    }

    public void dispatch() {
        if (vehicle == null)
            return;
        try {
            scheduler.execute(this);
        } catch (RuntimeException | Error failure) {
            // Every reserved body owns its installation candidate, including on queue rejection.
            for (var member = vehicle; member != null; member = member.next)
                member.run();
            throw failure;
        } finally {
            mainOwnsProgress = false;
        }
    }

    void runClaimed() {
        mainOwnsProgress = true;
        try {
            run();
        } finally {
            mainOwnsProgress = false;
        }
    }

    @Override
    public void run() {
        vehicle.run();
        for (var rider = vehicle.next; rider != null; rider = rider.next) {
            if (rider == inline)
                continue;
            try {
                scheduler.execute(rider);
            } catch (RuntimeException | Error failure) {
                // The rider's get reports the rejection after the reserved body has cleaned up.
                rider.rejection = failure;
                rider.run();
            }
        }
        if (inline != null)
            inline.run();
    }

    static final class Member<T> extends FutureTask<T> {
        private final VehicleTaskGroup group;
        private Member<?> next;
        Throwable rejection;

        Member(VehicleTaskGroup group, Callable<T> operation) {
            super(operation);
            this.group = group;
        }

        boolean mainOwnsProgress() {
            return group.mainOwnsProgress;
        }

        Runnable claim() {
            if (group.scheduler.tryTakeQueued(group)) {
                // Queue removal transfers the entire group. A vehicle draw need not wait for any rider.
                group.inline = this == group.vehicle ? null : this;
                return group;
            }
            return this != group.vehicle && group.scheduler.tryTakeQueued(this) ? this : null;
        }
    }
}
