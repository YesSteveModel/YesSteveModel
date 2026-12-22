package com.elfmcys.ysm.client.texture;

import com.elfmcys.ysm.client.GlOwner;
import com.elfmcys.ysm.diagnostics.TraceContext;
import net.minecraft.server.packs.resources.ResourceManager;
import java.io.IOException;
import java.io.UncheckedIOException;
import com.elfmcys.ysm.diagnostics.TextureTrace;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.texture.AbstractTexture;

/** Texture allocation follows the original request through host reload and render-thread release. */
public abstract class ResourceTexture extends AbstractTexture {
    final TraceContext trace;
    final Object identity;

    private record Allocation(GlOwner owner, int name) {
    }

    private volatile Allocation allocation;
    private boolean needsPixels;

    ResourceTexture(TraceContext trace, Object identity) {
        this.trace = trace;
        this.identity = identity;
    }

    @Override
    public void load(ResourceManager resourceManager) throws IOException {
        loadPixels();
    }

    abstract void loadPixels() throws IOException;

    /** A retained host mapping can outlive every GL name in its original context. */
    @Override
    public final int getId() {
        var owner = GlOwner.require();
        var old = allocation;
        if (old != null && owner != old.owner()) {
            release(old);
            needsPixels = true;
        }
        if (needsPixels) {
            try {
                loadPixels();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
            return currentName() ? id : 0;
        }
        if (allocation == null)
            allocation = new Allocation(owner, super.getId());
        return id;
    }

    final boolean currentName() {
        var owner = GlOwner.current();
        var active = allocation;
        return active != null && owner == active.owner();
    }

    /** Clear the old name before the host uploader calls getId again. */
    final void beginUpload() {
        var old = allocation;
        if (old != null) {
            if (!currentName())
                release(old);
            else {
                // An asynchronous release may still be queued for the previous upload of this name.
                allocation = new Allocation(old.owner(), old.name());
            }
        }
        needsPixels = false;
    }

    public final void report(TextureTrace event) {
        event.report(trace, identity);
    }

    @Override
    public final void releaseId() {
        var old = allocation;
        if (!RenderSystem.isOnRenderThread()) {
            if (old != null) {
                RenderSystem.recordRenderCall(() -> release(old));
                report(TextureTrace.GPU_QUEUED);
            }
        } else {
            release(old);
        }
    }

    private void release(Allocation old) {
        GlOwner.current();
        if (old == null || old != allocation)
            return;
        id = -1;
        allocation = null;
        old.owner().retire(GlOwner.Kind.HOST_TEXTURE, old.name());
        report(TextureTrace.GPU_RELEASED);
    }
}
