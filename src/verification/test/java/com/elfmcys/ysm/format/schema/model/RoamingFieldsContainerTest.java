package com.elfmcys.ysm.format.schema.model;

import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.model.catalog.builtin.BuiltinModelMaterializer;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelExporter;
import com.elfmcys.ysm.model.storage.TestPreviews;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoPropertiesProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsMode;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuatProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsRigidBodyProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSphereProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsObject;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSourceProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.data.UserFunctionProto;
import com.elfmcys.ysm.proto.mixel.common.ImageProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.proto.mixel.manifest.ManifestProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.CommonProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.PBRTextureSetProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.InfoProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.ConfigFormsProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.ConfigLabelProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.ExtraAnimationButtonProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.ModelSettingsProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.ModelStatsProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.PropertiesProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;
import com.elfmcys.ysm.testutil.ProtobufJavaOracle;
import com.elfmcys.ysm.util.ProtoUtil;
import com.google.protobuf.DynamicMessage;

import java.nio.ByteBuffer;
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
    @ValueSource(booleans = {false, true})
    void independentPhysicsUsesItsOwnMainRegardlessOfArmFieldCount(boolean initial, @TempDir Path path)
        throws Exception {
        var declared = List.of("wind");
        var model = physics(program("v.roaming.wind"), initial).toBuilder().putAnimationFiles("fp_arm",
            animation(numberedFields(127)));
        var valid = open(write(path.resolve("valid"), model.build(), declared, false));
        try (var representation = valid.representation()) {
            assertEquals(declared, representation.view().getPlayer().roamingFields());
            BuiltinModelMaterializer.materialize(valid);
        }
        var wrong = open(write(path.resolve("wrong"), model.build(), List.of("other"), false));
        try (var representation = wrong.representation(); var preview = TestPreviews.blank()) {
            assertContent(() -> BuiltinModelMaterializer.materialize(wrong), "does not match MAIN");
            assertContent(() -> ModelExporter.export(wrong, preview, path.resolve("wrong.ysm"), null),
                "does not match MAIN");
        }
        model.putAnimationFiles("fp_arm", animation(numberedFields(128)));
        var overflow = open(write(path.resolve("overflow"), model.build(), declared, false));
        try (var representation = overflow.representation()) {
            BuiltinModelMaterializer.materialize(overflow);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void independentPhysicsRejectsSourceEmptyUnknownAndTruncatedPrograms(boolean initial, @TempDir Path path)
        throws Exception {
        var valid = program("1");
        var bad = List.of(ProgramProto.newBuilder().setSource("1").build(),
            ProgramProto.newBuilder().setFormat(1).build(), valid.withBytecode(ByteBuffer.allocate(0)),
            valid.withFormat(0), valid.withFormat(9), valid.withBytecode(ByteBuffer.wrap(new byte[] {1})));
        for (int i = 0; i < bad.size(); i++) {
            var content = open(write(path.resolve("invalid-" + i), physics(bad.get(i), initial), List.of(), false));
            try (var representation = content.representation(); var preview = TestPreviews.blank()) {
                var diagnostic = i == bad.size() - 1 ? "persistent-program inventory" : "Invalid physics definition";
                assertContent(() -> BuiltinModelMaterializer.materialize(content), diagnostic);
                assertContent(() -> ModelExporter.export(content, preview, path.resolve("bad.ysm"), null), diagnostic);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"main", "fp_arm", "function", "form"})
    void stagedExportRejectsInvalidNonPhysicsProgramsBeforeReplacingValidOutput(String location, @TempDir Path path)
        throws Exception {
        var output = path.resolve("stable.ysm");
        var valid = open(write(path.resolve("valid"), physics(program("1")), List.of(), false));
        try (var representation = valid.representation(); var preview = TestPreviews.blank()) {
            ModelExporter.export(valid, preview, output, null);
        }
        var expected = Files.readAllBytes(output);
        var source = ProgramProto.newBuilder().setSource("1").build();
        var definition = ModelDataProto.newBuilder();
        var strings = StringDataProto.newBuilder();
        var settings = SettingsProto.newBuilder();
        switch (location) {
            case "function" ->
                strings.addUserFunctions(UserFunctionProto.newBuilder().setName("test").setBody(source).build());
            case "form" -> settings.addExtraAnimationButtons(ExtraAnimationButtonProto.newBuilder().setId("button")
                .addConfigForms(ConfigFormsProto.newBuilder().setType("radio").setReadProgram(program("1"))
                    .setWriteProgram(program("1"))
                    .addLabels(ConfigLabelProto.newBuilder().setName("label").setActionProgram(source).build()).build())
                .build());
            default -> definition.putAnimationFiles(location, animation(source));
        }
        var file =
            write(path.resolve("invalid"), definition.build(), List.of(), false, strings.build(), settings.build());
        var content = open(file);
        try (var representation = content.representation(); var preview = TestPreviews.blank()) {
            assertContent(() -> BuiltinModelMaterializer.materialize(content), "persistent-program inventory");
            assertContent(() -> ModelExporter.export(content, preview, output, null), "persistent-program inventory");
            assertArrayEquals(expected, Files.readAllBytes(output));
        }
    }

    private static ModelDataProto physics(ProgramProto program) throws Exception {
        return physics(program, false);
    }

    private static ModelDataProto physics(ProgramProto program, boolean initial) throws Exception {
        var geometry = GeoModelProto.newBuilder()
            .addBones(BoneProto.newBuilder().setName("root").addPivot(0, 0, 0).addRotate(0, 0, 0).build())
            .setProperties(GeoPropertiesProto.newBuilder().setTextureWidth(1).setTextureHeight(1).build()).build();
        var bytes = ByteBuffer.wrap(ProtoUtil.serializeToArray(geometry));
        var physics = PhysicsModelProto.newBuilder();
        var target = PhysicsTargetProto.newBuilder();
        if (initial) {
            target.setKind(PhysicsObject.BODY).setField(PhysicsQuantity.RADIUS).setIndex(0);
            physics.addRigidBodies(PhysicsRigidBodyProto.newBuilder().setMode(PhysicsMode.MODE_0_BONE).setBone("root")
                .setSphere(PhysicsSphereProto.newBuilder().build())
                .setLocalPosition(PhysicsVec3Proto.newBuilder().setX(0).setY(0).setZ(0).build())
                .setLocalRotation(PhysicsQuatProto.newBuilder().setX(0).setY(0).setZ(0).setW(1).build())
                .setCollisionGroup(0).setNonCollisionMask(0).setLinearDamping(0).setAngularDamping(0).setRestitution(0)
                .setFriction(0).build());
        } else {
            target.setKind(PhysicsObject.MODEL).setField(PhysicsQuantity.GRAVITY).setAxis(0);
            physics.setGravity(PhysicsVec3Proto.newBuilder().setY(-9.81F).setZ(0).build());
        }
        physics.addSources(
            PhysicsSourceProto.newBuilder().setQuantity(initial ? PhysicsQuantity.RADIUS : PhysicsQuantity.GRAVITY)
                .setProgram(program).addTargets(target.build()).build());
        return ModelDataProto.newBuilder().putGeoModels("main", bytes).putGeoModels("arm", bytes)
            .putPhysics("main", physics.build()).build();
    }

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
            List.of(""), List.of("x".repeat(33)));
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
    void m2PreservesAllMainFieldsBeyondTheWireLimitAndAcceptsExtraArmFields(@TempDir Path path) throws Exception {
        var main = numberedFields(129);
        var definition = ModelDataProto.newBuilder().putAnimationFiles("main", animation(main));
        var valid = open(write(path.resolve("valid"), definition.build(), main, false));
        try (var representation = valid.representation()) {
            assertEquals(main, representation.view().getPlayer().roamingFields());
            BuiltinModelMaterializer.materialize(valid);
        }

        definition.putAnimationFiles("fp_arm", animation(List.of("hat")));
        var withArm = open(write(path.resolve("with-arm"), definition.build(), main, false));
        try (var representation = withArm.representation()) {
            assertEquals(main, representation.view().getPlayer().roamingFields());
            BuiltinModelMaterializer.materialize(withArm);
        }
    }

    private AnimationFileProto animation(List<String> names) throws Exception {
        var source = names.stream().map(name -> "v.roaming." + name).reduce((a, b) -> a + " + " + b).orElseThrow();
        return animation(program(source));
    }

    private ProgramProto program(String source) throws Exception {
        return EncodedProgramMapper.toProto(frontend
            .compile(source, MolangFrontend.SourceMode.EXPRESSION, new MolangFrontend.SourceLocation("test/animation"))
            .program());
    }

    private static AnimationFileProto animation(ProgramProto program) {
        return AnimationFileProto.newBuilder().addAnimations(AnimationProto.newBuilder().setName("animation.test")
            .setBlendWeight(ExpressionValueProto.newBuilder().setProgram(program).build()).build()).build();
    }

    private static List<String> numberedFields(int size) {
        return IntStream.range(0, size).mapToObj(index -> "field%03d".formatted(index)).toList();
    }

    private static Path write(Path root, ModelDataProto definition, List<String> fields, boolean projectile)
        throws Exception {
        return write(root, definition, fields, projectile, null, SettingsProto.newBuilder().build());
    }

    private static Path write(Path root, ModelDataProto definition, List<String> fields, boolean projectile,
        StringDataProto strings, SettingsProto settings) throws Exception {
        var file = Files.createDirectories(root).resolve("fixture.mxc");
        try (var writer = new ModelFileWriter();
            var output = Files.newByteChannel(file, java.nio.file.StandardOpenOption.CREATE_NEW,
                java.nio.file.StandardOpenOption.WRITE);
            var preview = TestPreviews.blank(); var texture = preview.open()) {
            var textureInfo = ImageProto.newBuilder().setBlobId(writer.addImageBlob(texture)).setWidth(texture.width())
                .setHeight(texture.height()).setFrameCount(1).setFormat(texture.format().name());
            int definitionId = writer.addProtoBlob(definition, 16);
            var player = target().setTargetId("player").setKind(RenderTargetKind.PLAYER)
                .setBlobId(projectile ? writer.addProtoBlob(ModelDataProto.newBuilder().build(), 16) : definitionId)
                .putTextures("default", PBRTextureSetProto.newBuilder().setUv(textureInfo.build()).build());
            var properties =
                PropertiesProto.newBuilder().setModelId("hash:" + "0".repeat(64)).setOriginVer("2.6.5").build();
            var manifest = ManifestProto.newBuilder().setCommonAssets(CommonProto.newBuilder().build())
                .setInfo(InfoProto.newBuilder().setProperties(properties).setSettings(settings).build());
            if (strings != null && !strings.userFunctions().isEmpty())
                manifest.setCommonAssets(
                    CommonProto.newBuilder().setStringsBlobId(writer.addProtoBlob(strings, 16)).build());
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
