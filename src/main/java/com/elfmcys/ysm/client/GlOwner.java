package com.elfmcys.ysm.client;

import com.mojang.blaze3d.platform.TextureUtil;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.function.IntConsumer;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL41C;
import org.lwjgl.opengl.GLCapabilities;

/**
 * Render thread only. Physical deletion can run during rollback, before the next model write window. A return to the
 * same window and capabilities recovers deletion rights, never the old render plan.
 */
public final class GlOwner {
    public enum Kind {
        HOST_TEXTURE(TextureUtil::releaseTextureId), TEXTURE(GL41C::glDeleteTextures),
        FRAMEBUFFER(GL41C::glDeleteFramebuffers), VERTEX_ARRAY(GL41C::glDeleteVertexArrays),
        BUFFER(GL41C::glDeleteBuffers), SAMPLER(GL41C::glDeleteSamplers), PROGRAM(GL41C::glDeleteProgram),
        SHADER(GL41C::glDeleteShader), QUERY(GL41C::glDeleteQueries);

        private final IntConsumer delete;

        Kind(IntConsumer delete) {
            this.delete = delete;
        }
    }

    private static final int LIMIT = 8;
    private static final Kind[] KINDS = Kind.values();
    // A pin may outlive the last batch. Keep a weak index so its eventual return joins the right owner.
    private static final ArrayList<WeakReference<GlOwner>> live = new ArrayList<>();
    private static final LinkedHashSet<GlOwner> pending = new LinkedHashSet<>();
    private static GlOwner observed;
    private static long changes;
    private static long unconfirmed;
    private static boolean stopped;

    private final long window;
    private final WeakReference<GLCapabilities> table;
    private IntArrayList names;
    private boolean abandoned;

    private GlOwner(long window, GLCapabilities table) {
        this.window = window;
        this.table = new WeakReference<>(table);
    }

    public static GlOwner require() {
        var owner = current();
        if (owner == null)
            throw new IllegalStateException("No current GL context");
        return owner;
    }

    public static @Nullable GlOwner current() {
        long window = GLFW.glfwGetCurrentContext();
        GLCapabilities table = null;
        if (window != 0) {
            try {
                table = GL.getCapabilities();
            } catch (IllegalStateException missing) {
                // The host has not installed a dispatch table yet.
            }
        }
        if (observed != null && observed.matches(window, table)) {
            if (!pending.isEmpty())
                prune();
            return observed;
        }
        if (observed == null && table == null) {
            if (!pending.isEmpty())
                prune();
            return null;
        }
        changes++;
        observed = null;
        for (int i = live.size() - 1; i >= 0; i--) {
            var owner = live.get(i).get();
            if (owner == null || owner.abandoned || owner.table.refersTo(null))
                live.remove(i);
            else if (owner.matches(window, table))
                observed = owner;
        }
        if (observed != null && pending.remove(observed))
            observed.drain();
        prune();
        if (observed == null && table != null) {
            observed = new GlOwner(window, table);
            live.add(new WeakReference<>(observed));
        }
        return observed;
    }

    static long changes() {
        return changes;
    }

    private boolean matches(long window, GLCapabilities table) {
        return table != null && this.window == window && this.table.refersTo(table);
    }

    private static void prune() {
        var iterator = pending.iterator();
        while (iterator.hasNext()) {
            var owner = iterator.next();
            if (owner.table.refersTo(null)) {
                iterator.remove();
                owner.abandon();
            }
        }
    }

    public void retire(Kind kind, int name) {
        if (name != 0)
            retire(kind, name, current());
    }

    public void retire(Kind kind, int[] names) {
        var here = current();
        if (this == here && kind == Kind.QUERY) {
            GL41C.glDeleteQueries(names);
            return;
        }
        for (int name : names)
            if (name != 0)
                retire(kind, name, here);
    }

    private void retire(Kind kind, int name, GlOwner here) {
        if (here == this) {
            kind.delete.accept(name);
            return;
        }
        if (stopped || abandoned || table.refersTo(null)) {
            unconfirmed++;
            return;
        }
        if (names == null) {
            if (pending.size() == LIMIT) {
                var oldest = pending.iterator().next();
                pending.remove(oldest);
                oldest.abandon();
            }
            pending.add(this);
            names = new IntArrayList();
        }
        names.add(kind.ordinal());
        names.add(name);
    }

    private void drain() {
        var batch = names;
        names = null;
        for (int i = 0; i < batch.size(); i += 2)
            KINDS[batch.getInt(i)].delete.accept(batch.getInt(i + 1));
    }

    private void abandon() {
        abandoned = true;
        unconfirmed += names.size() / 2;
        names = null;
    }

    static long stop() {
        current();
        stopped = true;
        pending.forEach(GlOwner::abandon);
        pending.clear();
        return unconfirmed;
    }
}
