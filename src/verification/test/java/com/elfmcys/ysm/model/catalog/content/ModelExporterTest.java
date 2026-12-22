package com.elfmcys.ysm.model.catalog.content;

import com.elfmcys.ysm.model.storage.TestPreviews;

import com.elfmcys.ysm.buffer.BufferType;
import com.elfmcys.ysm.format.container.AssetContainerConstant;
import com.elfmcys.ysm.format.parser.DefaultAnimationFilter;
import com.elfmcys.ysm.format.parser.ModelParser;
import com.elfmcys.ysm.expression.inventory.RoamingFieldsClosure;
import com.elfmcys.ysm.format.schema.model.ModelFileConstant;
import com.elfmcys.ysm.format.schema.model.ModelFileWriter;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.content.DirectContainerAdmission;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.catalog.source.ModelCatalogSource;
import com.elfmcys.ysm.model.catalog.source.ModelSourceDiscovery;
import com.elfmcys.ysm.model.catalog.source.ModelSourceKind;
import com.elfmcys.ysm.model.catalog.source.RootInventoryState;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSourceProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.PreviewSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class ModelExporterTest {
    @TempDir
    static Path fixtures;
    @TempDir
    Path temp;
    private static Path sourceFile;

    @Test
    void physicsDeclarationsSurviveWithoutRawAndIgnoredHardLinkProgramsDoNotLeak() throws Exception {
        var raw = Files.createDirectory(temp.resolve("raw"));
        Files.writeString(raw.resolve("ysm.json"), """
            {"files":{"player":{"model":{"main":"model.json","arm":"model.json"},
                      "texture":["skin.png"],"physics":"physics.json"}}}
            """);
        Files.writeString(raw.resolve("model.json"), """
            {"minecraft:geometry":[{"bones":[{"name":"body"},
                {"name":"hair","parent":"body","pivot":[0,16,0]},
                {"name":"tip","parent":"hair","pivot":[0,32,0]}]}]}
            """);
        Files.writeString(raw.resolve("physics.json"), """
            {"chains":[{"root_bone":"hair","radius":0.04,"target_pose":{"animation_if":"1 +"},
              "pull":{"curve":[0.8,0.2],"multiplier":"v.roaming.pull"},
              "active":"v.roaming.show"}],
             "chain_links":[{"pairs":[["hair","tip"]],"hard_limit":true,
              "pull":"v.roaming.ignored +","spring":"v.roaming.unused"}]}
            """);
        var output = temp.resolve("portable.ysm");
        try (var preview = TestPreviews.blank(); var directory = new Directory(raw)) {
            Files.write(raw.resolve("skin.png"), preview.bytes());
            var compiled = ModelParser.compile(directory, temp.resolve("converted"), DefaultAnimationFilter.keepAll());
            assertEquals(1, compiled.diagnostics().size());
            assertTrue(compiled.diagnostics().get(0).sourceFailure().location().value().contains("animation_if"));
            var source = open(compiled.stagedContainer());
            try (var representation = source.representation()) {
                ModelExporter.export(source, preview, output, null);
            }
        }
        Files.move(raw, temp.resolve("removed"));
        var exported = open(output);
        try (var representation = exported.representation()) {
            var view = exported.modelFile();
            var target = view.getPlayer();
            assertEquals(List.of("pull", "show"), target.roamingFields());
            var model = target.readDefinition(() -> false, exported.chunks());
            var sources = model.physics().get("main").sources();
            assertEquals(List.of(PhysicsQuantity.ACTIVE, PhysicsQuantity.CHAIN_PULL, PhysicsQuantity.TARGET_POSE),
                sources.stream().map(PhysicsSourceProto::quantity).toList());
            assertEquals(List.of(5, 6, 2), sources.stream().map(source -> source.targets().size()).toList());
            for (var source : sources) {
                assertEquals(1, source.program().format());
                assertTrue(source.program().hasBytecode() && source.program().bytecode().hasRemaining());
            }
            RoamingFieldsClosure.requireSelf(target.id(), target.roamingFields(), model,
                view.getCommon().readStringDataIfPresent(() -> false, exported.chunks()),
                view.getMetadata().getSettings());
        }
    }

    @BeforeAll
    static void parseSource() throws Exception {
        var manifest = ModelExporterTest.class.getResource("/assets/ysm/builtin/misc/1_alex/ysm.json");
        var directory = Path.of(Objects.requireNonNull(manifest).toURI()).getParent();
        try (var vfs = new Directory(directory)) {
            sourceFile = ModelParser.parse(vfs, Files.createDirectories(fixtures.resolve("raw")),
                DefaultAnimationFilter.keepAll());
        }
    }

    @Test
    void rawConversionAndReExportPreserveTheOriginBehaviorLevel() throws Exception {
        var manifest = ModelExporterTest.class.getResource("/assets/ysm/builtin/misc/1_alex/ysm.json");
        var input = Path.of(Objects.requireNonNull(manifest).toURI()).getParent();
        var directory = temp.resolve("raw");
        org.apache.commons.io.FileUtils.copyDirectory(input.toFile(), directory.toFile());
        var descriptor = directory.resolve("ysm.json");
        var model = com.google.gson.JsonParser.parseString(Files.readString(descriptor)).getAsJsonObject();
        model.getAsJsonObject("properties").remove("origin_ver");
        Files.writeString(descriptor, model.toString());
        for (int originVer : new int[] {0, 18, 19, 32,
            com.elfmcys.ysm.format.schema.model.ModelOriginVersion.CURRENT}) {
            final Path converted;
            try (var vfs = new Directory(directory)) {
                converted = ModelParser
                    .compile(vfs, temp.resolve("origin-" + originVer), DefaultAnimationFilter.keepAll(),
                        com.elfmcys.ysm.format.schema.model.ModelOriginVersion.toModVersion(originVer))
                    .stagedContainer();
            }
            var source = open(converted);
            try {
                assertEquals(originVer, source.modelFile().getMetadata().originVer());
                var output = temp.resolve("export-" + originVer + ".ysm");
                ModelExporter.export(source, TestPreviews.blank(), output, "fixture");
                var exported = open(output);
                try {
                    assertEquals(originVer, exported.modelFile().getMetadata().originVer());
                    assertEquals(originVer < com.elfmcys.ysm.format.schema.model.ModelOriginVersion.CURRENT,
                        exported.modelFile().getMetadata().expressionOptions().divZeroFallback());
                    assertEquals(source.modelFile().getMetadata().expressionOptions(),
                        exported.modelFile().getMetadata().expressionOptions());
                    assertEquals(source.modelFile().getManifest().info().properties().originVer(),
                        exported.modelFile().getManifest().info().properties().originVer());
                } finally {
                    exported.representation().close();
                }
            } finally {
                source.representation().close();
            }
        }
    }

    @Test
    void mismatchedOrdinaryImageFailsBeforeReplacingTheDestination() throws Exception {
        var bad = temp.resolve("wrong-width.mxc");
        var output = temp.resolve("existing.mxc");
        var source = open(sourceFile);
        try (var representation = source.representation(); var preview = TestPreviews.blank();
            var writer = new ModelFileWriter(); var file = Files.newByteChannel(bad,
                java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)) {
            ModelExporter.export(source, preview, output, null);
            var view = source.modelFile();
            var player = view.getPlayer();
            var name = player.getTextureNames().iterator().next();
            var skin = player.textureDescriptor(name);
            var changed = skin.toBuilder().setUv(skin.uv().withWidth(1)).build();
            assertNotEquals(skin, changed);
            var manifest = view.getManifest().toBuilder().clearRenderTargets();
            for (var target : view.getRenderTargets()) {
                manifest.addRenderTargets(target == player
                    ? target.descriptor().toBuilder().putTextures(name, changed).build() : target.descriptor());
            }
            writer.setManifest(manifest.build());
            for (var chunk : view.getFileView().getAssetView().getChunkTable().values()) {
                if (!chunk.type().equals(AssetContainerConstant.VERIFICATION_CHUNK_TYPE)
                    && !chunk.type().equals(ModelFileConstant.MANIFEST_CHUNK_NAME))
                    writer.addStoredChunk(chunk, source.chunks().readStoredVerified(chunk, BufferType.ARRAY));
            }
            writer.write(file);
        }
        var before = Files.readAllBytes(output);
        var reopened = open(bad);
        try (var representation = reopened.representation(); var preview = TestPreviews.blank()) {
            var failure = assertThrows(java.io.IOException.class, () -> ModelExporter.export(reopened, preview, output,
                null, replacement -> fail("Invalid ordinary texture reached export commit")));
            assertTrue(failure.getMessage().contains("dimensions"), failure.getMessage());
        }
        assertArrayEquals(before, Files.readAllBytes(output));
    }

    @Test
    void generatedPreviewMakesACompleteDirectArtifactAndPreservesModelDeclarations() throws Exception {
        var sourceBytes = Files.readAllBytes(sourceFile);
        var source = open(sourceFile);
        var output = temp.resolve("portable.ysm");
        try {
            ModelExporter.export(source, TestPreviews.blank(), output, "fixture");
            assertArrayEquals(sourceBytes, Files.readAllBytes(sourceFile));
            var exported = open(output);
            try {
                DirectContainerAdmission.requireEmbeddedPreview(exported);
                assertEquals(source.representation().modelId(), exported.representation().modelId());
                assertNotEquals(source.representation().containerId(), exported.representation().containerId());
                assertEquals(source.modelFile().getManifest().commonAssets(),
                    exported.modelFile().getManifest().commonAssets());
                assertEquals(source.modelFile().getManifest().renderTargets(),
                    exported.modelFile().getManifest().renderTargets());
                assertEquals(source.modelFile().getManifest().info().metadataUnsafe(),
                    exported.modelFile().getManifest().info().metadataUnsafe());
                assertEquals(PreviewSource.GENERATED, exported.modelFile().getThumbnailPreviewSource());
                try (var image = exported.modelFile().thumbnailSource(exported.chunks()).open();
                    var decoded = image.decodeToBuffer()) {
                    assertEquals(1, image.width());
                    assertEquals(1, image.height());
                    var rgba = new byte[decoded.size()];
                    decoded.nio().get(rgba);
                    assertArrayEquals(new byte[] {0, 0, 0, (byte)0xff}, rgba);
                }
                assertEquals("fixture", exported.modelFile().getManifest().info().exportUnsafe().extra());
            } finally {
                exported.representation().close();
            }
        } finally {
            source.representation().close();
        }
    }

    @Test
    void currentContainerWrittenWithExportSuffixIsRediscoveredAsDirectArtifact() throws Exception {
        var source = open(sourceFile);
        var output = temp.resolve("portable.ysm");
        try {
            ModelExporter.export(source, TestPreviews.blank(), output, null);
        } finally {
            source.representation().close();
        }

        var inventory = assertInstanceOf(RootInventoryState.Complete.class,
            ModelSourceDiscovery.inventory(new ModelCatalogSource(CatalogRootKind.MODELS, temp, false)));
        var observation = inventory.sources().values().stream()
            .filter(value -> value.absolutePath().equals(output.toAbsolutePath().normalize())).findFirst()
            .orElseThrow();

        assertEquals(ModelSourceKind.DIRECT_CONTAINER, observation.key().sourceKind());
    }

    @Test
    void existingPreviewIsCopiedExactlyAndFailedReplacementKeepsPriorOutput() throws Exception {
        var source = open(sourceFile);
        var output = temp.resolve("stable.ysm");
        try {
            ModelExporter.export(source, TestPreviews.blank(), output, null);
        } finally {
            source.representation().close();
        }
        var stable = Files.readAllBytes(output);
        var exportedSource = open(output);
        try {
            ModelExporter.export(exportedSource, TestPreviews.blank(), temp.resolve("copy.ysm"), null);
            var copied = open(temp.resolve("copy.ysm"));
            try {
                assertStoredChunksEqual(exportedSource, copied);
            } finally {
                copied.representation().close();
            }
        } finally {
            exportedSource.representation().close();
        }

        var corruptFile = Files.copy(sourceFile, temp.resolve("corrupt.mxc"));
        var corrupt = open(corruptFile);
        var bytes = Files.readAllBytes(corruptFile);
        bytes[bytes.length - 1] ^= 1;
        Files.write(corruptFile, bytes);
        try {
            assertThrows(Exception.class, () -> ModelExporter.export(corrupt, TestPreviews.blank(), output, null));
            assertArrayEquals(stable, Files.readAllBytes(output));
        } finally {
            corrupt.representation().close();
        }
    }

    private static ManagedContainer open(Path file) throws Exception {
        return ManagedContainer.openDirect(file, new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("fixture")));
    }

    private static void assertStoredChunksEqual(ManagedContainer expected, ManagedContainer actual) throws Exception {
        var actualView = actual.modelFile().getFileView().getAssetView();
        for (var chunk : expected.modelFile().getFileView().getAssetView().getChunkTable().values()) {
            if (chunk.type().equals(AssetContainerConstant.VERIFICATION_CHUNK_TYPE)
                || chunk.type().equals(ModelFileConstant.MANIFEST_CHUNK_NAME))
                continue;
            var copied = actualView.getChunkInfo(chunk.type());
            assertNotNull(copied, chunk.type());
            assertEquals(chunk.encoding(), copied.encoding(), chunk.type());
            assertEquals(chunk.decodeSize(), copied.decodeSize(), chunk.type());
            assertEquals(chunk.flags(), copied.flags(), chunk.type());
            assertEquals(chunk.alignmentShift(), copied.alignmentShift(), chunk.type());
            assertArrayEquals(chunk.hash(), copied.hash(), chunk.type());
            {
                var left = expected.chunks().readStoredVerified(chunk, BufferType.ARRAY);
                var right = actual.chunks().readStoredVerified(copied, BufferType.ARRAY);
                try (var leftBytes = left.copyArray(); var rightBytes = right.copyArray()) {
                    assertArrayEquals(
                        Arrays.copyOfRange(leftBytes.array(), leftBytes.arrayOffset(),
                            leftBytes.arrayOffset() + leftBytes.size()),
                        Arrays.copyOfRange(rightBytes.array(), rightBytes.arrayOffset(),
                            rightBytes.arrayOffset() + rightBytes.size()),
                        chunk.type());

                }
            }
        }
    }
}
