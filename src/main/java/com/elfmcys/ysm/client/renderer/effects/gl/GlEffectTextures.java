package com.elfmcys.ysm.client.renderer.effects.gl;

import com.elfmcys.ysm.client.GlOwner;
import com.elfmcys.ysm.client.GlOwner.Kind;
import com.elfmcys.ysm.client.renderer.trace.RenderTrace;
import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.model.resource.client.render.EffectImages.Binding;
import com.elfmcys.ysm.model.resource.client.render.EffectImages.Image;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EffectColorSpace;
import com.elfmcys.ysm.util.Closeable;
import java.lang.ref.Reference;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.resource.client.render.EffectImages.Content;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;

import static com.elfmcys.ysm.util.CleanupFailures.attemptCleanup;
import static com.elfmcys.ysm.util.CleanupFailures.throwCleanupFailure;
import static org.lwjgl.opengl.GL41C.*;

/**
 * Shared decode per admitted content and independent lifetime per device representation. Only the render thread can
 * hold or release a reference. A submitted worker keeps its own encoded input until it exits.
 * <p>
 * Seam: [model images](docs/architecture/model-management/client-resources/overview.md#特效图像).
 */
public final class GlEffectTextures implements Closeable {
    private final EffectPreparation queue;

    public record Key(Hash256 container, boolean required, Content content) {
    }

    private final HashMap<Key, Entry> entries = new HashMap<>();
    private final LinkedHashSet<Entry> pending = new LinkedHashSet<>();
    private final LinkedHashSet<Representation> waiting = new LinkedHashSet<>();

    public GlEffectTextures(EffectPreparation queue) {
        this.queue = queue;
    }

    public Representation retain(Key key, Binding binding, Runnable settled) {
        var entry = entries.computeIfAbsent(key, k -> new Entry(k, binding.image()));
        var rep = entry.get(binding);
        if (RenderTrace.enabled()
            && (rep.users != 0 || rep.pins != 0 || entry.pixels != null || pending.contains(entry)))
            entry.event("Shared", rep.format);
        rep.users++;
        if (rep.name != 0 || rep.failed || entry.decodeFailed)
            settled.run();
        else {
            rep.listeners.add(settled);
            if (entry.pixels != null)
                waiting.add(rep);
        }
        return rep;
    }

    /** Publish a stable set of results before any further admissions or transfers. */
    public void harvest() {
        var iterator = pending.iterator();
        while (iterator.hasNext()) {
            var entry = iterator.next();
            var job = entry.job;
            if (job == null || !job.complete)
                continue;
            iterator.remove();
            if (RenderTrace.enabled())
                entry.harvestTrace(job.failed || job.pixels == null ? 1 : 0);
            if (job.failed) {
                entry.decodeFailed = true;
                entry.color.notifyUsers();
                entry.data.notifyUsers();
                entry.trim();
            } else if (job.pixels == null) {
                entry.withdraw(queue);
                // A cancelled decoder has no result. Keep its place ahead of newly admitted images.
                retry.add(entry);
            } else {
                entry.pixels = job.pixels;
                if (entry.color.needsPixels())
                    waiting.add(entry.color);
                if (entry.data.needsPixels())
                    waiting.add(entry.data);
            }
        }
        while (!retry.isEmpty()) {
            var entry = retry.getFirst();
            if (!entry.enqueue())
                break;
            retry.removeFirst();
        }
    }

    private final java.util.ArrayDeque<Entry> retry = new java.util.ArrayDeque<>();

    public boolean hasPending() {
        return !waiting.isEmpty();
    }

    public void advance(GlStateGuard guard) {
        while (!waiting.isEmpty()) {
            var first = waiting.iterator().next();
            if (!first.submit(guard))
                break;
        }
    }

    public final class Representation {
        private final Entry entry;
        private final int format;
        private final LinkedHashSet<Runnable> listeners = new LinkedHashSet<>();
        private long session;
        private long resource;
        private long job;
        private GlOwner owner;
        private int name;
        private int users;
        private int pins;
        private boolean failed;

        private long traceId() {
            if (session != RenderTrace.session()) {
                session = RenderTrace.session();
                resource = RenderTrace.id();
                job = 0;
            }
            return resource;
        }

        public void traceDemand(long source, int slot) {
            long id = traceId();
            if (needsPixels())
                job = entry.demandJob();
            RenderTrace.event("Demand", source, id, job, 0, slot);
        }

        private Representation(Entry entry, int format) {
            this.entry = entry;
            this.format = format;
        }

        private boolean needsPixels() {
            return users > 0 && name == 0 && !failed && !entry.decodeFailed;
        }

        public boolean ready() {
            return name != 0 && !entry.retired;
        }

        public boolean enqueue() {
            return !needsPixels() || entry.enqueue();
        }

        private void notifyUsers() {
            for (var listener : listeners)
                listener.run();
            listeners.clear();
        }

        private boolean submit(GlStateGuard guard) {
            if (!queue.upload(entry.peakBytes())) {
                if (RenderTrace.enabled())
                    RenderTrace.event("Deferred", 0, traceId(), entry.traceJob(), entry.peakBytes(), 6);
                return false;
            }
            long start = System.nanoTime();
            try (var span = RenderTrace.enabled() ? RenderTrace.begin("ImageUpload", true) : null) {
                if (span != null) {
                    long id = traceId();
                    job = entry.traceJob();
                    span.work(0, id, job, entry.peakBytes(), format);
                    span.draw(0, 0, 0, entry.image.content.width(), entry.image.content.height(), GL_RGBA, format, 0);
                }
                owner = GlOwner.require();
                name = upload(owner, guard, entry.image, entry.pixels, format);
                failed = name == 0;
                if (failed && span != null)
                    span.work(0, resource, job, 0, -1);
            } finally {
                queue.budget.charge(start);
            }
            waiting.remove(this);
            entry.trim();
            notifyUsers();
            return true;
        }

        public Pin pin() {
            if (entry.retired || name == 0)
                throw new IllegalStateException("Missing effect representation");
            pins++;
            return new Pin(this);
        }

        public void release(Runnable settled) {
            listeners.remove(settled);
            if (--users == 0) {
                waiting.remove(this);
                entry.trim();
            }
        }

        private void collect() {
            if (pins == 0 && (entry.retired || users == 0)) {
                if (name != 0)
                    owner.retire(Kind.TEXTURE, name);
                owner = null;
                if (RenderTrace.enabled() && session == RenderTrace.session())
                    RenderTrace.event("Retire", 0, resource, job, 0, format);
                name = 0;
                failed = false;
                session = resource = job = 0;
            }
        }
    }

    private static int upload(GlOwner owner, GlStateGuard guard, Image image, NativeStorage pixels, int format) {
        guard.touchUnit(0);
        int name = glGenTextures();
        if (name == 0)
            return 0;
        boolean accepted = false;
        try {
            glBindTexture(GL_TEXTURE_2D, name);
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, 0);
            try (var ignored = PixelUnpackGuard.open()) {
                glTexImage2D(GL_TEXTURE_2D, 0, format, image.content.width(), image.content.height(), 0, GL_RGBA,
                    GL_UNSIGNED_BYTE, pixels.nio());
            }
            // A fresh name has no previous storage that could mask allocation failure.
            if (glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH) != image.content.width()
                || glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_INTERNAL_FORMAT) != format)
                return 0;
            accepted = true;
            return name;
        } catch (RuntimeException rejected) {
            return 0;
        } finally {
            Reference.reachabilityFence(pixels);
            if (!accepted)
                owner.retire(Kind.TEXTURE, name);
        }
    }

    /** Invalidate old qualifications, keeping already pinned names alive until the frame returns them. */
    public void reload() {
        if (entries.isEmpty())
            return;
        Throwable failure = null;
        for (var entry : List.copyOf(entries.values()))
            failure = attemptCleanup(failure, entry::close);
        throwCleanupFailure(failure);
    }

    @Override
    public void close() {
        reload();
    }

    public static final class Pin implements Closeable {
        private Representation rep;
        private EffectPreparation.TraceUse trace;

        public void trace(EffectPreparation.TraceUse use) {
            trace = use;
        }

        private Pin(Representation rep) {
            this.rep = rep;
        }

        public void traceSelect() {
            if (RenderTrace.enabled() && trace != null)
                trace.select(traceId(), rep.job, rep.format);
        }

        public long traceId() {
            return rep.traceId();
        }

        public void traceDraw() {
            if (trace != null)
                trace.draw(traceId(), rep.job, rep.format);
        }

        public int id() {
            return rep == null || rep.entry.retired ? 0 : rep.name;
        }

        @Override
        public void close() {
            var current = rep;
            rep = null;
            if (current != null && --current.pins == 0)
                current.entry.trim();
        }
    }

    private final class Entry extends EffectPreparation.Request<EffectImageDecode> implements Closeable {
        final Key key;
        final Image image;
        final Representation color = new Representation(this, GL_SRGB8_ALPHA8);
        final Representation data = new Representation(this, GL_RGBA8);
        NativeStorage pixels;
        boolean retired;
        boolean decodeFailed;

        Entry(Key key, Image image) {
            this.key = key;
            this.image = image;
        }

        @Override
        long peakBytes() {
            return 4L * image.content.width() * image.content.height();
        }

        @Override
        EffectImageDecode createJob() {
            return new EffectImageDecode(image.source);
        }

        Representation get(Binding binding) {
            return binding.space() == EffectColorSpace.COLOR ? color : data;
        }

        boolean enqueue() {
            if (pixels != null || pending.contains(this))
                return true;
            if (!queue.offer(this))
                return false;
            pending.add(this);
            return true;
        }

        void trim() {
            color.collect();
            data.collect();
            if (!retired && (color.needsPixels() || data.needsPixels()))
                return;
            pixels = null;
            pending.remove(this);
            retry.remove(this);
            withdraw(queue);
            endJob();
            if (!retired && color.users + data.users == 0 && color.name == 0 && data.name == 0)
                close();
        }

        @Override
        public void close() {
            if (retired)
                return;
            if (RenderTrace.enabled())
                event("Retire", -1);
            retired = true;
            entries.remove(key, this);
            waiting.remove(color);
            waiting.remove(data);
            color.listeners.clear();
            data.listeners.clear();
            trim();
        }
    }
}
