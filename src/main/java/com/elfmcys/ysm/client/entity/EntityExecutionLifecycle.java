package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.animation.FrameEffects;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.util.CleanupFailures;
import com.elfmcys.ysm.util.ResponsiveExecutor;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Serializes public lifecycle operations, owner execution, candidate activation, and draw borrows.
 *
 * <p>
 * Invariant: a task retains the owner's private state until its corresponding get or GUI join. A completed future
 * remains a task until that handoff. A GUI reservation seals the owner immediately.
 *
 * <p>
 * Execution: lifecycle operations require the main thread. Only the recorded worker or the exact executing GUI permit
 * can enter its internal window. These rules do not synchronize live host inputs.
 *
 * <p>
 * Seam: establishes [execution authority and task handoff](docs/architecture/animation/entity-lifecycle.md#执行权与任务交接).
 */
final class EntityExecutionLifecycle {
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
    private FutureTask<Object> asyncTask;
    // Identity checks use the executing thread's own writes; task handoff publishes owner state.
    private Thread asyncExecutor;
    private boolean worldInternal;
    private GuiTask<?> guiTask;
    private int guiInternalDepth;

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
            throw new IllegalStateException("Entity GUI task requires its explicit join");
        if (asyncExecutor == Thread.currentThread())
            throw new IllegalStateException("Entity animation cannot reenter its public lifecycle");
    }

    void assertStateAccess() {
        var task = guiTask;
        if (task != null) {
            task.assertExecuting();
        } else if (asyncTask != null) {
            if (Thread.currentThread() != asyncExecutor)
                throw new IllegalStateException("Entity state requires its task get");
        } else {
            assertMainThread();
        }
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
        if (guiTask == null) {
            if (!worldInternal || asyncExecutor != Thread.currentThread())
                assertRuntimePublicAccess();
        } else {
            guiTask.assertExecuting();
            if (guiInternalDepth == 0)
                throw new IllegalStateException("GUI installation requires its internal execution entry");
        }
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
        return scoped(Phase.CALL, operation);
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
        if (asyncExecutor != Thread.currentThread() || worldInternal || phase != Phase.IDLE)
            throw new IllegalStateException("World execution requires the exact running task");
        worldInternal = true;
        try {
            return operation.get();
        } finally {
            worldInternal = false;
        }
    }

    <R> boolean submit(Supplier<R> operation) {
        rejectRecursiveCall();
        awaitTask();
        if (retired || endingUse)
            return false;
        var task = new FutureTask<Object>(() -> {
            asyncExecutor = Thread.currentThread();
            try {
                return operation.get();
            } finally {
                asyncExecutor = null;
            }
        });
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
    void awaitTask() {
        awaitTask(false);
    }

    /** Only an entity render's demand wait may claim queued ordinary work. */
    void awaitTaskForRender() {
        awaitTask(true);
    }

    private void awaitTask(boolean forRender) {
        assertPublicAccess();
        var task = asyncTask;
        if (task == null) {
            if (phase == Phase.CALL || phase == Phase.CANDIDATE)
                throw new IllegalStateException("An entity call cannot join itself");
            return;
        }
        if (forRender && executor.tryTakeQueued(task)) {
            // The waiter's interrupt is not a cancellation request for the claimed task.
            boolean waitingInterrupted = Thread.interrupted();
            try {
                task.run();
            } finally {
                if (waitingInterrupted)
                    Thread.currentThread().interrupt();
            }
        }
        boolean interrupted = false;
        Throwable failure = null;
        try {
            for (;;) {
                try {
                    task.get();
                    break;
                } catch (InterruptedException pending) {
                    interrupted = true;
                } catch (ExecutionException failed) {
                    failure = failed.getCause();
                    break;
                }
            }
            asyncTask = null;
            if (failure != null)
                taskFailure.accept(failure);
        } finally {
            if (interrupted)
                Thread.currentThread().interrupt();
        }
    }

    /**
     * Reserves exclusive GUI execution before submission and binds the operation to one permit.
     *
     * <p>
     * Requires: the caller must later reject an unstarted, unaccepted task or join the accepted task. The caller must
     * safely publish the reserved task before running it on another thread. Running the task inline does not remove the
     * explicit join obligation.
     */
    <R> GuiTask<R> reserveGuiTask(boolean permitted, Supplier<R> operation) {
        rejectRecursiveCall();
        if (!permitted || retired || endingUse || hasTask())
            throw new IllegalStateException("GUI reservation requires an active idle GUI owner");
        var task = new GuiTask<R>(Objects.requireNonNull(operation));
        guiTask = task;
        return task;
    }

    <R> R inGuiExecution(GuiTask<?> permit, Supplier<R> operation) {
        var task = guiTask;
        if (task == null || task != permit)
            throw new IllegalStateException("GUI execution belongs to another task");
        task.assertExecuting();
        if (phase != Phase.IDLE || guiInternalDepth != 0)
            throw new IllegalStateException("Recursive GUI task execution");
        guiInternalDepth++;
        try {
            return operation.get();
        } finally {
            guiInternalDepth--;
        }
    }

    void endInstallationUse() {
        if (guiTask == null && !worldInternal) {
            endUse();
        } else {
            assertInstallationAccess();
            endingUse = true;
            if (worldInternal)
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

    final class GuiTask<R> implements Runnable {
        private final FutureTask<R> result;
        private Thread executing;
        private boolean started;

        private GuiTask(Supplier<R> operation) {
            result = new FutureTask<>(() -> {
                executing = Thread.currentThread();
                try {
                    return operation.get();
                } finally {
                    executing = null;
                }
            });
        }

        private void assertExecuting() {
            if (guiTask != this || executing != Thread.currentThread())
                throw new IllegalStateException("Entity access requires its exact executing GUI task");
        }

        @Override
        public void run() {
            synchronized (this) {
                if (guiTask != this || started)
                    throw new IllegalStateException("GUI task can enter only once");
                started = true;
            }
            result.run();
        }

        void reject() {
            assertMainThread();
            synchronized (this) {
                if (guiTask != this || started)
                    throw new IllegalStateException("Only an unaccepted GUI task can be rejected");
                guiTask = null;
            }
        }

        R join() {
            assertMainThread();
            synchronized (this) {
                if (guiTask != this || executing == Thread.currentThread())
                    throw new IllegalStateException("GUI task requires its corresponding join");
            }
            boolean interrupted = false;
            Throwable primary = null;
            R value = null;
            try {
                for (;;) {
                    try {
                        value = result.get();
                        break;
                    } catch (InterruptedException pending) {
                        interrupted = true;
                    } catch (ExecutionException failure) {
                        primary = failure.getCause();
                        break;
                    }
                }
                guiTask = null;
                if (primary != null) {
                    try {
                        taskFailure.accept(primary);
                    } catch (RuntimeException | Error failure) {
                        primary = appendGuiFailure(primary, failure);
                    }
                }
                if (endingUse) {
                    try {
                        endUse();
                    } catch (RuntimeException | Error failure) {
                        primary = appendGuiFailure(primary, failure);
                    }
                }
                if (primary instanceof RuntimeException failure)
                    throw failure;
                if (primary instanceof Error failure)
                    throw failure;
                if (primary != null)
                    throw new IllegalStateException("GUI task failed", primary);
                return value;
            } finally {
                if (interrupted)
                    Thread.currentThread().interrupt();
            }
        }
    }
}
