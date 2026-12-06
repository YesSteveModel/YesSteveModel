package com.elfmcys.ysm.client.texture;

import com.elfmcys.ysm.diagnostics.TraceContext;
import com.elfmcys.ysm.diagnostics.TextureTrace;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.texture.AbstractTexture;

/** Texture allocation follows the original request through host reload and render-thread release. */
public abstract class ResourceTexture extends AbstractTexture {
    final TraceContext trace;
    final Object identity;

    ResourceTexture(TraceContext trace, Object identity) {
        this.trace = trace;
        this.identity = identity;
    }

    public final void report(TextureTrace event) {
        event.report(trace, identity);
    }

    @Override
    public final void releaseId() {
        if (!RenderSystem.isOnRenderThread()) {
            RenderSystem.recordRenderCall(this::releaseId);
            report(TextureTrace.GPU_QUEUED);
        } else if (id != -1) {
            super.releaseId();
            report(TextureTrace.GPU_RELEASED);
        }
    }
}
