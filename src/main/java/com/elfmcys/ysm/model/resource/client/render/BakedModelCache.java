package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.model.storage.BakeIndexStore;
import com.elfmcys.ysm.natives.storage.CacheStorageTypes.*;
import com.elfmcys.ysm.buffer.NativeStorage;
import com.elfmcys.ysm.compatibility.AbiVersion;

import com.elfmcys.ysm.diagnostics.ResourceTrace;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.schema.baked.model.BakedModelConstant;
import com.elfmcys.ysm.format.schema.baked.model.BakedModelView;
import com.elfmcys.ysm.format.schema.baked.model.BakedModelWriter;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoLocatorType;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoModel;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.model.storage.ModelHashing;
import com.elfmcys.ysm.natives.render.GeometryBakeOptions;
import com.elfmcys.ysm.natives.render.NativeBakedModel;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.mojang.blaze3d.platform.NativeImage;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.CancellationException;

public final class BakedModelCache {
    static final String CACHE_ABI = "geometry-" + AbiVersion.CACHE_GEOMETRY;
    private static final byte[] HASH_DOMAIN = ("ysm." + CACHE_ABI + ".effects\0").getBytes(StandardCharsets.UTF_8);

    private final AtomicSharedCache cache;
    private final String capabilityKey;
    private final BakeIndexStore index;

    public BakedModelCache(Path bakedRoot, AtomicSharedCache cache) {
        this(bakedRoot, cache, cache.bakeIndex());
    }

    public BakedModelCache(Path bakedRoot, AtomicSharedCache cache, BakeIndexStore index) {
        this.cache = cache;
        this.index = java.util.Objects.requireNonNull(index);
        this.capabilityKey = sanitize(System.getProperty("os.arch", "unknown")) + "-"
            + sanitize(System.getProperty("os.name", "unknown")) + "-simd-"
            + Integer.toUnsignedString(NativeBakedModel.capability()) + "-bake-" + BakedModelConstant.CURRENT_VERSION;
    }

    String profileKey() {
        return CACHE_ABI + "/" + capabilityKey;
    }

    public GeoModel loadOrBake(String modelPath, Hash256 containerId, String resourceName, byte[] textureHash,
        GeoModelProto source, TexturePixelsSupplier texture, GeometryBakeOptions options, GeoLocatorType locatorType)
        throws IOException {
        var bakeHash = bakeHash(containerId, resourceName, textureHash, options);
        var cached = readExisting(modelPath, containerId, resourceName, bakeHash, locatorType);
        if (cached != null)
            return cached;
        var candidate = bake(source, texture, options, bakeHash.toString(), resourceName);
        var delivered = false;
        try {
            var model = new GeoModel(bakeHash.toString(), source, locatorType, candidate);
            delivered = true;
            var backing = candidate.bakedModel();
            var workCache = cache;
            var trace = ResourceTrace.current();
            var job = workCache.derivedWork().submit(gate -> {
                boolean committed = false;
                try (var staging = cache.reserve(Pool.BAKE)) {
                    write(staging.file(), bakeHash, source, backing);
                    ResourceTrace.info(trace, "geometry_cache_stage", bakeHash, "success");
                    staging.publish(file -> validate(file, bakeHash), replacement -> gate.commit(() -> {
                        replacement.run();
                        index.publish(key(containerId, bakeHash), staging.location());
                    }));
                    committed = true;
                    ResourceTrace.info(trace, "geometry_cache_write", bakeHash, "committed");
                } catch (IOException | RuntimeException | Error failure) {
                    ResourceTrace.info(trace, committed ? "geometry_cache_stage_close" : "geometry_cache_write",
                        bakeHash, "failed");
                    throw failure;
                }
            });
            if (job == null)
                ResourceTrace.info(trace, "geometry_cache_write", bakeHash, "rejected");
            return model;
        } finally {
            if (!delivered)
                candidate.bakedModel().close();
        }
    }

    public @org.jetbrains.annotations.Nullable GeoModel loadExisting(String modelPath, Hash256 containerId,
        String resourceName, byte[] textureHash, GeometryBakeOptions options, GeoLocatorType locatorType)
        throws IOException {
        return readExisting(modelPath, containerId, resourceName,
            bakeHash(containerId, resourceName, textureHash, options), locatorType);
    }

    private @org.jetbrains.annotations.Nullable GeoModel readExisting(String modelPath, Hash256 containerId,
        String resourceName, Hash256 bakeHash, GeoLocatorType locatorType) throws IOException {
        var trace = ResourceTrace.current();
        Path file = null;
        try {
            file = path(containerId, bakeHash);
            var model = read(file, bakeHash, locatorType);
            ResourceTrace.info(trace, "geometry_cache_load", bakeHash, "success");
            return model;
        } catch (java.nio.file.NoSuchFileException absent) {
            if (file == null) {
                ResourceTrace.info(trace, "geometry_cache_load", bakeHash, "miss");
                return null;
            }
            ResourceTrace.info(trace, "geometry_cache_load", bakeHash, "failed");
            ResourceTrace.error(trace, "geometry_cache_load", modelPath + " / " + resourceName, absent);
            return null;
        } catch (IOException unavailable) {
            ResourceTrace.cacheReadFailure(trace, "geometry_cache_load", modelPath + " / " + resourceName, unavailable);
            return null;
        } catch (CancellationException cancelled) {
            ResourceTrace.info(trace, "geometry_cache_load", bakeHash, "cancelled");
            throw cancelled;
        } catch (RuntimeException | Error failure) {
            ResourceTrace.info(trace, "geometry_cache_load", bakeHash, "failed");
            ResourceTrace.error(trace, "geometry_cache_load", modelPath + " / " + resourceName, failure);
            throw failure;
        }
    }

    BakeKey key(Hash256 container, Hash256 bake) {
        return new BakeKey(new Partition(BakeKind.GEOMETRY, AbiVersion.CACHE_GEOMETRY, container, "", ""),
            bake.toString(), AbiVersion.CACHE_GEOMETRY, capabilityKey, "", "", "");
    }

    Path path(Hash256 containerId, Hash256 bakeHash) throws IOException {
        var file = index.find(key(containerId, bakeHash))
            .orElseThrow(() -> new java.nio.file.NoSuchFileException("Geometry index miss"));
        return cache.path(Pool.BAKE, file.fileId());
    }

    public static GeoModel bakeResident(Hash256 containerId, String resourceName, byte[] textureHash,
        GeoModelProto source, TexturePixelsSupplier textureSource, GeometryBakeOptions options,
        GeoLocatorType locatorType) throws IOException {
        var identity = bakeHash(containerId, resourceName, textureHash, options).toString();
        var baked = bake(source, textureSource, options, identity, resourceName);
        var delivered = false;
        try {
            var model = new GeoModel(identity, source, locatorType, baked);
            delivered = true;
            return model;
        } finally {
            if (!delivered) {
                baked.bakedModel().close();
            }
        }
    }

    private static NativeBakedModel.ModelResult bake(GeoModelProto source, TexturePixelsSupplier textureSource,
        GeometryBakeOptions options, String identity, String resourceName) throws IOException {
        var texture = textureSource.get();
        try {
            return NativeBakedModel.bake(source, texture, options, identity);
        } catch (RuntimeException error) {
            throw AssetLoadException.content("Invalid geometry " + resourceName, error);
        }
    }

    private static void write(com.elfmcys.ysm.model.storage.CacheFile destination, Hash256 bakeHash,
        GeoModelProto source, NativeBakedModel baked) throws IOException {
        final NativeStorage serialized;
        try {
            serialized = baked.serialize();
        } catch (RuntimeException error) {
            throw AssetLoadException.content("Failed to serialize model", error);
        }
        try (var result = serialized; var writer = new BakedModelWriter(); var channel = destination) {
            writer.setData(bakeHash.bytes(), source, result);
            writer.write(channel);
            channel.force();
        }
    }

    private GeoModel read(Path file, Hash256 expected, GeoLocatorType locatorType) throws IOException {
        NativeBakedModel.ModelResult candidate = null;
        GeoModel model = null;
        try {
            final FileChannel opened;
            try {
                opened = cache.openRead(file);
            } catch (IOException error) {
                throw AssetLoadException.access("Failed to open baked model cache", error);
            }
            try (var channel = opened) {
                var view = new BakedModelView(channel);
                if (!view.bakeHash().equals(expected)) {
                    throw AssetLoadException.content("Baked model cache key mismatch");
                }
                var data = view.readModelData(channel);
                if (data == null) {
                    throw AssetLoadException.content("Baked model cache has no native payload");
                }
                try (data) {
                    candidate = NativeBakedModel.read(data, view.model().bones().size(), expected.toString());
                    model = new GeoModel(expected.toString(), view.model(), locatorType, candidate);
                }
            } catch (AssetLoadException error) {
                throw error;
            } catch (IOException error) {
                throw AssetLoadException.content("Invalid baked model cache", error);
            }
        } catch (IOException | RuntimeException | Error failure) {
            if (model != null) {
                model.close();
            } else if (candidate != null) {
                candidate.bakedModel().close();
            }
            throw failure;
        }
        return model;
    }

    private static boolean validate(java.nio.channels.SeekableByteChannel channel, Hash256 expected)
        throws IOException {
        try {
            var view = new BakedModelView(channel);
            if (!view.bakeHash().equals(expected)) {
                return false;
            }
            try (var data = view.readModelData(channel)) {
                return data != null;
            }
        } catch (AssetLoadException error) {
            if (error.reason() == AssetLoadException.Reason.ACCESS
                || !com.elfmcys.ysm.model.storage.CacheReadFailure.recoverable(error)) {
                throw error;
            }
            return false;
        } catch (IOException invalid) {
            com.elfmcys.ysm.model.storage.CacheReadFailure.miss(expected, invalid);
            return false;
        }
    }

    static Hash256 bakeHash(Hash256 containerId, String resourceName, byte[] textureHash, GeometryBakeOptions options) {
        var name = resourceName.getBytes(StandardCharsets.UTF_8);
        var bones = options.effectBones();
        var input = ByteBuffer.allocate(HASH_DOMAIN.length + Hash256.SIZE + Long.BYTES
            + Integer.BYTES * (3 + bones.size()) + name.length + textureHash.length);
        input.put(HASH_DOMAIN).put(containerId.bytes()).putInt(name.length).put(name).putInt(textureHash.length)
            .put(textureHash).putLong(options.packed()).putInt(bones.size());
        for (var bone : bones)
            input.putInt(bone.packed());
        return ModelHashing.blake3(input.array());
    }

    private static String sanitize(String value) {
        return value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9._-]", "_");
    }

    @FunctionalInterface
    public interface TexturePixelsSupplier {
        /** Returns borrowed pixels; the caller that created the supplier retains ownership. */
        NativeImage get() throws IOException;
    }
}
