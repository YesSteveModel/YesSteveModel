package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.format.schema.file.FileChunkDataSource;
import com.elfmcys.ysm.format.schema.file.PBRImageSources;
import com.elfmcys.ysm.format.schema.model.ModelFileView;
import com.elfmcys.ysm.format.schema.model.ModelFileWriter;
import com.elfmcys.ysm.format.schema.model.RenderTargetChunkPlan;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.resource.client.remote.RemoteModelStore;
import com.elfmcys.ysm.natives.NativeArchive;
import com.elfmcys.ysm.natives.image.ImageSource;
import com.elfmcys.ysm.proto.mixel.common.ImageProto;
import com.elfmcys.ysm.proto.mixel.common.SoundProto;
import com.elfmcys.ysm.proto.mixel.manifest.ManifestProto;
import com.elfmcys.ysm.testutil.NativeLibraryExtension;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(NativeLibraryExtension.class)
class EffectAssetsTest {
    private static final String MANIFEST = """
        {%s"files":{"player":{"model":{"main":"main.json","arm":"arm.json"},"texture":[%s]%s}}}
        """;
    private static final String EFFECTS =
        """
            {"textures":{"flow":"flow.png"},"bone_groups":{"root":255},"effects":[
              {"name":"warp","distortion":{"bones":["root"],"flow_texture_key":"flow","effect_scale":0,"hide_base":true}},
              {"name":"coat","active":"1","geometry":{"bones":["root"],"route":"OVERLAY","fragment":"coat.frag",
               "blend":"WEIGHTED_OIT","textures":[{"slot":0,"key":"flow","wrap":"CLAMP","filter":"LINEAR","color_space":"DATA"}],
               "parameters":[{"name":"count","type":"INT","default":16777217,"startup":"v.roaming.power"},
                             {"name":"shift","type":"VEC2","default":[1,2],"dynamic":["3","4"]}]}},
              {"name":"repeat","geometry":{"bones":["root"],"route":"OVERLAY","fragment":"coat.frag"}}]}
            """;
    private static final String SHADER = "void ysm_fragment(out vec4 c) { c = vec4(1); }";

    @TempDir
    Path temp;
    private Path raw;

    @BeforeEach
    void fixture() throws Exception {
        raw = Files.createDirectory(temp.resolve("raw"));
        Files.writeString(raw.resolve("main.json"), """
            {"minecraft:geometry":[{"bones":[{"name":"root","pivot":[0,0,0]}]}]}
            """);
        Files.copy(raw.resolve("main.json"), raw.resolve("arm.json"));
        png("skin.png", 0xff0000ff);
        Files.writeString(raw.resolve("ysm.json"), MANIFEST.formatted("", "\"skin.png\"", ""));
    }

    @Test
    void autoDiscoveryUsesEffectiveMajorAndOnlyTheLastExtension() throws Exception {
        png("skin_e.png", 0x008081ff);
        // A fixed red WebP avoids coupling sidecar selection to the platform's lossless encoder.
        Files.write(raw.resolve("skin_e.webp"),
            Base64.getDecoder().decode("UklGRhwAAABXRUJQVlA4TA8AAAAvAAAAAAcQ/Y/+ByKi/wEA"));
        for (var texture : List.of("\"skin.png\"", "{\"uv\":\"skin.png\"}")) {
            for (var version : List.of("2.7", "3.0", "3.0.0", "21.1", "oops", "3..1")) {
                var properties = "\"properties\":{\"origin_ver\":\"" + version + "\"},";
                Files.writeString(raw.resolve("ysm.json"), MANIFEST.formatted(properties, texture, ""));
                var selected = open(compile()).getPlayer().textureDescriptor("skin");
                assertEquals(Set.of("3.0", "3.0.0", "21.1").contains(version), selected.hasEmissive(), version);
                if (selected.hasEmissive())
                    assertEquals("PNG", selected.emissiveUnsafe().format());
            }
        }
        var explicit = "{\"uv\":\"skin.png\",\"emissive\":\"skin_e.webp\"}";
        Files.writeString(raw.resolve("ysm.json"), MANIFEST.formatted("", explicit, ""));
        for (var version : List.of("2.7", "3.0")) {
            try (var dir = new Directory(raw)) {
                var path = ModelParser.compile(dir, temp, DefaultAnimationFilter.keepAll(), version).stagedContainer();
                assertEquals("WEBP", open(path).getPlayer().textureDescriptor("skin").emissiveUnsafe().format());
            }
        }
        Files.delete(raw.resolve("skin_e.webp"));
        assertThrows(UncheckedIOException.class, this::compile);
        Files.writeString(raw.resolve("ysm.json"), MANIFEST.formatted("", "\"a.b.png\",\"plain\"", ""));
        png("a.b.png", 0xffffffff);
        png("a.b_e.png", 0xffffffff);
        Files.copy(raw.resolve("skin.png"), raw.resolve("plain"));
        Files.writeString(raw.resolve("plain_e"), "invalid");
        var player = open(compile()).getPlayer();
        assertTrue(player.textureDescriptor("a.b").hasEmissive());
        assertFalse(player.textureDescriptor("plain").hasEmissive());
    }

    @Test
    void absenceAndPresenceFreezeSeparatelyAndLegacyRootSkinsRemainSelectable() throws Exception {
        try (var dir = new Directory(raw); var absent = ModelParser.capture(dir)) {
            png("skin_e.png", 0x008081ff);
            var path = ModelParser.parse(absent.data().asVirtualFileSystem(), temp, DefaultAnimationFilter.keepAll());
            assertFalse(open(path).getPlayer().textureDescriptor("skin").hasEmissive());
            try (var present = ModelParser.capture(dir)) {
                assertNotEquals(absent.modelId(), present.modelId());
                Files.writeString(raw.resolve("skin_e.png"), "corrupt");
                assertThrows(UncheckedIOException.class, this::compile);
                var frozen =
                    ModelParser.parse(present.data().asVirtualFileSystem(), temp, DefaultAnimationFilter.keepAll());
                assertTrue(open(frozen).getPlayer().textureDescriptor("skin").hasEmissive());
            }
            Files.delete(raw.resolve("skin_e.png"));
            assertEquals(absent.modelId(), ModelParser.scanModelHash(dir));
            png("skin_e.webp", 0xffff0000);
            assertEquals(absent.modelId(), ModelParser.scanModelHash(dir));
        }
        Files.delete(raw.resolve("ysm.json"));
        png("skin_e.png", 0xffffffff);
        assertEquals(Set.of("skin", "skin_e"), open(compile()).getPlayer().getTextureNames());
    }

    @Test
    void frozenArchiveOwnsNestedInputsAndAdmittedImagesOutliveTheReadPhase() throws Exception {
        setupEffects("");
        var archive = temp.resolve("model.zip");
        try (var files = Files.list(raw); var zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            for (var file : files.toList()) {
                zip.putNextEntry(new ZipEntry(file.getFileName().toString()));
                Files.copy(file, zip);
                zip.closeEntry();
            }
        }
        final CapturedModel frozen;
        try (var source = NativeArchive.open(archive.toString())) {
            frozen = ModelParser.capture(source);
        }
        Files.delete(archive);
        final Path path;
        try (frozen; var dir = new Directory(raw)) {
            var expected = new ModelHashCanonicalizer();
            expected.add("manifest", "ysm.json", Files.readAllBytes(raw.resolve("ysm.json")));
            expected.add("model", "main.json", Files.readAllBytes(raw.resolve("main.json")));
            expected.add("model", "arm.json", Files.readAllBytes(raw.resolve("arm.json")));
            expected.add("texture", "skin.png", Files.readAllBytes(raw.resolve("skin.png")));
            expected.add("texture/normal", "normal.png", Files.readAllBytes(raw.resolve("normal.png")));
            expected.add("texture/emissive", "skin_e.png", Files.readAllBytes(raw.resolve("skin_e.png")));
            expected.add("effects", "effects.json", Files.readAllBytes(raw.resolve("effects.json")));
            expected.add("effects/shader", "coat.frag", Files.readAllBytes(raw.resolve("coat.frag")));
            expected.add("effects/texture", "flow.png", Files.readAllBytes(raw.resolve("flow.png")));
            assertEquals(ModelId.fromHash(new Hash256(expected.aggregate())), frozen.modelId());
            assertEquals(ModelParser.scanModelHash(dir), frozen.modelId());
            Files.writeString(raw.resolve("coat.frag"), "invalid");
            assertNotEquals(ModelParser.scanModelHash(dir), frozen.modelId());
            Files.writeString(raw.resolve("coat.frag"), SHADER);
            png("flow.png", 0xffffffff);
            assertNotEquals(ModelParser.scanModelHash(dir), frozen.modelId());
            Files.writeString(raw.resolve("effects.json"), "{}");
            var result =
                ModelParser.compile(frozen.data().asVirtualFileSystem(), temp, DefaultAnimationFilter.keepAll());
            assertEquals(frozen.modelId(), result.modelHash());
            path = result.stagedContainer();
        }
        var view = open(path);
        var player = view.getPlayer();
        var skin = player.textureDescriptor("skin");
        var ids = RenderTargetChunkPlan.chunksForTexture(view, player, skin.toBuilder().clearNormal().build()).stream()
            .map(c -> c.type()).collect(Collectors.toSet());
        assertTrue(ids.contains("blob-" + skin.emissiveUnsafe().blobId()));
        assertTrue(ids.contains("blob-" + player.descriptor().effectTextures().get("flow").blobId()));
        assertFalse(ids.contains("blob-" + skin.normalUnsafe().blobId()));
        final PBRImageSources selected;
        try (var phase = new FileChunkDataSource(path).openReadPhase()) {
            player.validateEffectImages(() -> false, phase);
            selected = player.admitEffectImages(() -> false, phase, player.textureSources(phase, "skin"));
            var effects = player.readDefinition(() -> false, phase).effectsUnsafe();
            assertEquals(List.of("root"), effects.hideBaseBones());
            assertEquals(1, effects.shaderSnippets().size());
            var coat = effects.effects().get(1);
            assertEquals(1, coat.activeUnsafe().format());
            var parameters = coat.geometry().parameters();
            assertEquals(16777217, parameters.get(0).intDefault().orElseThrow());
            assertEquals(1, parameters.get(0).programs().get(0).format());
            assertEquals(2, parameters.get(1).programs().size());
            assertEquals(List.of("power"), player.roamingFields());
        }
        Files.delete(path);
        for (int i = 0; i < 2; i++) {
            assertPixel(selected.emissive(), 128, 129, 255, 0);
            assertPixel(selected.effectTextures().get("flow"), 128, 128, 17, 0);
        }
    }

    @Test
    void remoteOnlyNeedsSelectedChunksAndTheAdmittedSourcesSurviveRetirement() throws Exception {
        setupEffects("");
        var path = compile();
        var local =
            ManagedContainer.openDirect(path, new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("fixture")));
        final ImageSource emissive;
        final ImageSource flow;
        var cancelled = new AtomicBoolean();
        try (var published = local.representation(); var store = new RemoteModelStore(temp.resolve("remote"))) {
            var remote = store.commitMetadataPrefix(published.identity(), published.metadataPrefix().orElseThrow());
            try (var metadata = remote.representation()) {
                var player = metadata.view().getPlayer();
                var components = player.textureDescriptor("skin").toBuilder().clearNormal().build();
                var plan = RenderTargetChunkPlan.chunksForTexture(metadata.view(), player, components);
                assertEquals(plan, remote.probeTarget(player.id(), components, () -> false, false).missing());
                for (var chunk : plan)
                    store.publishChunk(chunk, local.chunks().readStoredVerifiedBytes(chunk));
                var prepared = remote.probeTarget(player.id(), components, () -> false, true).prepared();
                var selected =
                    metadata.view().getFileView().textureSources(cancelled::get, prepared.chunks(), components);
                var admitted = player.admitEffectImages(cancelled::get, prepared.chunks(), selected);
                emissive = admitted.emissive();
                flow = admitted.effectTextures().get("flow");
                cancelled.set(true);
                assertThrows(CancellationException.class, selected.emissive()::open);
            }
        }
        Files.delete(path);
        assertPixel(emissive, 128, 129, 255, 0);
        assertPixel(flow, 128, 128, 17, 0);
        try (var retained = flow.open()) {
            var encoded = new byte[retained.data().size()];
            retained.data().nio().get(encoded);
            assertArrayEquals(Files.readAllBytes(raw.resolve("flow.png")), encoded);
        }
    }

    @Test
    void replacementsDeclareTheirOwnEffectsAndReuseIdenticalFiles() throws Exception {
        setupEffects("");
        var replacement = """
            {"match":["minecraft:%s"],"model":"main.json","texture":"skin.png","effects":"effects.json"}
            """;
        Files.writeString(raw.resolve("ysm.json"), """
            {"files":{"player":{"model":{"main":"main.json","arm":"arm.json"},"texture":["skin.png"]},
                     "arrow":%s,"projectiles":[%s],"vehicles":[%s]}}
            """.formatted(replacement.formatted("arrow"), replacement.formatted("snowball"),
            replacement.formatted("boat")));
        var path = compile();
        var view = open(path);
        assertTrue(view.getPlayer().descriptor().effectTextures().isEmpty());
        var flow = view.requireRenderTarget("projectile/0000").descriptor().effectTextures().get("flow");
        for (var id : List.of("projectile/0000", "projectile/0001", "vehicle/0000")) {
            var target = view.requireRenderTarget(id);
            assertEquals(flow, target.descriptor().effectTextures().get("flow"));
            assertTrue(target.textureDescriptor("default").hasEmissive());
            var definition = target.readDefinition(() -> false, new FileChunkDataSource(path));
            assertEquals(3, definition.effectsUnsafe().effects().size());
        }
    }

    @Test
    void namedIdentitySurvivesChangesWhileItsContainerReflectsNewBytes() throws Exception {
        setupEffects("\"owner\":\"test\",\"name\":\"one\",");
        var first = compile();
        var bytes = Files.readAllBytes(first);
        Files.writeString(raw.resolve("coat.frag"), SHADER.replace("vec4(1)", "vec4(0)"));
        var second = compile();
        assertEquals(first, second);
        assertFalse(java.util.Arrays.equals(bytes, Files.readAllBytes(second)));
        png("flow.png", 0xff802300);
        var modified = open(compile()).getPlayer();
        var chunks = new FileChunkDataSource(second);
        assertPixel(modified.admitEffectImages(() -> false, chunks, modified.textureSources(chunks, "skin"))
            .effectTextures().get("flow"), 128, 35, 0, 255);
    }

    @Test
    void rawRejectsAmbiguityBeforeItCanDisappearInTheContainer() throws Exception {
        setupEffects("");
        for (var invalid : List.of(EFFECTS.replace("\"root\":255", "\"root\":1,\"root\":2"),
            EFFECTS.replace("\"route\":", "\"hide_base\":false,\"route\":"), EFFECTS.replace("WEIGHTED_OIT", "WBOIT"),
            EFFECTS.replace("\"blend\":", "\"weight\":1,\"blend\":"),
            EFFECTS.replace("\"blend\":", "\"blend\":\"ALPHA\",\"blend\":"),
            EFFECTS.replace("\"startup\":", "\"dynamic\":\"1\",\"startup\":"),
            EFFECTS.replace("\"default\":16777217", "\"default\":16777217.5"),
            EFFECTS.replace("\"key\":\"flow\"", "\"key\":\"unknown\""))) {
            Files.writeString(raw.resolve("effects.json"), invalid);
            assertThrows(UncheckedIOException.class, this::compile, invalid);
        }
    }

    @Test
    void requiredZtxAppliesEvenWhenOptionalCompressionIsDisabledAndDoesNotAdmitPrivateEffectInput() throws Exception {
        var strip = new BufferedImage(1, 16384, BufferedImage.TYPE_INT_ARGB);
        strip.setRGB(0, 0, 0x008081ff);
        assertTrue(ImageIO.write(strip, "png", raw.resolve("skin.png").toFile()));
        Files.copy(raw.resolve("skin.png"), raw.resolve("skin_e.png"));
        final Path path;
        try (var dir = new Directory(raw)) {
            path = ModelParser.parseBuiltinDefault(dir, temp);
        }
        var view = open(path);
        assertTrue(view.hasZtxImages());
        var skin = view.getPlayer().textureSources(new FileChunkDataSource(path), "skin");
        for (var source : List.of(skin.uv(), skin.emissive())) {
            try (var image = source.open()) {
                assertEquals("ZTX", image.format().name());
                assertEquals(1, image.width());
                assertEquals(16384, image.height());
            }
            assertPixel(source, 128, 129, 255, 0);
        }
        try (var image = skin.emissive().open(); var out = FileChannel.open(raw.resolve("skin_e.png"),
            java.nio.file.StandardOpenOption.TRUNCATE_EXISTING, java.nio.file.StandardOpenOption.WRITE)) {
            out.write(image.data().nio());
        }
        var failure = assertThrows(UncheckedIOException.class, this::compile);
        assertEquals("skin_e.png", assertInstanceOf(RawSourceFailure.class, failure.getCause()).member());
    }

    @Test
    void metadataRejectsConflictsWithoutReadingMediaAndPayloadChecksStayScoped() throws Exception {
        setupEffects("");
        var manifest = open(compile()).getManifest();
        var player = manifest.renderTargets().get(0);
        var image = player.effectTextures().get("flow");
        var uv = player.textures().get("skin").uv();
        for (var bad : List.of(image.toBuilder().setBlobId(0).build(), image.toBuilder().setWidth(0).build(),
            image.toBuilder().setFrameCount(2).build(), image.toBuilder().setFormat("bad").build(),
            image.toBuilder().setBlobId(player.blobId()).build(),
            image.toBuilder().setBlobId(uv.blobId()).setWidth(9).build())) {
            assertThrows(IOException.class, () -> metadata(replace(manifest, bad)));
        }
        var conflict = manifest.toBuilder()
            .setCommonAssets(manifest.commonAssets().toBuilder()
                .addSounds(SoundProto.newBuilder().setName("conflict").setEncoding("OGG_OPUS").setChannels(1)
                    .setSampleRate(48000).setSamples(1).setFirstPage(java.nio.ByteBuffer.allocate(0))
                    .addChunkIds(image.blobId()).build())
                .build())
            .build();
        assertTrue(
            assertThrows(IOException.class, () -> metadata(conflict)).getMessage().contains("Conflicting roles"));
        var view = metadata(manifest);
        assertThrows(IOException.class, () -> view.getPlayer().validateEffectImages(() -> false,
            new FileChunkDataSource(temp.resolve("metadata.mxc"))));
    }

    @Test
    void payloadAdmissionRejectsMalformedBytesAndMediaThatDisagreesWithMetadata() throws Exception {
        setupEffects("");
        var manifest = open(compile()).getManifest();
        var target = manifest.renderTargets().get(0);
        var image = target.effectTextures().get("flow");
        var skin = target.textures().get("skin").toBuilder().clearEmissive().build();
        var base = manifest.toBuilder().clearRenderTargets()
            .addRenderTargets(target.toBuilder().putTextures("skin", skin).build()).build();
        var chunks = new FileChunkDataSource(temp.resolve("metadata.mxc"));
        for (var bad : List.of(image, image.withFormat("RGBA"), image.withFormat("WEBP"), image.withWidth(2))) {
            var bytes = bad == image ? new byte[] {1, 2, 3} : Files.readAllBytes(raw.resolve("flow.png"));
            var view = metadata(replace(base, bad), bytes);
            assertThrows(IOException.class, () -> view.getPlayer().validateEffectImages(() -> false, chunks));
        }
        var valid = metadata(base, Files.readAllBytes(raw.resolve("flow.png")));
        valid.getPlayer().validateEffectImages(() -> false, chunks);
    }

    private static ManifestProto replace(ManifestProto original, ImageProto image) {
        return original.toBuilder().clearRenderTargets()
            .addRenderTargets(original.renderTargets().get(0).toBuilder().putEffectTextures("flow", image).build())
            .build();
    }

    private ModelFileView metadata(ManifestProto manifest) throws Exception {
        return metadata(manifest, null);
    }

    private ModelFileView metadata(ManifestProto manifest, byte[] flow) throws Exception {
        var path = temp.resolve("metadata.mxc");
        try (var writer = new ModelFileWriter();
            var out = Files.newByteChannel(path, java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.TRUNCATE_EXISTING, java.nio.file.StandardOpenOption.WRITE)) {
            if (flow != null) {
                var id = manifest.renderTargets().get(0).effectTextures().get("flow").blobId();
                while (writer.nextBlobId() < id)
                    writer.addBlob(ArrayBuffer.borrow(new byte[] {0}), 0);
                assertEquals(id, writer.addBlob(ArrayBuffer.borrow(flow), 0));
            }
            writer.setManifest(manifest);
            writer.write(out);
        }
        return open(path);
    }

    private void setupEffects(String prefix) throws Exception {
        png("skin_e.png", 0x008081ff);
        png("flow.png", 0x00808011);
        png("normal.png", 0xffffffff);
        Files.writeString(raw.resolve("ysm.json"), MANIFEST.formatted(prefix,
            "{\"uv\":\"skin.png\",\"normal\":\"normal.png\"}", ",\"effects\":\"effects.json\""));
        Files.writeString(raw.resolve("effects.json"), EFFECTS);
        Files.writeString(raw.resolve("coat.frag"), SHADER);
    }

    private static void assertPixel(ImageSource source, int r, int g, int b, int a) throws IOException {
        try (var image = source.open(); var pixels = image.decodeToBuffer()) {
            var bytes = new byte[4];
            pixels.nio().get(bytes);
            assertArrayEquals(new byte[] {(byte)r, (byte)g, (byte)b, (byte)a}, bytes);
        }
    }

    private Path compile() {
        try (var dir = new Directory(raw)) {
            return ModelParser.parse(dir, temp, DefaultAnimationFilter.keepAll());
        }
    }

    private static ModelFileView open(Path path) throws IOException {
        try (var channel = FileChannel.open(path)) {
            return new ModelFileView(channel);
        }
    }

    private void png(String file, int argb) throws IOException {
        var image = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
        image.setRGB(0, 0, argb);
        assertTrue(ImageIO.write(image, "png", raw.resolve(file).toFile()));
    }
}
