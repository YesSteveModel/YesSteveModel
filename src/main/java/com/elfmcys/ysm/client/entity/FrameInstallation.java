package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.client.animation.FrameEffects;
import com.elfmcys.ysm.client.demand.ClientDemandCoordinator.InstallationResult;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.model.resource.client.ResourceRequest;
import org.jetbrains.annotations.Nullable;

import static com.elfmcys.ysm.util.CleanupFailures.attemptCleanup;
import static com.elfmcys.ysm.util.CleanupFailures.throwCleanupFailure;

/** A frame owns the Ready lease until it is handed to the binding, even when submission is rejected. */
final class FrameInstallation implements AutoCloseable {
    private final ResourceRequest request;
    private final Object operation;
    private final @Nullable ModelContent content;
    private final AnimatableEntity.RoleInstallation role;
    private final boolean fallback;
    private ResourceLease lease;

    FrameInstallation(ResourceRequest request, Object operation, @Nullable ModelContent content,
        AnimatableEntity.RoleInstallation role, ResourceLease lease, boolean fallback) {
        this.request = request;
        this.operation = operation;
        this.content = content;
        this.role = role;
        this.lease = lease;
        this.fallback = fallback;
    }

    boolean hasPhysics() {
        return lease.poll() instanceof AcquireResult.Ready ready && ready.target().physics() != null;
    }

    InstallationResult install(AnimatableEntity<?> owner) {
        var owned = lease;
        var binding = owner.modelBinding;
        var scope = owner.demandScope;
        EntityModelBinding.ResourceFactory prepare =
            (target, ignored) -> binding.prepareInstallation(owner, target, request.requestedTexture(), role);
        Runnable delivered = () -> FrameEffects.publish(() -> {
            Throwable failure = owner.world == null ? null : attemptCleanup(null, owner.world::reconcileWorldModelUse);
            failure = attemptCleanup(failure, owned::recordDelivery);
            // A first-frame registration can finish while this delivery is waiting for the other readers.
            var installed = binding.resourceHolder();
            var receiver = scope == null && owner.world != null && installed != null && installed.lease() == owned
                ? owner.demandScope : scope;
            if (receiver != null && !receiver.isClosed()) {
                failure = attemptCleanup(failure, () -> receiver.reportInstalledUse(request));
                failure = attemptCleanup(failure, () -> receiver.observeWorldInstallation(request, content, operation));
            }
            throwCleanupFailure(failure);
        });
        var trace = owner.traceContext();
        var entityId = owner.entity.getId();
        lease = null;
        return binding.acceptWorld(request, owned, content, operation, fallback, prepare, trace, entityId, false,
            delivered);
    }

    @Override
    public void close() {
        if (lease != null) {
            var unused = lease;
            lease = null;
            EntityModelBinding.releaseWorldLease(unused);
        }
    }
}
