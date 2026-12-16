package com.elfmcys.ysm.model.resource.client.asset;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.format.container.AssetContainerConstant;
import com.elfmcys.ysm.format.container.AssetContainerView.ChunkInfo;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.format.schema.model.ModelFileConstant;
import com.elfmcys.ysm.format.schema.model.ModelFileWriter;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelContent;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.natives.image.Image;
import com.elfmcys.ysm.proto.mixel.manifest.info.PreviewSource;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Random;

public final class PreviewModelFixture {
    static final CatalogLocation MODEL_LOCATION = new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("preview"));
    private static final String ALEX = "/assets/ysm/builtin/misc/1_alex/ysm.json";
    private static final int BOUNDARY_SIDE = 2048;
    static final int BOUNDARY_BYTES = BOUNDARY_SIDE * BOUNDARY_SIDE * 4;
    private static final String STATIC_PNG =
        "iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAYAAAD0In+KAAAAEUlEQVR4nGNQXxn6/zy7dycAEUkDz2gnTgUAAAAASUVORK5CYII=";
    private static final String SINGLE_PIXEL_PNG =
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGMQabz3HwAEkwJzjIDMqwAAAABJRU5ErkJggg==";

    private PreviewModelFixture() {}

    public enum Sample {
        SMALL_RGBA(Image.Format.RGBA, 2, 1, rgba("ff0000ffff0000ff")),
        VARIED_SMALL_RGBA(Image.Format.RGBA, 2, 1, rgba("2a57cd00348a11a7")),
        FULL_RGBA(Image.Format.RGBA, 32, 32, fullRgba()),
        ZERO_BOUNDARY_RGBA(Image.Format.RGBA, BOUNDARY_SIDE, BOUNDARY_SIDE, new byte[BOUNDARY_BYTES]),
        RANDOM_BOUNDARY_RGBA(Image.Format.RGBA, BOUNDARY_SIDE, BOUNDARY_SIDE, randomBoundaryRgba()),
        WIDE_RGBA(Image.Format.RGBA, 4_097, 1, new byte[4_097 * 4]),
        HEADER_LIKE_RGBA(Image.Format.RGBA, 2, 1, rgba("89504e470d0a1a0a")),
        STATIC_PNG(Image.Format.PNG, 2, 1, rgba("27a955ffcf074b89"), png(PreviewModelFixture.STATIC_PNG)),
        ANIMATED_PNG(Image.Format.PNG, 1, 1, null, png(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAACGFjVEwAAAACAAAAAPONk3AAAAAaZmNUTAAAAAAAAAABAAAAAQAAAAAAAAAAAAEABQAAUSN37QAAAA1JREFUeJxj+M/A8B8ABQAB/4mZPR0AAAAaZmNUTAAAAAEAAAABAAAAAQAAAAAAAAAAAAEABQAAylCdOQAAABFmZEFUAAAAAnicY2Bg+P8fAAMCAf/1e6XXAAAAAElFTkSuQmCC")),
        WRONG_DIMENSIONS(Image.Format.PNG, 2, 1, null, png(SINGLE_PIXEL_PNG)),
        WRONG_LENGTH(Image.Format.RGBA, 2, 1, null, rgba("ff0000ffff0000")),
        WRONG_FORMAT(Image.Format.WEBP, 2, 1, null, png(PreviewModelFixture.STATIC_PNG)),
        STANDALONE(null, 3, 1, rgba("0678bcff0086277fefac05ff"), png(
            "iVBORw0KGgoAAAANSUhEUgAAAAMAAAABCAYAAAAb4BS0AAAAFUlEQVR4nGNgq9jzn6FNvf79Gtb/ACOkBgV10EY9AAAAAElFTkSuQmCC"));

        private final Image.Format format;
        private final int width;
        private final int height;
        private final byte[] pixels;
        private final byte[] storedBytes;

        Sample(Image.Format format, int width, int height, byte[] pixels) {
            this(format, width, height, pixels, pixels);
        }

        Sample(Image.Format format, int width, int height, byte[] pixels, byte[] storedBytes) {
            this.format = format;
            this.width = width;
            this.height = height;
            this.pixels = pixels;
            this.storedBytes = storedBytes;
        }

        int width() {
            return width;
        }

        int height() {
            return height;
        }

        String encoding() {
            return format.name();
        }

        byte[] pixels() {
            return pixels.clone();
        }

        boolean hasPixels() {
            return pixels != null;
        }

        boolean isBoundary() {
            return width == BOUNDARY_SIDE && height == BOUNDARY_SIDE;
        }

        byte[] storedBytes() {
            return storedBytes.clone();
        }
    }

    public static Path write(Path root, Path destination, Sample sample) throws Exception {
        return writeFrom(parseAlex(root.resolve("raw")), destination, sample);
    }

    static Path writeFrom(Path parsed, Path destination, Sample sample) throws Exception {
        return writeFrom(parsed, destination, sample.format, sample.width, sample.height, sample.storedBytes);
    }

    static Path writeFrom(Path parsed, Path destination, Image.Format format, int width, int height, byte[] thumbnail)
        throws Exception {
        var source = ManagedContainer.openDirect(parsed, MODEL_LOCATION);
        try (var representation = source.representation(); var writer = new ModelFileWriter();
            var output = FileChannel.open(destination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            var manifest = representation.view().getManifest();
            var origin = format == null ? PreviewSource.UNSPECIFIED : PreviewSource.RAW;
            writer.setManifest(manifest.withInfo(manifest.info().withThumbnailSource(origin)));
            var chunks = representation.view().getFileView().getAssetView().getChunkTable().values().stream()
                .filter(chunk -> !AssetContainerConstant.VERIFICATION_CHUNK_TYPE.equals(chunk.type()))
                .filter(chunk -> !ModelFileConstant.MANIFEST_CHUNK_NAME.equals(chunk.type()))
                .filter(chunk -> !ModelFileConstant.THUMB_BUTTON_CHUNK_NAME.equals(chunk.type()))
                .sorted(Comparator.comparingInt(ChunkInfo::offset)).toList();
            for (var chunk : chunks) {
                writer.addStoredChunk(chunk, source.chunks().readStoredVerified(chunk, BufferType.ARRAY));
            }
            if (format != null) {
                // Deliberately bad media still needs the correct chunk size and digest.
                try (var image = Image.adopt(format, width, height, ArrayBuffer.borrow(thumbnail).copyNative())) {
                    writer.setThumbnail(image);
                    writer.write(output);
                }
            } else {
                writer.write(output);
            }
        }
        return destination;
    }

    static ChunkInfo previewChunk(ModelContent model) {
        return model.modelFile().getFileView().getAssetView().getChunkInfo(ModelFileConstant.THUMB_BUTTON_CHUNK_NAME);
    }

    static void copyRawSource(Path destination) throws Exception {
        var source = resource(ALEX).getParent();
        try (var entries = Files.walk(source)) {
            for (var entry : entries.toList()) {
                var target = destination.resolve(source.relativize(entry));
                if (Files.isDirectory(entry))
                    Files.createDirectories(target);
                else
                    Files.copy(entry, target);
            }
        }
    }

    static Path parseAlex(Path output) throws Exception {
        return parse(ALEX, output, false);
    }

    static Path parseDefault(Path output) throws Exception {
        return parse("/assets/ysm/builtin/default/ysm.json", output, true);
    }

    private static Path parse(String file, Path output, boolean builtin) throws Exception {
        Files.createDirectories(output);
        try (var vfs = new Directory(resource(file).getParent())) {
            return builtin ? ModelParser.parseBuiltinDefault(vfs, output)
                : ModelParser.parse(vfs, output, DefaultAnimationFilter.keepAll());
        }
    }

    static Path resource(String name) throws Exception {
        return Path.of(PreviewModelFixture.class.getResource(name).toURI());
    }

    private static byte[] png(String value) {
        return Base64.getDecoder().decode(value);
    }

    private static byte[] rgba(String value) {
        return HexFormat.of().parseHex(value);
    }

    private static byte[] fullRgba() {
        var bytes = new byte[32 * 32 * 4];
        for (int y = 0, offset = 0; y < 32; y++) {
            for (int x = 0; x < 32; x++) {
                bytes[offset++] = (byte)(7 * x);
                bytes[offset++] = (byte)(7 * y);
                bytes[offset++] = (byte)(5 * (x ^ y));
                bytes[offset++] = (byte)(255 - x - y);
            }
        }
        return bytes;
    }

    private static byte[] randomBoundaryRgba() {
        var pixels = new byte[BOUNDARY_BYTES];
        new Random(55).nextBytes(pixels);
        return pixels;
    }
}
