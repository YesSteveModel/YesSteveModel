package com.elfmcys.ysm.format.schema.model;

import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.model.catalog.builtin.BuiltinModelMaterializer;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.storage.TestPreviews;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.common.ImageProto;
import com.elfmcys.ysm.proto.mixel.manifest.ManifestProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.CommonProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.PBRTextureSetProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.InfoProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.ModelSettingsProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.ModelStatsProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.PropertiesProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;
import com.elfmcys.ysm.testutil.ProtobufJavaOracle;
import com.elfmcys.ysm.util.ProtoUtil;
import com.google.protobuf.DynamicMessage;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RoamingFieldsContainerTest {
    private final MolangFrontend frontend = new MolangFrontend();

    @ParameterizedTest
    @ValueSource(strings = {"0a0432003a0012001a0412001a00", "0a0f32003a00420463617065420368617412001a0412001a00"})
    void matchesFixedCrossLanguageRenderTargetWire(String manifestHex) throws Exception {
        var bytes = HexFormat.of().parseHex(manifestHex);
        var expected = bytes[1] == 4 ? List.<String>of() : List.of("cape", "hat");
        var quickbuf = ManifestProto.parseFrom(bytes);
        assertEquals(expected, quickbuf.renderTargets().get(0).roamingFields());
        assertArrayEquals(bytes, ProtoUtil.serializeToArray(manifest(PropertiesProto.newBuilder().build())
            .addRenderTargets(target().addAllRoamingFields(expected).build()).build()));

        var oracle = ProtobufJavaOracle.parse("mixel.manifest.Manifest", bytes);
        var nested = (DynamicMessage)oracle
            .getRepeatedField(ProtobufJavaOracle.field(oracle.getDescriptorForType(), "render_targets"), 0);
        var fields = ProtobufJavaOracle.field(nested.getDescriptorForType(), "roaming_fields");
        assertEquals(8, fields.getNumber());
        assertEquals(expected, nested.getField(fields));
    }

    @ParameterizedTest
    @MethodSource("invalidDeclarations")
    void m1RejectsInvalidDeclarationsBeforeConsumingDefinition(List<String> fields, @TempDir Path path)
        throws Exception {
        var file = write(path, ModelDataProto.newBuilder().build(), fields, false);
        try (var channel = FileChannel.open(file)) {
            var failure = assertThrows(AssetLoadException.class, () -> new ModelFileView(channel));
            assertEquals(AssetLoadException.Reason.CONTENT, failure.reason());
        }
    }

    static Stream<List<String>> invalidDeclarations() {
        return Stream.of(List.of("hat", "cape"), List.of("hat", "hat"), List.of("1hat"), List.of("Hat"), List.of("é"),
            List.of(""), List.of("x".repeat(33)), numberedFields(129));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void m1AcceptsMissingFieldButM2RejectsTheFalseDeclaration(boolean projectile, @TempDir Path path) throws Exception {
        var definition = ModelDataProto.newBuilder().putAnimationFiles("main", animation(List.of("hat"))).build();
        var file = write(path, definition, List.of(), projectile);
        var container = open(file);
        try (var representation = container.representation()) {
            var target = representation.view().requireRenderTarget(projectile ? "projectile/0000" : "player");
            assertEquals(List.of(), target.roamingFields());
            assertContent(() -> BuiltinModelMaterializer.materialize(container), "does not match MAIN");
        }
    }

    @Test
    void m2Accepts128MainFieldsAndSeparatelyRejectsAnExtraArmField(@TempDir Path path) throws Exception {
        var main = numberedFields(128);
        var definition = ModelDataProto.newBuilder().putAnimationFiles("main", animation(main));
        var valid = open(write(path.resolve("valid"), definition.build(), main, false));
        try (var representation = valid.representation()) {
            assertEquals(main, representation.view().getPlayer().roamingFields());
            BuiltinModelMaterializer.materialize(valid);
        }

        definition.putAnimationFiles("fp_arm", animation(List.of("hat")));
        var invalid = open(write(path.resolve("overflow"), definition.build(), main, false));
        try (var representation = invalid.representation()) {
            assertEquals(main, representation.view().getPlayer().roamingFields());
            assertContent(() -> BuiltinModelMaterializer.materialize(invalid), "exceeds 128 fields");
        }
    }

    private AnimationFileProto animation(List<String> names) throws Exception {
        var source = names.stream().map(name -> "v.roaming." + name).reduce((a, b) -> a + " + " + b).orElseThrow();
        var program = frontend
            .compile(source, MolangFrontend.SourceMode.EXPRESSION, new MolangFrontend.SourceLocation("test/animation"))
            .program();
        return AnimationFileProto.newBuilder()
            .addAnimations(AnimationProto.newBuilder().setName("animation.test")
                .setBlendWeight(
                    ExpressionValueProto.newBuilder().setProgram(EncodedProgramMapper.toProto(program)).build())
                .build())
            .build();
    }

    private static List<String> numberedFields(int size) {
        return IntStream.range(0, size).mapToObj(index -> "field%03d".formatted(index)).toList();
    }

    private static Path write(Path root, ModelDataProto definition, List<String> fields, boolean projectile)
        throws Exception {
        var file = Files.createDirectories(root).resolve("fixture.mxc");
        try (
            var writer = new ModelFileWriter(); var output = Files.newByteChannel(file,
                java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE);
            var texture = TestPreviews.blank().open()) {
            var textureInfo = ImageProto.newBuilder().setBlobId(writer.addImageBlob(texture)).setWidth(texture.width())
                .setHeight(texture.height()).setFrameCount(1).setFormat(texture.format().name());
            int definitionId = writer.addProtoBlob(definition, 16);
            var player = target().setTargetId("player").setKind(RenderTargetKind.PLAYER)
                .setBlobId(projectile ? writer.addProtoBlob(ModelDataProto.newBuilder().build(), 16) : definitionId)
                .putTextures("default", PBRTextureSetProto.newBuilder().setUv(textureInfo.build()).build());
            var manifest = manifest(PropertiesProto.newBuilder().setModelId("hash:" + "0".repeat(64)).build());
            if (projectile) {
                manifest.addRenderTargets(player.build()).addRenderTargets(target().setTargetId("projectile/0000")
                    .setKind(RenderTargetKind.PROJECTILE).setBlobId(definitionId).addAllRoamingFields(fields).build());
            } else {
                manifest.addRenderTargets(player.addAllRoamingFields(fields).build());
            }
            writer.setManifest(manifest.build());
            writer.write(output);
        }
        return file;
    }

    private static ManifestProto.Builder manifest(PropertiesProto properties) {
        return ManifestProto.newBuilder().setCommonAssets(CommonProto.newBuilder().build()).setInfo(
            InfoProto.newBuilder().setProperties(properties).setSettings(SettingsProto.newBuilder().build()).build());
    }

    private static RenderTargetProto.Builder target() {
        return RenderTargetProto.newBuilder().setSettings(ModelSettingsProto.newBuilder().build())
            .setStats(ModelStatsProto.newBuilder().build());
    }

    private static ManagedContainer open(Path file) throws Exception {
        return ManagedContainer.openDirect(file, new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("fixture")));
    }

    private static void assertContent(org.junit.jupiter.api.function.Executable test, String diagnostic) {
        var failure = assertThrows(AssetLoadException.class, test);
        assertEquals(AssetLoadException.Reason.CONTENT, failure.reason());
        org.junit.jupiter.api.Assertions.assertTrue(failure.getMessage().contains(diagnostic), failure::getMessage);
    }
}
