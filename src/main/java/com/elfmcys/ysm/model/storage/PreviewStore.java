package com.elfmcys.ysm.model.storage;

import com.elfmcys.ysm.buffer.NativeBuffer;
import com.elfmcys.ysm.buffer.BufferStorage;
import com.elfmcys.ysm.buffer.UniBufferIO;
import com.elfmcys.ysm.buffer.SharedNativeBuffer;
import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.diagnostics.TextureTrace;
import com.elfmcys.ysm.natives.storage.NativeArtifactIndex;
import com.elfmcys.ysm.natives.Blake3;
import com.elfmcys.ysm.buffer.SharedBuffer;
import com.elfmcys.ysm.buffer.ArrayStorage;

import com.elfmcys.ysm.YesSteveModel;
import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.UniBuffer;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.natives.image.ImageEncoder;
import com.elfmcys.ysm.natives.image.ImageSource;
import com.elfmcys.ysm.util.ScopeGuard;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Path;
import java.util.function.IntFunction;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;

/**
 * Stores independently replaceable images weakly associated by container ID. A preview proves neither model content
 * identity nor access permission.
 *
 * <p>
 * <b>Invariant:</b> Replacement versions belong to this store and container. An observation is a commit/reuse
 * qualification, not a filesystem lock. A usable in-memory preview can outlive failed optional persistence; strict
 * management commit instead requires persistent replacement through its gate.
 *
 * <p>
 * <b>Execution:</b> Reads and writes use synchronous I/O. Configure the observer before concurrent use. Store methods
 * do not establish the caller's session or management-effect authority.
 *
 * <p>
 * <b>Seam:</b> [preview persistence and effects](docs/architecture/model-management/storage/overview.md#独立图片与提交资格).
 */
public final class PreviewStore implements PreviewStorage {
    public static final int MAX_STORED_BYTES = 16 * 1024 * 1024;
    public static final int MAX_DIMENSION = 4_096;
    public static final long MAX_PIXELS = 16L * 1024 * 1024;

    private final AtomicSharedCache cache;
    private final StorageIndex<? extends NativeArtifactIndex> index;
    private Consumer<Hash256> storedObserver;
    private final java.util.Map<Hash256, Version> versions = new java.util.HashMap<>();

    public PreviewStore(Path cacheRoot, AtomicSharedCache cache, Consumer<Hash256> storedObserver) {
        this(cacheRoot, cache, cache.catalogIndex(), storedObserver);
    }

    public PreviewStore(Path cacheRoot, AtomicSharedCache cache, StorageIndex<? extends NativeArtifactIndex> index) {
        this(cacheRoot, cache, index, ignored -> {
        });
    }

    private PreviewStore(Path cacheRoot, AtomicSharedCache cache, StorageIndex<? extends NativeArtifactIndex> index,
        Consumer<Hash256> storedObserver) {
        Objects.requireNonNull(cacheRoot, "cacheRoot");
        this.cache = Objects.requireNonNull(cache, "cache");
        this.index = Objects.requireNonNull(index);
        this.storedObserver = Objects.requireNonNull(storedObserver, "storedObserver");
    }

    public PreviewStore(Path cacheRoot, AtomicSharedCache cache) {
        this(cacheRoot, cache, ignored -> {
        });
    }

    @Override
    public PreviewStore forBinding(ContentStorageBinding binding) {
        return this;
    }

    public void storedObserver(Consumer<Hash256> observer) {
        storedObserver = Objects.requireNonNull(observer);
    }

    /** Observes replacement authority without reading image bytes. */
    public synchronized Version observe(Hash256 containerId) {
        return versions.computeIfAbsent(containerId, ignored -> new Version());
    }

    public synchronized boolean current(Hash256 containerId, Version version) {
        var current = versions.get(containerId);
        return current != null && version != null && (current == version || current == version.basis);
    }

    private synchronized void replaced(Hash256 containerId, EncodedPreview preview) {
        var version = new Version();
        versions.put(containerId, version);
        preview.version = version;
    }

    public static final class Version {
        private final Version basis;

        private Version() {
            this(null);
        }

        private Version(Version basis) {
            this.basis = basis;
        }
    }

    public Optional<EncodedPreview> load(Hash256 containerId) throws IOException {
        return probe(Objects.requireNonNull(containerId, "containerId"));
    }

    /** Returns owned encoded bytes without interpreting media; a failed cache read returns empty. */
    public Optional<NativeStorage> readEncoded(Hash256 containerId) throws IOException {
        try {
            return readEncoded(containerId, NativeBuffer::allocate);
        } catch (IOException failure) {
            CacheReadFailure.miss(containerId, failure);
            return Optional.empty();
        }
    }

    /**
     * An index miss, digest mismatch or empty file lacks an image. Opening and reading faults propagate to the caller.
     */
    public Optional<ArrayStorage> readEncodedForTransfer(Hash256 containerId) throws IOException {
        return readEncoded(containerId, ArrayBuffer::allocate);
    }

    private <T extends BufferStorage> Optional<T> readEncoded(Hash256 containerId, IntFunction<T> allocate)
        throws IOException {
        Objects.requireNonNull(containerId, "containerId");
        var trace = ResourceTrace.current();
        T stored = null;
        try {
            var found = index.find(NativeArtifactIndex.ExactKind.PREVIEW, containerId.toString());
            if (found.isEmpty())
                return Optional.empty();
            var path = cache.path(index.pool(NativeArtifactIndex.ExactKind.PREVIEW), found.get().fileId());
            try (var input = cache.openRead(path)) {
                stored = readSnapshot(input, allocate);
            }
            if (stored != null && !found.get().contentHash().orElseThrow().equals(contentHash(stored))) {
                ResourceTrace.error(trace, "preview_cache_read", containerId,
                    AssetLoadException.content("Preview digest mismatch: " + path));
                stored.close();
                return Optional.empty();
            }
        } catch (IOException | RuntimeException | Error failure) {
            if (stored != null)
                stored.close();
            if (!(failure instanceof CancellationException))
                ResourceTrace.error(trace, "preview_cache_read", containerId, failure);
            throw failure;
        }
        if (stored == null)
            ResourceTrace.error(trace, "preview_cache_read", containerId,
                AssetLoadException.content("Indexed preview file is empty"));
        return Optional.ofNullable(stored);
    }

    private static Hash256 contentHash(UniBuffer bytes) throws IOException {
        if (bytes instanceof NativeBuffer direct)
            return new Hash256(Blake3.computeHash(direct));
        var array = (ArrayBuffer)bytes;
        return new Hash256(Blake3.digest(out -> out.write(array.array(), array.arrayOffset(), array.size())));
    }

    static @Nullable NativeStorage readSnapshot(SeekableByteChannel input) throws IOException {
        return readSnapshot(input, NativeBuffer::allocate);
    }

    private static <T extends BufferStorage> @Nullable T readSnapshot(SeekableByteChannel input,
        IntFunction<T> allocate) throws IOException {
        var size = input.size();
        if (size == 0)
            return null;
        if (size < 0 || size > MAX_STORED_BYTES)
            throw AssetLoadException.content("Preview encoded size exceeds its bound");
        var bytes = allocate.apply((int)size);
        try {
            var data = bytes.nio();
            while (data.hasRemaining()) {
                if (input.read(data) < 0)
                    throw new IOException("Preview changed during its encoded read");
            }
            if (input.size() != size || input.read(ByteBuffer.allocate(1)) != -1)
                throw new IOException("Preview changed during its encoded read");
            return bytes;
        } catch (Throwable failure) {
            bytes.close();
            throw failure;
        }
    }

    /**
     * Observes and validates one local image; failed cache reads return empty.
     *
     * @param containerId the non-null weak association key
     * @return empty for absent or invalid image content; otherwise an owned preview with its observed version
     * @throws IOException if the read was interrupted or its channel could not close
     */
    public Optional<EncodedPreview> probe(Hash256 containerId) throws IOException {
        var version = observe(containerId);
        var stored = readEncoded(containerId);
        if (stored.isEmpty())
            return Optional.empty();
        var bytes = SharedNativeBuffer.adopt(stored.orElseThrow());
        try {
            var result = read(() -> probeStandalone(bytes), bytes.size());
            result.version(version);
            return Optional.of(result);
        } catch (IOException | RuntimeException | Error failure) {
            if (!(failure instanceof CancellationException))
                ResourceTrace.error(ResourceTrace.current(), "preview_cache_decode", containerId, failure);
            if (failure instanceof AssetLoadException invalidMedia) {
                CacheReadFailure.miss(containerId, invalidMedia);
                return Optional.empty();
            }
            throw failure;
        }
    }

    /** Returns the valid in-memory image even when optional cache persistence fails. */
    public EncodedPreview accept(Hash256 containerId, byte[] bytes) throws IOException {
        return accept(containerId, ArrayBuffer.borrow(bytes));
    }

    /**
     * Validates an image and attempts optional persistence while preserving a usable memory result.
     *
     * @param containerId the non-null weak association key
     * @param bytes the encoded bytes borrowed for this call; the caller retains their ownership
     * @return an owned valid preview even when optional persistence or its observer fails
     * @throws IOException if image admission fails before a usable preview exists
     */
    public EncodedPreview accept(Hash256 containerId, UniBuffer bytes) throws IOException {
        Objects.requireNonNull(containerId, "containerId");
        var preview = decode(bytes);
        accept(containerId, preview);
        return preview;
    }

    public void accept(Hash256 containerId, EncodedPreview preview) throws IOException {
        accept(containerId, preview, false);
    }

    /** Optional persistence for an independently usable ordinary display result. */
    public void acceptForDisplay(Hash256 containerId, EncodedPreview preview) throws IOException {
        accept(containerId, preview, true);
    }

    private void accept(Hash256 containerId, EncodedPreview preview, boolean display) throws IOException {
        Objects.requireNonNull(containerId, "containerId");
        var expected = preview.retainBytes();
        var original = observe(containerId);
        var committed = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            try (var existing = readEncoded(containerId).orElse(null)) {
                if (existing != null && existing.size() == expected.size()
                    && UniBufferIO.equals(existing, 0, expected, 0, expected.size())) {
                    preview.version(observe(containerId));
                    notifyStored(containerId);
                    return;
                }
            }
            commit(containerId, preview, replacement -> {
                replacement.run();
                committed.set(true);
            });
        } catch (IOException failure) {
            if (!CacheReadFailure.recoverable(failure) && !display)
                throw failure;
            // Usable memory content must not impersonate the unchanged persistent observation.
            if (!committed.get())
                preview.version(new Version(original));
            YesSteveModel.LOGGER.warn("Failed to persist usable preview cache entry {}", containerId, failure);
        }
    }

    private void notifyStored(Hash256 containerId) {
        try {
            storedObserver.accept(containerId);
        } catch (RuntimeException failure) {
            YesSteveModel.LOGGER.warn("Failed to notify preview storage observers", failure);
        }
    }

    /** Success means a validated, persistent replacement passed the caller's effect gate. */
    public void commit(Hash256 containerId, UniBuffer bytes, AtomicSharedCache.CommitGate gate) throws IOException {
        Objects.requireNonNull(containerId, "containerId");
        Objects.requireNonNull(gate, "gate");
        try (var preview = decode(bytes)) {
            commit(containerId, preview, gate);
        }
    }

    /**
     * Commits a validated image as a persistent replacement through the caller's effect gate.
     *
     * @param containerId the non-null weak association key
     * @param preview the admitted image borrowed for the complete synchronous write
     * @param gate the non-null current-effect owner that serializes final replacement with retirement
     * @throws IOException if persistence fails or the effect gate rejects the replacement
     */
    public void commit(Hash256 containerId, EncodedPreview preview, AtomicSharedCache.CommitGate gate)
        throws IOException {
        Objects.requireNonNull(containerId, "containerId");
        Objects.requireNonNull(gate, "gate");
        var trace = ResourceTrace.current();
        var encoded = preview.retainBytes();
        try (var staging = cache.reserve(index.pool(NativeArtifactIndex.ExactKind.PREVIEW))) {
            var digest = contentHash(encoded);
            var output = staging.file();
            var encodedData = encoded.nio();
            while (encodedData.hasRemaining())
                output.write(encodedData);
            staging.publish(path -> {
                try (var input = path; var scratch = ArrayBuffer.allocate(24 * 1024)) {
                    if (input.size() != encoded.size())
                        return false;
                    for (var offset = 0; offset < encoded.size();) {
                        var length = Math.min(scratch.size(), encoded.size() - offset);
                        var data = scratch.nio();
                        data.limit(length);
                        while (data.hasRemaining()) {
                            if (input.read(data) < 0)
                                return false;
                        }
                        if (!UniBufferIO.equals(encoded, offset, scratch, 0, length))
                            return false;
                        offset += length;
                    }
                    return true;
                }
            }, replacement -> gate.commit(() -> {
                synchronized (this) {
                    replacement.run();
                    index.publishPreview(containerId.toString(), staging.location(), digest);
                    replaced(containerId, preview);
                    TextureTrace.CACHE_WRITTEN.report(trace, containerId);
                }
            }));
            notifyStored(containerId);
        } catch (IOException | RuntimeException failure) {
            if (!(failure instanceof java.util.concurrent.CancellationException))
                TextureTrace.CACHE_WRITE_FAILED.report(trace, containerId);
            throw failure;
        } finally {
            java.lang.ref.Reference.reachabilityFence(encoded);
        }
    }

    public static EncodedPreview read(ImageSource source, int encodedSize) throws IOException {
        try (var pending = pending(source, encodedSize)) {
            return pending.verify(null, false);
        }
    }

    /** Consumes the opened image; its completed bytes must remain unmodified. */
    public static PendingPreview pending(ImageSource source, int encodedSize) throws IOException {
        Objects.requireNonNull(source, "source");
        validateStoredSize(encodedSize);
        try {
            return pending(source.open());
        } catch (Image.MediaRejection invalidMedia) {
            throw AssetLoadException.content("Preview media is invalid", invalidMedia);
        }
    }

    /** Consumes the image on success and failure; the caller must stop using all mutable aliases. */
    public static PendingPreview pending(Image image) throws IOException {
        try (var scope = ScopeGuard.create(image)) {
            requireSupportedDimensions(image.width(), image.height());
            if (image.format() == Image.Format.RGBA) {
                var pixels = image.data().shareNative();
                return pending(ImageEncoder.encodeLossless(pixels, image.width(), image.height()));
            }
            validateStoredSize(image.data().size());
            var result = new PendingPreview(image);
            scope.release();
            return result;
        }
    }

    /** Copies mutable or borrowed input before establishing any media qualification. */
    public static PendingPreview pending(UniBuffer bytes) throws IOException {
        validateStoredSize(bytes.size());
        try {
            return pending(probeStandalone(SharedNativeBuffer.copyOf(bytes)));
        } catch (Image.MediaRejection invalidMedia) {
            throw AssetLoadException.content("Standalone preview media is invalid", invalidMedia);
        }
    }

    /** Opens a self-describing image from independent preview storage under its geometry limits. */
    public static Image probeStandalone(UniBuffer bytes) throws IOException {
        return Image.probe(bytes.shareNative(), PreviewStore::requireSupportedDimensions);
    }

    public static void validate(ImageSource source, int encodedSize) throws IOException {
        try (var ignored = read(source, encodedSize)) {
            // Validation has no display use.
        }
    }

    public static EncodedPreview decode(byte[] bytes) throws IOException {
        return decode(ArrayBuffer.borrow(Objects.requireNonNull(bytes, "bytes")));
    }

    public static EncodedPreview decode(UniBuffer bytes) throws IOException {
        try (var pending = pending(bytes)) {
            return pending.verify(null, false);
        }
    }

    /** A sealed input with probed dimensions; only verify can create qualified content. */
    public static final class PendingPreview implements AutoCloseable {
        private final Image image;
        private boolean closed;
        private volatile Version version;

        private PendingPreview(Image image) {
            this.image = image;
        }

        public synchronized PendingPreview version(Version version) {
            this.version = version;
            return this;
        }

        public synchronized EncodedPreview verify(PreviewPixels.Owner owner, boolean display) throws IOException {
            if (closed)
                throw new IllegalStateException("Preview input is closed");
            if (display && owner == null)
                throw new IllegalArgumentException("Display pixels require an owner");
            try {
                var decoded = image.decodeToBuffer();
                PreviewPixels pixels = null;
                try {
                    if (display) {
                        pixels = owner.adopt(decoded, image.width(), image.height());
                        decoded = null;
                    }
                    var result =
                        new EncodedPreview(image.data(), image.format(), image.width(), image.height(), pixels);
                    result.version = version;
                    pixels = null;
                    return result;
                } finally {
                    if (pixels != null)
                        pixels.close();
                    if (decoded != null)
                        decoded.close();
                }
            } catch (Image.MediaRejection invalidMedia) {
                throw AssetLoadException.content("Preview media is invalid", invalidMedia);
            }
        }

        @Override
        public synchronized void close() {
            if (!closed) {
                closed = true;
                image.close();
            }
        }
    }

    /** Geometry bounds shared by network replies and independently stored previews. */
    public static boolean hasSupportedDimensions(long width, long height) {
        return width > 0 && height > 0 && width <= MAX_DIMENSION && height <= MAX_DIMENSION
            && width * height <= MAX_PIXELS;
    }

    private static void requireSupportedDimensions(long width, long height) throws AssetLoadException {
        if (!hasSupportedDimensions(width, height))
            throw AssetLoadException.content("Preview dimensions exceed their bound: " + width + "x" + height);
    }

    private static void validateStoredSize(int size) throws IOException {
        if (size <= 0 || size > MAX_STORED_BYTES) {
            throw AssetLoadException.content("Preview encoded size exceeds its bound");
        }
    }

    public static final class EncodedPreview implements ImageSource {
        private SharedNativeBuffer bytes;
        private final Image.Format format;
        private final int width;
        private final int height;
        private PreviewPixels pixels;
        private boolean closed;
        private volatile Version version;

        private EncodedPreview(SharedNativeBuffer bytes, Image.Format format, int width, int height,
            PreviewPixels pixels) {
            this.bytes = bytes;
            this.format = format;
            this.width = width;
            this.height = height;
            this.pixels = pixels;
        }

        public synchronized byte[] bytes() {
            requireOpen();
            var result = new byte[bytes.size()];
            bytes.nio().get(result);
            return result;
        }

        /** Uploads own an independent array that can be returned to the pool on cancellation. */
        public synchronized ArrayStorage acquireBytes() {
            requireOpen();
            return bytes.copyArray();
        }

        private synchronized SharedBuffer retainBytes() {
            requireOpen();
            return bytes;
        }

        public synchronized EncodedPreview acquire() {
            requireOpen();
            var result = new EncodedPreview(bytes, format, width, height, pixels == null ? null : pixels.acquire());
            result.version = version;
            return result;
        }

        public synchronized Version version() {
            return version;
        }

        /** The operation passes its read-time observation through media verification. */
        public synchronized void version(Version version) {
            this.version = version;
        }

        public synchronized void preparePixels(PreviewPixels.Owner owner) throws IOException {
            requireOpen();
            if (pixels != null)
                return;
            try (var image = open()) {
                var decoded = image.decodeToBuffer();
                try {
                    pixels = owner.adopt(decoded, width, height);
                } catch (Throwable failure) {
                    decoded.close();
                    throw failure;
                }
            }
        }

        public synchronized PreviewPixels takePixels() {
            requireOpen();
            var result = pixels;
            pixels = null;
            return result;
        }

        public synchronized void releasePixels() {
            if (pixels != null) {
                pixels.close();
                pixels = null;
            }
        }

        @Override
        public synchronized void close() {
            if (closed)
                return;
            closed = true;
            releasePixels();
            bytes = null;
        }

        public Image.Format format() {
            return format;
        }

        public int width() {
            return width;
        }

        public int height() {
            return height;
        }

        @Override
        public synchronized Image open() {
            requireOpen();
            return Image.adopt(format, width, height, bytes.copyNative());
        }

        public synchronized boolean matches(Image image) {
            requireOpen();
            return format == image.format() && width == image.width() && height == image.height()
                && bytes.size() == image.data().size() && UniBufferIO.equals(bytes, 0, image.data(), 0, bytes.size());
        }

        private void requireOpen() {
            if (closed)
                throw new IllegalStateException("Preview content is closed");
        }
    }
}
