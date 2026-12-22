package com.elfmcys.ysm.client.demand;

import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import com.elfmcys.ysm.model.resource.client.work.WorkPriority;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;

/**
 * Advances one consumer's demand without waiting for its asynchronous acquisitions.
 *
 * <p>
 * <b>Execution:</b> The demand owner serializes advance, inspection and close. A shared preparation does not merge this
 * consumer's lease or failure with another use.
 *
 * <p>
 * <b>Ownership:</b> This object owns every acquisition until advance returns its Ready lease. The receiving consumer
 * then owns closure. Readiness only transfers a retained use; the accepting receiver commits delivery. Closing the
 * demand cancels only untransferred interests; the resource owner terminates its own work and unadopted results.
 *
 * <p>
 * <b>Seam:</b> [independent demand reception](docs/architecture/model-management/demand/overview.md#用途准备与独立接收).
 */
public final class ModelResourceDemand implements AutoCloseable {
    public enum Mode {
        READY, OFFLINE, ONLINE
    }

    public interface Access {
        boolean permitsAcquisition(ResourceRequest request);

        Optional<ResourceLease> findReady(ResourceRequest request);

        ResourceLease getOrStartOffline(ResourceRequest request, WorkPriority priority);

        ResourceLease getOrStart(ResourceRequest request, WorkPriority priority);
    }

    private final Access access;
    private final ResourceRequest request;
    private final WorkPriority priority;
    private ResourceLease lease;
    private Mode attempted;
    private Throwable failure;
    private boolean mayRetryOnline;
    private boolean onlineRecoveryAttempted;
    private boolean denied;
    private IllegalStateException denial;
    private boolean closed;

    public ModelResourceDemand(Access access, ResourceRequest request) {
        this(access, request, WorkPriority.BACKGROUND);
    }

    public ModelResourceDemand(Access access, ResourceRequest request, WorkPriority priority) {
        this.access = Objects.requireNonNull(access, "access");
        this.request = Objects.requireNonNull(request, "request");
        this.priority = Objects.requireNonNull(priority, "priority");
    }

    public @Nullable Throwable failure() {
        return failure;
    }

    public boolean denied() {
        return denied;
    }

    /** Consumers can report a stable rejection without treating it as content or transport failure. */
    public @Nullable Throwable failureOrDenial() {
        if (!denied)
            return failure;
        if (denial == null)
            denial = new IllegalStateException("Current content policy denies new model use");
        return denial;
    }

    public ResourceRequest request() {
        return request;
    }

    public boolean hasUnfinishedWork() {
        return lease != null;
    }

    /** Ready lookup alone does not count as an admitted preparation attempt. */
    public boolean hasAttemptedPreparation() {
        return attempted != null;
    }

    /** A successor can reuse the interest while it can still deliver for this use. */
    public boolean canContinue() {
        if (lease == null || !lease.isCurrent(request))
            return false;
        var result = lease.poll();
        return result instanceof AcquireResult.Pending || result instanceof AcquireResult.Ready;
    }

    /**
     * Tries the allowed acquisition level and transfers at most one Ready lease. A lower level retires an incompatible
     * pending attempt. A prior local failure does not prevent reuse of a Ready target produced by another consumer.
     *
     * @param allowed the non-null maximum acquisition level permitted by current demand admission
     * @return an independently owned Ready lease, or null when closed, pending, denied, absent or failed; inspect
     *         {@link #failure()} and {@link #denied()} to distinguish recorded rejection or failure
     */
    public @Nullable ResourceLease advance(Mode allowed) {
        if (closed)
            return null;
        try {
            if (attempted != null && allowed.ordinal() < attempted.ordinal()) {
                replaceLease(null);
                attempted = null;
            }
            var ready = takeReady();
            if (ready != null)
                return ready;
            // Polling can retire a cancelled interest. Recheck before looking for a replacement in the same tick.
            if (lease == null && !access.permitsAcquisition(request)) {
                if (failure instanceof CancellationException)
                    failure = null;
                denied = true;
                attempted = null;
                return null;
            }
            denied = false;
            if (lease == null || attempted == Mode.OFFLINE) {
                var published = access.findReady(request).orElse(null);
                if (published != null) {
                    replaceLease(published);
                    ready = takeReady();
                }
            }
            var retryOnline = allowed == Mode.ONLINE && mayRetryOnline;
            if (ready != null || failure != null && !retryOnline)
                return ready;
            if (allowed == Mode.READY || !retryOnline && attempted != null && attempted.ordinal() >= allowed.ordinal())
                return null;
            if (lease != null && !access.permitsAcquisition(request))
                return null;
            if (retryOnline) {
                onlineRecoveryAttempted = true;
                mayRetryOnline = false;
                failure = null;
            }

            attempted = allowed;
            var next = switch (allowed) {
                case OFFLINE -> access.getOrStartOffline(request, priority);
                case ONLINE -> access.getOrStart(request, priority);
                case READY -> throw new IllegalStateException("Ready acquisition was already inspected");
            };
            // Receiving use is established before the old use can release the last retained target.
            replaceLease(next);
            return takeReady();
        } catch (RuntimeException error) {
            recordFailure(error, false);
            replaceLease(null);
            return null;
        }
    }

    private @Nullable ResourceLease takeReady() {
        if (lease == null)
            return null;
        if (!lease.isCurrent(request)) {
            recordFailure(new CancellationException("Resource owner is no longer current"), false);
            replaceLease(null);
            return null;
        }
        var result = lease.poll();
        if (result instanceof AcquireResult.Ready) {
            var ready = lease;
            lease = null;
            failure = null;
            mayRetryOnline = false;
            onlineRecoveryAttempted = false;
            return ready;
        }
        if (result instanceof AcquireResult.Failed failed) {
            recordFailure(failed.failure().cause(), failed.failure().offlineCorruption());
            replaceLease(null);
        } else if (result instanceof AcquireResult.Missing) {
            replaceLease(null);
        } else if (result instanceof AcquireResult.Ended) {
            recordFailure(new CancellationException("Resource use ended"), false);
            replaceLease(null);
        }
        return null;
    }

    private void recordFailure(Throwable error, boolean offlineCorruption) {
        failure = error;
        mayRetryOnline = !onlineRecoveryAttempted && (attempted == Mode.OFFLINE || offlineCorruption);
    }

    private void replaceLease(@Nullable ResourceLease next) {
        var previous = lease;
        lease = next;
        if (previous != null)
            previous.close();
    }

    @Override
    public void close() {
        closed = true;
        replaceLease(null);
    }

}
