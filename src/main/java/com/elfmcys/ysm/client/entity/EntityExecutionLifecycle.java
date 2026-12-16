package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.animation.FrameEffects;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.util.CleanupFailures;
import com.elfmcys.ysm.util.ResponsiveExecutor;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Serializes public lifecycle operations, owner execution, candidate activation, and draw borrows.
 *
 * <p>
 * Invariant: reservation seals the owner until the main thread takes back the ordinary result or completes the GUI
 * handoff after the batch barrier. Exiting a task body alone never returns access.
 *
 * <p>
 * Execution: lifecycle operations require the main thread. Only the recorded worker or the exact executing GUI permit
 * can enter its internal window. These rules do not synchronize live host inputs.
 *
 * <p>
 * Seam: establishes [execution authority and task handoff](docs/architecture/animation/entity-lifecycle.md#执行权与任务交接).
 */
final class EntityExecutionLifecycle<T> {
    /**
     * Publishes ordinary tasks and transfers execution only after removing the exact queued task. A worker that has
     * dequeued a task retains execution, even before its body starts.
     *
     * <p>
     * Execution: execute publishes to workers without running on the submitting thread. A successful tryTakeQueued
     * transfers the original run obligation to the caller; the entity still owns the corresponding get.
     */
    interface Scheduler extends java.util.concurrent.Executor {
        boolean tryTakeQueued(Runnable task);
    }

    private static final Scheduler DEFAULT_SCHEDULER = new Scheduler() {
        @Override
        public void execute(Runnable task) {
            ResponsiveExecutor.execute(task);
        }

        @Override
        public boolean tryTakeQueued(Runnable task) {
            return ResponsiveExecutor.tryTakeQueued(task);
        }
    };

    private enum Phase {
        IDLE, CANDIDATE, CALL, DRAW
    }

    private final Thread mainThread = Thread.currentThread();
    private final EntityExpressionRuntime runtime;
    private final Runnable cleanup;
    private final Consumer<Throwable> taskFailure;
    private final Scheduler executor;
    private boolean endingUse;
    private boolean sealingUse;
    private boolean retired;
    private Phase phase = Phase.IDLE;
    private FutureTask<T> asyncTask;
    // Identity checks use the executing thread's own writes; task handoff publishes owner state.
    private Thread taskExecutor;
    private boolean internal;
    private Object guiTask;

    EntityExecutionLifecycle(EntityExpressionRuntime runtime, Runnable cleanup, Consumer<Throwable> taskFailure) {
        this(runtime, cleanup, taskFailure, DEFAULT_SCHEDULER);
    }

    EntityExecutionLifecycle(EntityExpressionRuntime runtime, Runnable cleanup, Consumer<Throwable> taskFailure,
        Scheduler executor) {
        this.executor = Objects.requireNonNull(executor);
        this.runtime = Objects.requireNonNull(runtime);
        this.cleanup = Objects.requireNonNull(cleanup);
        this.taskFailure = Objects.requireNonNull(taskFailure);
        runtime.bindExecutionOwner(this::assertRuntimePublicAccess, this::assertStateAccess,
            this::assertInstallationAccess);
    }

    boolean isEndingUse() {
        return endingUse;
    }

    boolean isSealingUse() {
        return sealingUse || endingUse;
    }

    boolean isRetired() {
        return retired;
    }

    boolean hasTask() {
        return asyncTask != null || guiTask != null;
    }

    boolean canAdoptProjection() {
        return !hasTask() && phase == Phase.IDLE && !endingUse && !retired;
    }

    void assertMainThread() {
        if (Thread.currentThread() != mainThread)
            throw new IllegalStateException("Entity lifecycle requires its main thread");
    }

    void assertPublicAccess() {
        assertMainThread();
        if (guiTask != null)
            throw new IllegalStateException("GUI ownership returns after the frame barrier");
        if (taskExecutor == Thread.currentThread()
            || asyncTask instanceof VehicleTaskGroup.Member<?> member && member.mainOwnsProgress())
            throw new IllegalStateException("Entity animation cannot reenter its public lifecycle");
    }

    void assertStateAccess() {
        if (!hasTask())
            assertMainThread();
        else if (Thread.currentThread() != taskExecutor)
            throw new IllegalStateException("Entity state belongs to its running task");
    }

    void assertSubjectAccess() {
        // World renderers inspect the fixed subject before joining; GUI inputs remain task-owned.
        if (guiTask != null || Thread.currentThread() != mainThread)
            assertStateAccess();
    }

    private void assertRuntimePublicAccess() {
        assertPublicAccess();
        if (asyncTask != null)
            throw new IllegalStateException("Expression lifecycle requires its entity task get");
    }

    private void assertInstallationAccess() {
        if (!internal || taskExecutor != Thread.currentThread())
            assertRuntimePublicAccess();
    }

    private void rejectInternalReentry() {
        assertInstallationAccess();
        if (phase != Phase.IDLE)
            throw new IllegalStateException("Recursive entity evaluation, draw or installation");
    }

    void endUse() {
        endUse(false);
    }

    void retire() {
        endUse(true);
    }

    private void endUse(boolean permanently) {
        rejectCandidateMutation();
        if (permanently && retired)
            return;
        boolean previous = sealingUse;
        sealingUse = true;
        try {
            awaitAndEndUse(permanently);
        } finally {
            sealingUse = previous;
        }
    }

    private void awaitAndEndUse(boolean permanently) {
        Throwable primary = null;
        try {
            awaitTask();
        } catch (RuntimeException | Error failure) {
            primary = failure;
        }
        try {
            // The joined task's deltas are eligible until the installation is sealed.
            runtime.adoptProjections(!FrameEffects.reading());
        } catch (RuntimeException | Error failure) {
            primary = CleanupFailures.merge(primary, failure);
        }
        retired |= permanently;
        endingUse = true;
        runtime.invalidate();
        finishEndedUse(primary);
        if (primary instanceof RuntimeException failure)
            throw failure;
        if (primary instanceof Error failure)
            throw failure;
    }

    private void finishEndedUse(Throwable primary) {
        if (!endingUse || phase != Phase.IDLE || hasTask())
            return;
        try {
            cleanup.run();
        } catch (RuntimeException | Error failure) {
            var combined = CleanupFailures.merge(primary, failure);
            if (combined != primary) {
                if (combined instanceof RuntimeException runtime)
                    throw runtime;
                if (combined instanceof Error error)
                    throw error;
            }
        } finally {
            endingUse = false;
        }
    }

    void rejectCandidateMutation() {
        assertPublicAccess();
        if (asyncTask == null && (phase == Phase.CANDIDATE || phase == Phase.CALL))
            throw new IllegalStateException("Entity evaluation or candidate assembly cannot mutate its owner");
    }

    void rejectRecursiveCall() {
        assertPublicAccess();
        if (asyncTask == null && phase != Phase.IDLE)
            throw new IllegalStateException("Recursive entity evaluation, draw or installation");
    }

    <R> R inCandidate(Supplier<R> operation) {
        rejectInternalReentry();
        if (retired)
            throw new IllegalStateException("Candidate requires an active owner");
        phase = Phase.CANDIDATE;
        try {
            return operation.get();
        } finally {
            phase = Phase.IDLE;
        }
    }

    /**
     * Enters installation only when no task or other operation owns the execution window.
     *
     * <p>
     * Execution: does not join or wait. An empty result means that the operation never ran, so the caller retains every
     * resource that the operation would have consumed.
     */
    <R> Optional<R> tryInstallation(Supplier<R> operation) {
        assertMainThread();
        if (hasTask() || retired || phase != Phase.IDLE || endingUse)
            return Optional.empty();
        return Optional.of(operation.get());
    }

    <R> R inCall(Supplier<R> operation) {
        if (FrameEffects.reading())
            return scoped(Phase.CALL, operation);
        // A direct action has no frame barrier. Its producer can only be rechecked after returning to IDLE.
        try (var ignored = FrameEffects.open()) {
            return scoped(Phase.CALL, operation);
        }
    }

    <R> R inDraw(Supplier<R> operation) {
        assertPublicAccess();
        return scoped(Phase.DRAW, operation);
    }

    private <R> R scoped(Phase active, Supplier<R> operation) {
        rejectInternalReentry();
        phase = active;
        Throwable primary = null;
        try {
            return operation.get();
        } catch (RuntimeException | Error failure) {
            primary = failure;
            throw failure;
        } finally {
            phase = Phase.IDLE;
            finishEndedUse(primary);
        }
    }

    <R> R inWorldExecution(Supplier<R> operation) {
        return inTaskExecution(null, operation);
    }

    <R> R inTaskExecution(Object guiPermit, Supplier<R> operation) {
        if (guiTask != guiPermit || taskExecutor != Thread.currentThread() || internal || phase != Phase.IDLE)
            throw new IllegalStateException("Internal execution requires the exact running task");
        internal = true;
        try {
            return operation.get();
        } finally {
            internal = false;
        }
    }

    boolean submit(Supplier<T> operation) {
        return submit(operation, null, false);
    }

    /** Grouped owners reserve the same task slot until their coordinator dispatches the group and joins each owner. */
    boolean submit(Supplier<T> operation, VehicleTaskGroup group, boolean vehicle) {
        rejectRecursiveCall();
        awaitTask();
        if (retired || endingUse)
            return false;
        Callable<T> work = () -> {
            taskExecutor = Thread.currentThread();
            try {
                return operation.get();
            } finally {
                taskExecutor = null;
            }
        };
        if (group != null) {
            asyncTask = group.add(executor, work, vehicle);
            return true;
        }
        var task = new FutureTask<>(work);
        asyncTask = task;
        try {
            executor.execute(task);
        } catch (RuntimeException | Error failure) {
            asyncTask = null;
            throw failure;
        }
        return true;
    }

    /**
     * Drains the ordinary task's corresponding get before clearing the task slot.
     *
     * <p>
     * Failure: interruption delays the handoff instead of abandoning it. The interrupt flag is restored. Task failure
     * enters taskFailure only after all task cleanup completes and the slot is cleared.
     */
    T awaitTask() {
        return awaitTask(false);
    }

    /** Only an entity render's demand wait may claim queued ordinary work. */
    T awaitTaskForRender() {
        return awaitTask(true);
    }

    private void claimForRender(FutureTask<T> task) {
        var claimed = task instanceof VehicleTaskGroup.Member<?> member ? member.claim()
            : executor.tryTakeQueued(task) ? task : null;
        if (claimed == null)
            return;
        // The waiter's interrupt is not a cancellation request for the claimed task.
        boolean waitingInterrupted = Thread.interrupted();
        try {
            if (claimed instanceof VehicleTaskGroup group)
                group.runClaimed();
            else
                claimed.run();
        } finally {
            if (waitingInterrupted)
                Thread.currentThread().interrupt();
        }
    }

    private T awaitTask(boolean forRender) {
        assertPublicAccess();
        var task = asyncTask;
        if (task == null) {
            if (phase == Phase.CALL || phase == Phase.CANDIDATE)
                throw new IllegalStateException("An entity call cannot join itself");
            return null;
        }
        if (forRender)
            claimForRender(task);
        boolean interrupted = false;
        Throwable failure = null;
        T result = null;
        try {
            for (;;) {
                try {
                    result = task.get();
                    break;
                } catch (InterruptedException pending) {
                    interrupted = true;
                } catch (ExecutionException failed) {
                    failure = failed.getCause();
                    break;
                }
            }
            asyncTask = null;
            if (task instanceof VehicleTaskGroup.Member<?> member && member.rejection != null)
                failure = CleanupFailures.merge(failure, member.rejection);
            if (failure != null)
                taskFailure.accept(failure);
            return result;
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }

    /**
     * The frame owns single submission, rejection and the completion barrier. Even inline execution retains the
     * reservation until the main thread completes the batch.
     */
    void reserveGuiTask(Object permit) {
        rejectRecursiveCall();
        if (retired || endingUse || hasTask())
            throw new IllegalStateException("GUI reservation requires an active idle GUI owner");
        guiTask = Objects.requireNonNull(permit);
    }

    void runGuiTask(Object permit, Runnable operation) {
        if (guiTask == null || guiTask != permit || taskExecutor != null)
            throw new IllegalStateException("GUI execution requires its reservation");
        taskExecutor = Thread.currentThread();
        try {
            operation.run();
        } finally {
            taskExecutor = null;
        }
    }

    void releaseGuiTask(Object permit) {
        assertMainThread();
        if (guiTask == null || guiTask != permit || taskExecutor != null)
            throw new IllegalStateException("GUI handoff requires an inactive reservation");
        guiTask = null;
    }

    /** The frame already owns the original failure. Only additional failures need to cross back to it. */
    void completeGuiTask(Object permit, Throwable failure) {
        releaseGuiTask(permit);
        Throwable cleanup = null;
        if (failure != null) {
            try {
                taskFailure.accept(failure);
            } catch (RuntimeException | Error translated) {
                if (translated != failure)
                    cleanup = translated;
            }
        }
        if (endingUse) {
            try {
                endUse();
            } catch (RuntimeException | Error error) {
                cleanup = appendGuiFailure(cleanup, error);
            }
        }
        if (cleanup instanceof RuntimeException runtime)
            throw runtime;
        if (cleanup instanceof Error error)
            throw error;
    }

    void endInstallationUse() {
        if (!internal) {
            endUse();
        } else {
            assertInstallationAccess();
            endingUse = true;
            if (guiTask == null)
                runtime.seal();
        }
    }

    static Throwable appendGuiFailure(Throwable primary, Throwable next) {
        return appendFailure(primary, next, true);
    }

    static Throwable appendFailure(Throwable primary, Throwable next, boolean promoteOutOfMemory) {
        if (primary == null)
            return next;
        if (fatal(next, promoteOutOfMemory) && !fatal(primary, promoteOutOfMemory)) {
            next.addSuppressed(primary);
            return next;
        }
        if (next != primary)
            primary.addSuppressed(next);
        return primary;
    }

    private static boolean fatal(Throwable failure, boolean promoteOutOfMemory) {
        return failure instanceof ThreadDeath
            || failure instanceof VirtualMachineError && (promoteOutOfMemory || !(failure instanceof OutOfMemoryError));
    }
}
