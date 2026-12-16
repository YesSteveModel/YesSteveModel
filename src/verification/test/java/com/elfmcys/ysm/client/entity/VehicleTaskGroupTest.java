package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class VehicleTaskGroupTest {
    private static final class Owner implements AutoCloseable {
        final EntityExpressionRuntime runtime = new EntityExpressionRuntime();
        final List<Throwable> failures = new ArrayList<>();
        final EntityExecutionLifecycle<Integer> lifecycle;

        Owner(EntityExecutionLifecycle.Scheduler scheduler) {
            lifecycle = new EntityExecutionLifecycle<>(runtime, () -> {
            }, failures::add, scheduler);
        }

        @Override
        public void close() {
            assertFalse(lifecycle.hasTask());
            runtime.close();
        }
    }

    @Test
    void admissionCallbackCannotJoinOrRetireTheUndispatchedVehicle() {
        var queue = new EntityExecutionLifecycleTest.QueuedScheduler();
        var group = new VehicleTaskGroup();
        try (var vehicle = new Owner(queue)) {
            vehicle.lifecycle.submit(() -> 1, group, true);
            try {
                assertTrue(queue.tasks.isEmpty());
                assertThrows(IllegalStateException.class, vehicle.lifecycle::assertPublicAccess);
                assertThrows(IllegalStateException.class, vehicle.lifecycle::awaitTaskForRender);
                assertThrows(IllegalStateException.class, vehicle.lifecycle::retire);
                assertFalse(vehicle.lifecycle.isRetired());
            } finally {
                group.dispatch();
                assertEquals(1, vehicle.lifecycle.awaitTaskForRender());
            }
        }
    }

    @Test
    void claimedVehicleCannotReenterItsWaitingRider() {
        var queue = new EntityExecutionLifecycleTest.QueuedScheduler();
        var group = new VehicleTaskGroup();
        try (var vehicle = new Owner(queue); var rider = new Owner(queue)) {
            vehicle.lifecycle.submit(() -> {
                assertThrows(IllegalStateException.class, rider.lifecycle::assertPublicAccess);
                assertThrows(IllegalStateException.class, rider.lifecycle::awaitTask);
                return 1;
            }, group, true);
            rider.lifecycle.submit(() -> 2, group, false);
            group.dispatch();
            assertEquals(2, rider.lifecycle.awaitTaskForRender());
            assertEquals(1, vehicle.lifecycle.awaitTask());
            assertTrue(vehicle.failures.isEmpty());
        }
    }

    @Test
    void admissionCanStopBeforeEitherReservation() {
        var queue = new EntityExecutionLifecycleTest.QueuedScheduler();
        new VehicleTaskGroup().dispatch();
        try (var vehicle = new Owner(queue)) {
            var group = new VehicleTaskGroup();
            vehicle.lifecycle.submit(() -> 1, group, true);
            group.dispatch();
            queue.tasks.remove().run();
            assertEquals(1, vehicle.lifecycle.awaitTask());
            assertTrue(queue.tasks.isEmpty());
        }
    }

    @Test
    void vehicleReturnsWhileTheWorkerContinuesItsFirstRiderAndOtherRidersCanBeClaimed() throws Exception {
        var queue = new EntityExecutionLifecycleTest.QueuedScheduler();
        var group = new VehicleTaskGroup();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        class Snapshot {
            Thread worker;
            int seat;
        }
        var snapshot = new Snapshot();
        try (var vehicle = new Owner(queue); var first = new Owner(queue); var second = new Owner(queue)) {
            vehicle.lifecycle.submit(() -> vehicle.lifecycle.inWorldExecution(() -> {
                snapshot.worker = Thread.currentThread();
                snapshot.seat = 19;
                return 1;
            }), group, true);
            first.lifecycle.submit(() -> first.lifecycle.inWorldExecution(() -> {
                assertSame(snapshot.worker, Thread.currentThread());
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException failure) {
                    throw new AssertionError(failure);
                }
                return snapshot.seat;
            }), group, false);
            second.lifecycle.submit(() -> snapshot.seat + 1, group, false);
            assertTrue(queue.tasks.isEmpty());
            group.dispatch();
            assertEquals(1, queue.tasks.size());
            var worker = new Thread(queue.tasks.remove());
            worker.start();
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertEquals(1, vehicle.lifecycle.awaitTaskForRender());
                vehicle.lifecycle.assertStateAccess();
                assertThrows(IllegalStateException.class, first.lifecycle::assertStateAccess);
                assertEquals(1, queue.tasks.size());
                assertEquals(20, second.lifecycle.awaitTaskForRender());
                assertTrue(queue.tasks.isEmpty());
            } finally {
                release.countDown();
            }
            assertEquals(19, first.lifecycle.awaitTask());
            worker.join(5000);
            assertFalse(worker.isAlive());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void aRenderClaimRunsOnlyTheRequestedMemberAndItsDependency(int requested) {
        var queue = new EntityExecutionLifecycleTest.QueuedScheduler();
        var group = new VehicleTaskGroup();
        var order = new ArrayList<Integer>();
        try (var vehicle = new Owner(queue); var first = new Owner(queue); var second = new Owner(queue)) {
            var owners = List.of(vehicle, first, second);
            for (int i = 0; i < owners.size(); i++) {
                int id = i;
                owners.get(i).lifecycle.submit(() -> {
                    assertFalse(Thread.currentThread().isInterrupted());
                    order.add(id);
                    return id;
                }, group, i == 0);
            }
            group.dispatch();
            Thread.currentThread().interrupt();
            try {
                assertEquals(requested, owners.get(requested).lifecycle.awaitTaskForRender());
                assertTrue(Thread.interrupted());
            } finally {
                Thread.interrupted();
            }
            assertEquals(requested == 0 ? List.of(0) : List.of(0, requested), order);
            assertEquals(3 - order.size(), queue.tasks.size());
            for (int i = 0; i < owners.size(); i++) {
                if (i != requested)
                    assertEquals(i, owners.get(i).lifecycle.awaitTaskForRender());
            }
            assertTrue(queue.tasks.isEmpty());
            assertEquals(3, order.size());
        }
    }

    @Test
    void vehicleFailureStaysWithItsOwnerAndStillPublishesCleanupToBothRiders() {
        var scheduler = EntityExecutionLifecycleTest.scheduler(work -> new Thread(work).start());
        var group = new VehicleTaskGroup();
        var failure = new IllegalArgumentException();
        int[] snapshot = new int[1];
        try (var vehicle = new Owner(scheduler); var first = new Owner(scheduler); var second = new Owner(scheduler)) {
            vehicle.lifecycle.submit(() -> {
                try {
                    throw failure;
                } finally {
                    snapshot[0] = 17;
                }
            }, group, true);
            first.lifecycle.submit(() -> snapshot[0], group, false);
            second.lifecycle.submit(() -> snapshot[0], group, false);
            group.dispatch();
            assertEquals(17, second.lifecycle.awaitTask());
            assertEquals(17, first.lifecycle.awaitTask());
            assertTrue(vehicle.failures.isEmpty());
            assertTrue(vehicle.lifecycle.hasTask());
            assertNull(vehicle.lifecycle.awaitTask());
            assertEquals(List.of(failure), vehicle.failures);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void submissionFailureStillCompletesEveryReservation(boolean rejectGroup) {
        var queue = new EntityExecutionLifecycleTest.QueuedScheduler();
        var failure = new RejectedExecutionException();
        var scheduler = EntityExecutionLifecycleTest.scheduler(task -> {
            if (rejectGroup || !(task instanceof VehicleTaskGroup))
                throw failure;
            queue.execute(task);
        });
        var group = new VehicleTaskGroup();
        var order = new ArrayList<Integer>();
        try (var vehicle = new Owner(scheduler); var first = new Owner(scheduler); var second = new Owner(scheduler)) {
            vehicle.lifecycle.submit(() -> {
                order.add(0);
                return 0;
            }, group, true);
            first.lifecycle.submit(() -> {
                order.add(1);
                return 1;
            }, group, false);
            second.lifecycle.submit(() -> {
                order.add(2);
                return 2;
            }, group, false);
            if (rejectGroup) {
                assertSame(failure, assertThrows(RejectedExecutionException.class, group::dispatch));
            } else {
                group.dispatch();
                queue.tasks.remove().run();
            }
            assertEquals(0, order.get(0));
            assertEquals(3, order.size());
            assertEquals(0, vehicle.lifecycle.awaitTask());
            assertEquals(1, first.lifecycle.awaitTask());
            assertEquals(2, second.lifecycle.awaitTask());
            assertEquals(rejectGroup ? List.of() : List.of(failure), second.failures);
        }
    }
}
