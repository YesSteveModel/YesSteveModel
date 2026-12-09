package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.format.AssetLoadException;
import com.elfmcys.ysm.format.schema.model.ModelFileWriter;
import com.elfmcys.ysm.format.vfs.Directory;
import com.elfmcys.ysm.model.catalog.content.ManagedContainer;
import com.elfmcys.ysm.model.catalog.content.ModelExporter;
import com.elfmcys.ysm.model.domain.CatalogLocation;
import com.elfmcys.ysm.model.domain.CatalogRootKind;
import com.elfmcys.ysm.model.domain.ModelPath;
import com.elfmcys.ysm.model.storage.TestPreviews;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsRigidBodyProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import com.elfmcys.ysm.proto.mixel.manifest.ManifestProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.CommonProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetProto;
import com.elfmcys.ysm.testutil.ProtobufJavaOracle;
import com.elfmcys.ysm.util.ProtoUtil;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.protobuf.DynamicMessage;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import javax.imageio.ImageIO;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class PhysicsAssetAdmissionTest {
    private static final String RAW_PHYSICS = """
        {"rigid_bodies":[
          {"mode":"MODE_0_BONE","bone":"root","shape":{"type":"none"},
           "local_position":[0,0,0],"local_rotation":[0,0,0,1],"collision_group":0,"non_collision_mask":0,
           "linear_damping":0,"angular_damping":0,"restitution":0,"friction":0},
          {"mode":"MODE_2_PHYSICS_BONE","bone":"leaf","shape":{"type":"sphere","radius":0.25},"mass":1,
           "local_position":[0,0,0],"local_rotation":[0,0,0,1],"collision_group":0,"non_collision_mask":0,
           "linear_damping":0,"angular_damping":0,"restitution":0,"friction":0},
          {"mode":"MODE_1_PHYSICS","shape":{"type":"sphere","radius":0.25},"mass":1,
           "local_position":[0,0,0],"local_rotation":[0,0,0,1],"collision_group":0,"non_collision_mask":0,
           "linear_damping":0,"angular_damping":0,"restitution":0,"friction":0}],
         "joints":[{"body_a":0,"body_b":1,"anchor_position":[0,1,0],"anchor_rotation":[0,0,0,1],
           "translation_limit_min":[0,0,0],"translation_limit_max":[0,0,0],
           "rotation_limit":{"type":"CONE","twist_min":-180,"twist_max":180,"cone_half_angle":180},
           "spring":{"type":"STIFFNESS","linear_stiffness":[0,0,0],"angular_stiffness":[0,0,0]}}]}
        """;

    @TempDir
    static Path fixtures;
    private static Fixture valid;

    @BeforeAll
    static void compileAndExportValidFixture() throws IOException {
        var file = compileRaw(fixtures, RAW_PHYSICS);
        var source = open(file);
        try {
            var player = source.modelFile().getPlayer();
            var definition = player.readDefinition(() -> false, source.chunks());
            assertTrue(definition.hasPhysics());
            var output = ModelExporter.export(source, TestPreviews.blank(), fixtures.resolve("valid.ysm"), null);
            valid = new Fixture(source.modelFile().getManifest(), player.descriptor(), definition,
                Files.readAllBytes(output));
        } finally {
            source.representation().close();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rejections")
    void rejectsAtRawM2AndExport(Mutation mutation, @TempDir Path temp) throws IOException {
        var raw = JsonParser.parseString(RAW_PHYSICS).getAsJsonObject();
        mutation.raw().accept(raw);
        var rawFailure = assertThrows(UncheckedIOException.class, () -> compileRaw(temp, raw.toString()));
        assertDiagnostic(rawFailure, mutation.rawDiagnostic());

        var physics = mutation.wire().apply(valid.definition().physicsUnsafe());
        var payload = ProtoUtil.serializeToArray(valid.definition().withPhysics(physics));
        var file = writeContainer(temp.resolve("invalid.mxc"), payload, null);
        var source = open(file);
        try {
            var failure = assertThrows(AssetLoadException.class,
                () -> source.modelFile().getPlayer().readDefinition(() -> false, source.chunks()));
            assertContentFailure(failure, mutation.wireDiagnostic());
            assertFailedExportPreservesPriorFile(source, temp, mutation.wireDiagnostic());
        } finally {
            source.representation().close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"false\"", "0", "null", "{}", "[]"})
    void rejectsNonBooleanVisibilityAtEachRawEntry(String input, @TempDir Path temp) throws IOException {
        var raw = JsonParser.parseString(RAW_PHYSICS).getAsJsonObject();
        body(raw, 0).add("disable_when_hidden", JsonParser.parseString(input));
        var colliders = """
            {"colliders":[{"bone":"root","shape":{"type":"sphere","radius":0.25},"disable_when_hidden":%s}]}
            """.formatted(input);
        var chains = """
            {"chains":[{"root_bone":"leaf","radius":0.25,"disable_when_hidden":%s}]}
            """.formatted(input);
        var inputs = List.of(raw.toString(), colliders, chains);
        var roles = List.of("rigid_bodies", "colliders", "chains");
        for (int index = 0; index < roles.size(); index++) {
            var role = roles.get(index);
            var directory = Files.createDirectory(temp.resolve(role));
            var json = inputs.get(index);
            var failure = assertThrows(UncheckedIOException.class, () -> compileRaw(directory, json));
            assertDiagnostic(failure, "physics." + role + "[0].disable_when_hidden: expected a boolean");
        }
    }

    @Test
    void admitsVisibilityPresenceFromIndependentProtobuf(@TempDir Path temp) throws IOException {
        var model = ProtobufJavaOracle
            .parse("mixel.asset.model.ModelData", ProtoUtil.serializeToArray(valid.definition())).toBuilder();
        var physicsField = ProtobufJavaOracle.field(model.getDescriptorForType(), "physics");
        var physics = ((DynamicMessage)model.getField(physicsField)).toBuilder();
        var bodies = ProtobufJavaOracle.field(physics.getDescriptorForType(), "rigid_bodies");
        for (int index = 1; index <= 2; index++) {
            var body = ((DynamicMessage)physics.getRepeatedField(bodies, index)).toBuilder();
            var flag = ProtobufJavaOracle.field(body.getDescriptorForType(), "disable_when_hidden");
            assertEquals(21, flag.getNumber());
            physics.setRepeatedField(bodies, index, body.setField(flag, index == 2).build());
        }
        var payload = model.setField(physicsField, physics.build()).build().toByteArray();
        var source = open(writeContainer(temp.resolve("visibility.mxc"), payload, null));
        try {
            var definition = source.modelFile().getPlayer().readDefinition(() -> false, source.chunks());
            assertEquals(List.of(Optional.empty(), Optional.of(false), Optional.of(true)), definition.physicsUnsafe()
                .rigidBodies().stream().map(PhysicsRigidBodyProto::disableWhenHidden).toList());
        } finally {
            source.representation().close();
        }
    }

    @Test
    void rejectsWireMissingDefaultedScalarCollisionGroup(@TempDir Path temp) throws IOException {
        var physics = withBody(valid.definition().physicsUnsafe(), 0,
            body -> body.toBuilder().clearCollisionGroup().build());
        var payload = ProtoUtil.serializeToArray(valid.definition().withPhysics(physics));
        var file = writeContainer(temp.resolve("missing-group.mxc"), payload, null);
        var source = open(file);
        try {
            var failure = assertThrows(AssetLoadException.class,
                () -> source.modelFile().getPlayer().readDefinition(() -> false, source.chunks()));
            assertContentFailure(failure, "collision_group");
            assertFailedExportPreservesPriorFile(source, temp, "collision_group");
        } finally {
            source.representation().close();
        }
    }

    @ParameterizedTest
    @EnumSource(value = RenderTargetKind.class, names = {"PROJECTILE", "VEHICLE"})
    void invalidNonPlayerPhysicsPreventsExportOfAValidPlayer(RenderTargetKind kind, @TempDir Path temp)
        throws IOException {
        var file = writeContainer(temp.resolve("mixed.mxc"), ProtoUtil.serializeToArray(valid.definition()), kind);
        var source = open(file);
        try {
            var player = source.modelFile().getPlayer().readDefinition(() -> false, source.chunks());
            assertEquals(valid.definition().physicsUnsafe(), player.physicsUnsafe());
            var targetId = nonPlayerTargetId(kind);
            var target = source.modelFile().requireRenderTarget(targetId);
            var failure = assertThrows(AssetLoadException.class,
                () -> target.readDefinition(() -> false, source.chunks()));
            assertContentFailure(failure, "Physics is only allowed on the player target: " + targetId);
            assertFailedExportPreservesPriorFile(source, temp, targetId);
        } finally {
            source.representation().close();
        }
    }

    private static Stream<Mutation> rejections() {
        return Stream.of(
            new Mutation("bone only exists in arm geometry",
                raw -> body(raw, 1).addProperty("bone", "arm_only"),
                wire -> withBody(wire, 1, body -> body.withBone("arm_only")), "unknown bone"),
            new Mutation("duplicate dynamic writeback",
                raw -> body(raw, 2).addProperty("bone", "leaf"),
                wire -> withBody(wire, 2, body -> body.withBone("leaf")), "multiple dynamic"),
            new Mutation("kinematic body with a dynamic ancestor",
                raw -> body(raw, 0).addProperty("bone", "tip"),
                wire -> withBody(wire, 0, body -> body.withBone("tip")), "Mode 0 bone"),
            new Mutation("immobile reference with a dynamic ancestor",
                raw -> body(raw, 2).addProperty("immobile_ref_bone", "tip"),
                wire -> withBody(wire, 2, body -> body.withImmobileRefBone("tip")), "immobile_ref_bone"),
            new Mutation("ANIMATION joint with an unbound body", raw -> {
                joint(raw).addProperty("body_b", 2);
                joint(raw).addProperty("target_pose", "ANIMATION");
            }, wire -> withJoint(wire, joint -> joint.withBodyB(2).withTargetPose(PhysicsTargetPose.ANIMATION)),
                "ANIMATION"),
            new Mutation("nonfinite scalar",
                raw -> body(raw, 1).add("gravity_scale", JsonParser.parseString("1e400")),
                wire -> withBody(wire, 1, body -> body.withGravityScale(Float.NaN)), "gravity_scale"),
            new Mutation("cone limit greater than pi",
                raw -> joint(raw).getAsJsonObject("rotation_limit").addProperty("cone_half_angle", 181),
                wire -> withJoint(wire, joint -> joint.withCone(joint.cone().withConeHalfAngle((float)Math.PI + 0.01f))),
                "cone_half_angle"),
            new Mutation("missing required zero-valued scalar",
                raw -> joint(raw).remove("body_a"),
                wire -> withJoint(wire, joint -> joint.toBuilder().clearBodyA().build()), "body_a"),
            new Mutation("out-of-range non_collision_set",
                raw -> body(raw, 1).addProperty("non_collision_set", 65536),
                wire -> withBody(wire, 1, body -> body.withNonCollisionSet(65536)), "non_collision_set"),
            new Mutation("missing required vector component",
                raw -> body(raw, 0).getAsJsonArray("local_position").remove(2),
                wire -> withBody(wire, 0,
                    body -> body.withLocalPosition(body.localPosition().toBuilder().clearZ().build())),
                "local_position", "local_position.z"),
            new Mutation("unknown mode",
                raw -> body(raw, 0).addProperty("mode", "UNKNOWN_MODE"),
                wire -> withBody(wire, 0, body -> body.withModeValue(99)), "mode"),
            new Mutation("513 bodies", raw -> {
                var bodies = raw.getAsJsonArray("rigid_bodies");
                for (int index = 0; index < 510; index++) bodies.add(body(raw, 2));
            }, wire -> wire.toBuilder().addAllRigidBodies(Collections.nCopies(510, wire.rigidBodies().get(2))).build(),
                "rigid body count"),
            new Mutation("1025 joints", raw -> {
                var joints = raw.getAsJsonArray("joints");
                for (int index = 0; index < 1024; index++) joints.add(joint(raw));
            }, wire -> wire.toBuilder().addAllJoints(Collections.nCopies(1024, wire.joints().get(0))).build(),
                "joint count"));
    }

    private static JsonObject body(JsonObject raw, int index) {
        return raw.getAsJsonArray("rigid_bodies").get(index).getAsJsonObject();
    }

    private static JsonObject joint(JsonObject raw) {
        return raw.getAsJsonArray("joints").get(0).getAsJsonObject();
    }

    private static PhysicsModelProto withBody(PhysicsModelProto wire, int index,
        UnaryOperator<PhysicsRigidBodyProto> change) {
        var bodies = new ObjectArrayList<>(wire.rigidBodies());
        bodies.set(index, change.apply(bodies.get(index)));
        return wire.withRigidBodies(bodies);
    }

    private static PhysicsModelProto withJoint(PhysicsModelProto wire, UnaryOperator<PhysicsJointProto> change) {
        return wire.toBuilder().clearJoints().addJoints(change.apply(wire.joints().get(0))).build();
    }

    private static Path compileRaw(Path directory, String physics) throws IOException {
        var input = Files.createDirectory(directory.resolve("raw"));
        Files.writeString(input.resolve("ysm.json"), """
            {"files":{"player":{"model":{"main":"main.json","arm":"arm.json"},
                                "texture":["skin.png"],"physics":"physics.json"}}}
            """);
        Files.writeString(input.resolve("main.json"), """
            {"minecraft:geometry":[{"bones":[{"name":"root"},
              {"name":"leaf","parent":"root","pivot":[0,16,0]},
              {"name":"tip","parent":"leaf","pivot":[0,32,0]}]}]}
            """);
        Files.writeString(input.resolve("arm.json"), """
            {"minecraft:geometry":[{"bones":[{"name":"arm_only"}]}]}
            """);
        Files.writeString(input.resolve("physics.json"), physics);
        var pixel = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB);
        pixel.setRGB(0, 0, 0xffffffff);
        assertTrue(ImageIO.write(pixel, "png", input.resolve("skin.png").toFile()));
        try (var source = new Directory(input)) {
            return ModelParser.compile(source, directory.resolve("compiled"), DefaultAnimationFilter.keepAll())
                .stagedContainer();
        }
    }

    private static Path writeContainer(Path path, byte[] payload, @Nullable RenderTargetKind additionalTarget)
        throws IOException {
        try (var writer = new ModelFileWriter(); var image = TestPreviews.blank().open();
            var definitionBytes = ArrayBuffer.move(payload);
            var output = FileChannel.open(path, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            var texture = valid.player().textures().get("skin");
            var uv = texture.uv().toBuilder().setBlobId(writer.addImageBlob(image)).setFormat(image.format().name())
                .setWidth(image.width()).setHeight(image.height()).setFrameCount(1).build();
            var player = valid.player().toBuilder().clearTextures().setBlobId(writer.addBlob(definitionBytes, 0))
                .putTextures("skin", texture.withUv(uv)).build();
            var manifest = valid.manifest().toBuilder().clearRenderTargets().addRenderTargets(player)
                .setCommonAssets(CommonProto.newBuilder().setStringsBlobId(0).build());
            if (additionalTarget != null) {
                var definition = valid.definition();
                var nonPlayer = ModelDataProto.newBuilder().putGeoModels("main", definition.geoModels().get("main"))
                    .setPhysics(definition.physicsUnsafe()).build();
                var match = additionalTarget == RenderTargetKind.PROJECTILE ? "minecraft:arrow" : "minecraft:boat";
                manifest.addRenderTargets(player.toBuilder().setKind(additionalTarget)
                    .setTargetId(nonPlayerTargetId(additionalTarget)).addMatch(match)
                    .setBlobId(writer.addProtoBlob(nonPlayer, 0)).build());
            }
            writer.setManifest(manifest.build());
            writer.write(output);
        }
        return path;
    }

    private static String nonPlayerTargetId(RenderTargetKind kind) {
        return kind.name().toLowerCase(Locale.ROOT) + "/0000";
    }

    private static void assertFailedExportPreservesPriorFile(ManagedContainer source, Path temp, String diagnostic)
        throws IOException {
        var output = Files.write(temp.resolve("prior.ysm"), valid.exportedBytes());
        var failure = assertThrows(AssetLoadException.class,
            () -> ModelExporter.export(source, TestPreviews.blank(), output, null));
        assertContentFailure(failure, diagnostic);
        assertArrayEquals(valid.exportedBytes(), Files.readAllBytes(output));
    }

    private static ManagedContainer open(Path file) throws IOException {
        return ManagedContainer.openDirect(file,
            new CatalogLocation(CatalogRootKind.MODELS, new ModelPath("physics-fixture")));
    }

    private static void assertContentFailure(AssetLoadException failure, String diagnostic) {
        assertEquals(AssetLoadException.Reason.CONTENT, failure.reason());
        assertDiagnostic(failure, diagnostic);
    }

    private static void assertDiagnostic(Throwable failure, String expected) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause.getMessage() != null && cause.getMessage().contains(expected)) {
                return;
            }
        }
        fail("Expected diagnostic containing " + expected, failure);
    }

    private record Fixture(ManifestProto manifest, RenderTargetProto player, ModelDataProto definition,
        byte[] exportedBytes) {}

    private record Mutation(String description, Consumer<JsonObject> raw, UnaryOperator<PhysicsModelProto> wire,
        String rawDiagnostic, String wireDiagnostic) {

        Mutation(String description, Consumer<JsonObject> raw, UnaryOperator<PhysicsModelProto> wire,
            String diagnostic) {
            this(description, raw, wire, diagnostic, diagnostic);
        }

        @Override
        public String toString() {
            return description;
        }
    }
}
