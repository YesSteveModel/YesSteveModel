package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.model.resource.client.AcquireResult;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.model.resource.client.ResourceLease;
import com.elfmcys.ysm.util.Closeable;
import java.util.function.Consumer;

/** Identity of a drawable target. Replacing a texture ends this lease even when the animation session survives. */
final class ResourceHolder implements Closeable {
    private final Consumer<ResourceLease> release;
    private ResourceLease lease;
    ModelRenderTarget model;

    ResourceHolder(ResourceLease lease, Consumer<ResourceLease> release) {
        if (!(lease.poll() instanceof AcquireResult.Ready ready))
            throw new IllegalArgumentException("Installation requires a Ready lease");
        this.model = ready.target();
        this.lease = lease;
        this.release = release;
    }

    ResourceLease lease() {
        return lease;
    }

    @Override
    public void close() {
        var previous = lease;
        lease = null;
        model = null;
        if (previous != null)
            release.accept(previous);
    }
}
