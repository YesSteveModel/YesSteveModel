package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.buffer.SharedNativeBuffer;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.natives.image.ImageInput;
import com.elfmcys.ysm.natives.image.ImageSource;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

/** One independently releasable use of a decoded preview backing. */
public final class PreviewPixels implements ImageInput {
    private final Backing backing;
    private boolean closed;

    private PreviewPixels(Backing backing) {
        this.backing = backing;
    }

    public int width() {
        return backing.width;
    }

    public int height() {
        return backing.height;
    }

    public synchronized PreviewPixels acquire() {
        if (closed)
            throw new IllegalStateException("Preview pixels are closed");
        synchronized (backing) {
            if (backing.retired || backing.owner.closed)
                throw new IllegalStateException("Preview pixel owner is closed");
            backing.references++;
        }
        return new PreviewPixels(backing);
    }

    public void borrow(Consumer<ByteBuffer> consumer) {
        synchronized (this) {
            if (closed)
                throw new IllegalStateException("Preview pixels are closed");
            synchronized (backing) {
                if (backing.retired || backing.owner.closed)
                    throw new IllegalStateException("Preview pixel owner is closed");
                backing.borrows++;
            }
        }
        try {
            var data = backing.pixels.nio();
            consumer.accept(data.asReadOnlyBuffer().order(data.order()));
        } finally {
            synchronized (backing) {
                backing.borrows--;
                backing.releaseIfUnused();
            }
        }
    }

    @Override
    public synchronized void close() {
        if (closed)
            return;
        closed = true;
        synchronized (backing) {
            backing.references--;
            backing.releaseIfUnused();
        }
    }

    /** Retires decoded backings without turning their size into admission policy. */
    public static final class Owner implements AutoCloseable {
        private final Set<Backing> backings = new HashSet<>();
        private volatile boolean closed;

        /** Prepares decoded pixels once and keeps a direct view of immutable RGBA already in native storage. */
        public PreviewPixels prepare(ImageSource source) throws IOException {
            try (var image = source.open()) {
                var width = image.width();
                var height = image.height();
                var pixelCount = (long)width * height;
                if (width <= 0 || height <= 0 || pixelCount > UniBuffer.MAX_SIZE / 4)
                    throw AssetLoadException.content("Display image dimensions exceed the pixel buffer range");
                if (image.format() == Image.Format.RGBA) {
                    var data = image.data();
                    if (data.size() != pixelCount * 4)
                        throw AssetLoadException.content("RGBA byte count does not match the image dimensions");
                    if (data instanceof SharedNativeBuffer nativeView)
                        return adoptView(nativeView, width, height);
                }
                var decoded = image.format() == Image.Format.RGBA ? image.data().copyNative() : image.decodeToBuffer();
                try {
                    return adopt(decoded, width, height);
                } catch (RuntimeException | Error failure) {
                    decoded.close();
                    throw failure;
                }
            } catch (Image.MediaRejection invalidMedia) {
                throw AssetLoadException.content("Display image media is invalid", invalidMedia);
            }
        }

        /** A rejected adoption leaves buffer ownership with the caller. */
        public PreviewPixels adopt(NativeStorage pixels, int width, int height) {
            return adoptView(pixels, width, height);
        }

        private synchronized PreviewPixels adoptView(UniBuffer pixels, int width, int height) {
            if (closed)
                throw new IllegalStateException("Preview pixel owner is closed");
            var pixelCount = (long)width * height;
            if (width <= 0 || height <= 0 || pixelCount > UniBuffer.MAX_SIZE / 4 || pixels.size() != pixelCount * 4)
                throw new IllegalArgumentException("Preview pixels do not match their dimensions");
            var backing = new Backing(pixels, width, height, this);
            var result = new PreviewPixels(backing);
            backings.add(backing);
            return result;
        }

        private synchronized void release(Backing backing) {
            backings.remove(backing);
        }

        @Override
        public void close() {
            Set<Backing> current;
            synchronized (this) {
                closed = true;
                current = Set.copyOf(backings);
            }
            current.forEach(Backing::retire);
        }
    }

    private static final class Backing {
        private UniBuffer pixels;
        private final int width;
        private final int height;
        private final Owner owner;
        private int references = 1;
        private int borrows;
        private boolean retired;
        private boolean released;

        private Backing(UniBuffer pixels, int width, int height, Owner owner) {
            this.pixels = pixels;
            this.width = width;
            this.height = height;
            this.owner = owner;
        }

        private synchronized void retire() {
            retired = true;
            releaseIfUnused();
        }

        private void releaseIfUnused() {
            if (!released && borrows == 0 && (references == 0 || retired)) {
                released = true;
                var closing = pixels;
                pixels = null;
                try {
                    if (closing instanceof NativeStorage owned)
                        owned.close();
                } finally {
                    owner.release(this);
                }
            }
        }
    }
}
