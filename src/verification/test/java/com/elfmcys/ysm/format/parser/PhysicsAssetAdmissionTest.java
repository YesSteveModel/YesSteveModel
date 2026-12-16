package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.buffer.ArrayBuffer;
import com.elfmcys.ysm.expression.EncodedProgramMapper;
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
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsBoxProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsCapsuleProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsFrequencySpringProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsJointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsMode;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsRigidBodyProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSourceProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSphereProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSwingTwistLimitProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto;
import com.elfmcys.ysm.proto.mixel.manifest.ManifestProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.CommonProto;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetKind;
import com.elfmcys.ysm.proto.mixel.manifest.asset.RenderTargetProto;
import com.elfmcys.ysm.testutil.ProtobufJavaOracle;
import com.elfmcys.ysm.util.ProtoUtil;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.protobuf.DynamicMessage;

import dev.semaweave.program.PortableProgramCodecs;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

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

import static com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsObject.*;
import static com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity.*;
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
            assertTrue(definition.physics().containsKey("main"));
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

        var physics = mutation.wire().apply(valid.definition().physics().get("main"));
        reject(temp, physics, mutation.wireDiagnostic());
    }

    @Test
    void rejectsExtraPhysicsAlongsideMain(@TempDir Path temp) throws IOException {
        var model = valid.definition();
        reject(temp, model.toBuilder().putPhysics("fp_arm", model.physics().get("main")).build(), "main key");
    }

    private static void reject(Path temp, PhysicsModelProto physics, String diagnostic) throws IOException {
        reject(temp, valid.definition().toBuilder().putPhysics("main", physics).build(), diagnostic);
    }

    private static void reject(Path temp, ModelDataProto model, String diagnostic) throws IOException {
        var payload = ProtoUtil.serializeToArray(model);
        var file = writeContainer(Files.createTempDirectory(temp, "case").resolve("invalid.mxc"), payload, null);
        var source = open(file);
        try {
            var failure = assertThrows(AssetLoadException.class,
                () -> source.modelFile().getPlayer().readDefinition(() -> false, source.chunks()));
            assertContentFailure(failure, diagnostic);
            assertFailedExportPreservesPriorFile(source, temp, diagnostic);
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
        var entry = ((DynamicMessage)model.getRepeatedField(physicsField, 0)).toBuilder();
        var value = ProtobufJavaOracle.field(entry.getDescriptorForType(), "value");
        var physics = ((DynamicMessage)entry.getField(value)).toBuilder();
        var bodies = ProtobufJavaOracle.field(physics.getDescriptorForType(), "rigid_bodies");
        for (int index = 1; index <= 2; index++) {
            var body = ((DynamicMessage)physics.getRepeatedField(bodies, index)).toBuilder();
            var flag = ProtobufJavaOracle.field(body.getDescriptorForType(), "disable_when_hidden");
            assertEquals(21, flag.getNumber());
            physics.setRepeatedField(bodies, index, body.setField(flag, index == 2).build());
        }
        var payload = model.setRepeatedField(physicsField, 0, entry.setField(value, physics.build()).build()).build()
            .toByteArray();
        var source = open(writeContainer(temp.resolve("visibility.mxc"), payload, null));
        try {
            var definition = source.modelFile().getPlayer().readDefinition(() -> false, source.chunks());
            assertEquals(List.of(Optional.empty(), Optional.of(false), Optional.of(true)), definition.physics()
                .get("main").rigidBodies().stream().map(PhysicsRigidBodyProto::disableWhenHidden).toList());
        } finally {
            source.representation().close();
        }
    }

    @Test
    void rejectsWireMissingDefaultedScalarCollisionGroup(@TempDir Path temp) throws IOException {
        var physics = withBody(valid.definition().physics().get("main"), 0,
            body -> body.toBuilder().clearCollisionGroup().build());
        reject(temp, physics, "collision_group");
    }

    @ParameterizedTest
    @EnumSource(value = RenderTargetKind.class, names = {"PROJECTILE", "VEHICLE"})
    void invalidNonPlayerPhysicsPreventsExportOfAValidPlayer(RenderTargetKind kind, @TempDir Path temp)
        throws IOException {
        var file = writeContainer(temp.resolve("mixed.mxc"), ProtoUtil.serializeToArray(valid.definition()), kind);
        var source = open(file);
        try {
            var player = source.modelFile().getPlayer().readDefinition(() -> false, source.chunks());
            assertEquals(valid.definition().physics().get("main"), player.physics().get("main"));
            var targetId = nonPlayerTargetId(kind);
            var target = source.modelFile().requireRenderTarget(targetId);
            var failure =
                assertThrows(AssetLoadException.class, () -> target.readDefinition(() -> false, source.chunks()));
            assertContentFailure(failure, "Physics is only allowed on the player target: " + targetId);
            assertFailedExportPreservesPriorFile(source, temp, targetId);
        } finally {
            source.representation().close();
        }
    }

    private static PhysicsSourceProto program(PhysicsQuantity quantity, PhysicsTargetProto... targets) {
        return PhysicsSourceProto.newBuilder().setQuantity(quantity).addTargets(targets)
            .setProgram(EncodedProgramMapper.toProto(PortableProgramCodecs.v1().canonicalZero())).build();
    }

    @Test
    void independentModelUsesTableOrderAndExplicitZeroBase(@TempDir Path temp) throws IOException {
        var active = PhysicsTargetProto.newBuilder().setKind(JOINT).setIndex(0).setField(ACTIVE).build();
        var immobile = PhysicsTargetProto.newBuilder().setKind(BODY).setIndex(1).setField(IMMOBILE).setBase(0).build();
        var physics = valid.definition().physics().get("main").toBuilder()
            .addSources(program(ACTIVE, active), program(IMMOBILE, immobile), program(ACTIVE, active.withKind(BODY)))
            .build();
        roundTrip(temp, physics);
    }

    private static void roundTrip(Path temp, PhysicsModelProto physics) throws IOException {
        var payload = ProtoUtil.serializeToArray(valid.definition().toBuilder().putPhysics("main", physics).build());
        var source = open(writeContainer(temp.resolve("direct.mxc"), payload, null));
        try {
            var admitted =
                source.modelFile().getPlayer().readDefinition(() -> false, source.chunks()).physics().get("main");
            assertEquals(physics, admitted);
            var path = ModelExporter.export(source, TestPreviews.blank(), temp.resolve("reopened.mxc"), null);
            var copy = open(path);
            try {
                assertEquals(physics,
                    copy.modelFile().getPlayer().readDefinition(() -> false, copy.chunks()).physics().get("main"));
            } finally {
                copy.representation().close();
            }
        } finally {
            source.representation().close();
        }
    }

    @Test
    void invalidDynamicTargetsRejectReadAndPreserveExport(@TempDir Path temp) throws IOException {
        var body = PhysicsTargetProto.newBuilder().setKind(BODY).setIndex(1).setField(IMMOBILE).build();
        var joint = PhysicsTargetProto.newBuilder().setKind(JOINT).setIndex(0).setField(ANGULAR_FREQUENCY_HZ).setAxis(0)
            .build();
        var physics = valid.definition().physics().get("main");
        var invalid = List.of(program(IMMOBILE), program(IMMOBILE, body, body), program(IMMOBILE, body.withAxis(0)),
            program(IMMOBILE, body.withIndex(3)), program(IMMOBILE, body.withBase(-0.1f)),
            program(IMMOBILE, body.withBase(Float.NaN)), program(IMMOBILE, body, body.withIndex(2).withBase(0)),
            program(IMMOBILE, body.toBuilder().clearIndex().build()), program(IMMOBILE, body.withIndex(0)),
            program(IMMOBILE, body.withKind(DISTANCE)), program(GRAVITY_SCALE, body),
            program(FRICTION, body.withField(FRICTION)), program(ACTIVE, body.withField(ACTIVE).withBase(1)),
            program(CHAIN_PULL, joint), program(CHAIN_PULL, joint.withAxis(3)),
            program(CONE_HALF_ANGLE, joint.withField(ANGULAR_FREQUENCY_HZ)), program(LINK_SPRING, joint),
            program(GRAVITY, body.withField(GRAVITY).withKind(MODEL).withAxis(0)),
            program(IMMOBILE, body).withQuantityValue(999));
        for (var bad : invalid)
            reject(temp, physics.toBuilder().addSources(bad).build(), "Invalid physics definition");
    }

    @Test
    void multiplierRequiresBoundDynamicRoundBodiesAndEveryBaseEvenWithZeroInertia(@TempDir Path temp)
        throws IOException {
        var sphere = PhysicsSphereProto.newBuilder().build();
        var capsule = PhysicsCapsuleProto.newBuilder().setHalfHeight(0).build();
        var first = PhysicsTargetProto.newBuilder().setKind(BODY).setIndex(1).setField(RADIUS).build();
        var second = first.withIndex(2);
        var pair = withBody(valid.definition().physics().get("main"), 1, b -> b.withSphere(sphere));
        pair = withBody(pair, 2, b -> b.withCapsule(capsule).withBone("tip"));
        var multiplier = program(CHAIN_RADIUS, second.withBase(0.02f), first.withBase(0.04f));
        var model = pair.toBuilder().addSources(multiplier).build();
        var explicit = withBody(model, 1, b -> b.withAdditionalInertia(0));
        roundTrip(temp, withBody(explicit, 2, b -> b.withAdditionalInertia(0.002f)));
        var mode0 = withBody(model, 2, b -> b.withMode(PhysicsMode.MODE_0_BONE).withBone("root"));
        var unbound = withBody(model, 2, b -> b.toBuilder().clearBone().build());
        for (var bad : List.of(mode0, unbound))
            reject(temp, bad, "chain radius multiplier");
        for (var bad : List.of(program(CHAIN_RADIUS, first, second), program(CHAIN_RADIUS, first.withBase(1), second),
            program(CHAIN_RADIUS, first.withBase(0), second.withBase(1)),
            program(CHAIN_RADIUS, first.withBase(Float.POSITIVE_INFINITY), second.withBase(1)),
            program(RADIUS, first.withBase(1), second.withBase(1)), program(RADIUS, first, second.withAxis(1)),
            program(RADIUS, first, second.withIndex(3)), program(RADIUS, first, second.withKind(JOINT)),
            program(RADIUS, first, second.withField(MASS))))
            reject(temp, pair.toBuilder().addSources(bad).build(), "Invalid physics definition");
        reject(temp, model.toBuilder().addSources(program(RADIUS, second)).build(), "duplicate physics target");
        reject(temp, withBody(model, 1, b -> b.withSphere(sphere.withRadius(1))), "both constant and program");
        reject(temp, pair, "sphere.radius");
        var direct = mode0.toBuilder().clearSources().addSources(program(RADIUS, first, second)).build();
        roundTrip(Files.createDirectory(temp.resolve("direct")), direct);
        reject(temp, withBody(direct, 2, b -> b.withAdditionalInertia(0)), "additional_inertia");
    }

    @Test
    void inertiaRequiresAnEligibleBodyEvenWhenExplicitlyZero(@TempDir Path temp) throws IOException {
        var physics = valid.definition().physics().get("main");
        var extents = PhysicsVec3Proto.newBuilder().setX(1).setY(2).setZ(3).build();
        var box = PhysicsBoxProto.newBuilder().setHalfExtents(extents).build();
        for (var value : List.of(-1f, Float.NaN, Float.POSITIVE_INFINITY))
            reject(temp, withBody(physics, 1, b -> b.withAdditionalInertia(value)), "additional_inertia");
        reject(temp, withBody(physics, 0, b -> b.withAdditionalInertia(0)), "additional_inertia");
        reject(temp, withBody(physics, 1, b -> b.withBox(box).withAdditionalInertia(0)), "additional_inertia");
        reject(temp, withBody(physics, 2, b -> b.withAdditionalInertia(0)), "additional_inertia");
    }

    @Test
    void mixedBodyComponentsRequireExactlyOneApplicableSource(@TempDir Path temp) throws IOException {
        var box = PhysicsBoxProto.newBuilder().setHalfExtents(PhysicsVec3Proto.newBuilder().setY(1).build()).build();
        var position = PhysicsVec3Proto.newBuilder().setX(-1).setZ(0).build();
        var physics =
            withBody(valid.definition().physics().get("main"), 0, b -> b.withBox(box).withLocalPosition(position));
        physics = withBody(physics, 1, b -> b.toBuilder().clearMass()
            .setCapsule(PhysicsCapsuleProto.newBuilder().setRadius(0.2f).build()).build());
        var extent = PhysicsTargetProto.newBuilder().setKind(BODY).setIndex(0).setField(HALF_EXTENTS).build();
        var offset = extent.withField(LOCAL_POSITION).withAxis(1);
        var height = extent.withField(HALF_HEIGHT).withIndex(1);
        var mass = height.withField(MASS);
        var populated = physics.toBuilder().addSources(program(HALF_EXTENTS, extent.withAxis(0), extent.withAxis(2)),
            program(LOCAL_POSITION, offset), program(HALF_HEIGHT, height), program(MASS, mass)).build();
        roundTrip(temp, populated);
        for (var target : List.of(extent, extent.withAxis(1), extent.withAxis(3), offset.withIndex(1),
            height.withIndex(2), mass.withIndex(0)))
            reject(temp, populated.toBuilder().addSources(program(target.field(), target)).build(),
                "Invalid physics definition");
        reject(temp, withBody(populated, 0, b -> b.withBox(box.withHalfExtents(box.halfExtents().withY(0)))),
            "box.half_extents");
        reject(temp, withBody(populated, 1, b -> b.withMass(1)), "both constant and program");
    }

    @Test
    void independentAngleWindowsKeepStaticChecksAndRequireAnEffectiveAnimationDrive(@TempDir Path temp)
        throws IOException {
        var limit = PhysicsSwingTwistLimitProto.newBuilder().setSwingYMax(1).setSwingZMin(-2).build();
        var target = PhysicsTargetProto.newBuilder().setKind(JOINT).setIndex(0).setField(TARGET_POSE).build();
        var mixed = withJoint(valid.definition().physics().get("main"), j -> j.withSwingTwist(limit)).toBuilder()
            .addSources(program(TWIST_MAX, target.withField(TWIST_MAX)), program(ACTIVE, target.withField(ACTIVE)),
                program(TWIST_MIN, target.withField(TWIST_MIN)), program(SWING_Y_MIN, target.withField(SWING_Y_MIN)),
                program(SWING_Z_MAX, target.withField(SWING_Z_MAX)))
            .build();
        var follow =
            withJoint(mixed, j -> j.toBuilder().clearTargetPose().setLimitPose(PhysicsTargetPose.ANIMATION).build());
        var animated = follow.toBuilder().addSources(program(TARGET_POSE, target)).build();
        roundTrip(temp, animated);
        reject(temp, follow, "target_pose");
        reject(temp, withJoint(follow, j -> j.withTargetPose(PhysicsTargetPose.REST_POSE)), "target_pose");
        reject(temp, withJoint(animated, j -> j.withLimitPoseValue(42)), "limit_pose");
        reject(temp, withJoint(animated, j -> j.withTranslationLimitMax(j.translationLimitMax().withY(1))),
            "limit_pose");
        reject(temp, withJoint(animated, j -> j.withSwingTwist(limit.withSwingYMax(-4))), "swing_y_max");
        reject(temp, withJoint(animated, j -> j.withSwingTwist(limit.withSwingZMin(4))), "swing_z_min");
        var cone = valid.definition().physics().get("main");
        reject(temp, withJoint(cone, j -> j.withCone(j.cone().withTwistMin(1).withTwistMax(0))), "twist");
        reject(temp, cone.toBuilder().addSources(program(SWING_Y_MAX, target.withField(SWING_Y_MAX))).build(),
            "invalid physics target");
    }

    @Test
    void dampingBasesAndPullCeilingBelongToTheirOwnQuantities(@TempDir Path temp) throws IOException {
        var physics = valid.definition().physics().get("main");
        for (int i = 1; i <= 2; i++)
            physics = withBody(physics, i, b -> b.toBuilder().clearLinearDamping().clearAngularDamping().build());
        var zero = PhysicsVec3Proto.newBuilder().setX(0).setY(0).setZ(0).build();
        var frequency = PhysicsFrequencySpringProto.newBuilder().setLinearFrequencyHz(zero)
            .setAngularFrequencyHz(zero.toBuilder().clearX().build()).setLinearDampingRatio(zero)
            .setAngularDampingRatio(zero).build();
        var first =
            PhysicsTargetProto.newBuilder().setKind(BODY).setIndex(1).setField(LINEAR_DAMPING).setBase(0).build();
        var second = first.withIndex(2).withBase(0.6f);
        var linear = program(LINEAR_DAMPING, first, second);
        var angular = program(ANGULAR_DAMPING, first.withField(ANGULAR_DAMPING), second.withField(ANGULAR_DAMPING));
        var axis = PhysicsTargetProto.newBuilder().setKind(JOINT).setIndex(0).setField(ANGULAR_FREQUENCY_HZ).setAxis(0)
            .setBase(0.25f).build();
        var pull = program(CHAIN_PULL, axis);
        var model = withJoint(physics, j -> j.withFrequency(frequency));
        roundTrip(temp, model.toBuilder().addSources(linear, angular, pull.withMaxPullFrequencyHz(15)).build());
        for (var value : List.of(0f, 15.1f, Float.NaN, Float.POSITIVE_INFINITY))
            reject(temp, model.toBuilder().addSources(linear, angular, pull.withMaxPullFrequencyHz(value)).build(),
                "max_pull_frequency_hz");
        reject(temp, model.toBuilder().addSources(linear.withMaxPullFrequencyHz(5), angular, pull).build(),
            "max_pull_frequency_hz");
        for (var bad : List.of(second.withBase(1), second.withBase(-1), second.toBuilder().clearBase().build()))
            reject(temp, model.toBuilder().addSources(program(LINEAR_DAMPING, first, bad), angular, pull).build(),
                "Invalid physics definition");
    }

    private static Stream<Mutation> rejections() {
        return Stream.of(
            new Mutation("bone only exists in arm geometry", raw -> body(raw, 1).addProperty("bone", "arm_only"),
                wire -> withBody(wire, 1, body -> body.withBone("arm_only")), "unknown bone"),
            new Mutation("duplicate dynamic writeback", raw -> body(raw, 2).addProperty("bone", "leaf"),
                wire -> withBody(wire, 2, body -> body.withBone("leaf")), "multiple dynamic"),
            new Mutation("kinematic body with a dynamic ancestor", raw -> body(raw, 0).addProperty("bone", "tip"),
                wire -> withBody(wire, 0, body -> body.withBone("tip")), "Mode 0 bone"),
            new Mutation("immobile reference with a dynamic ancestor",
                raw -> body(raw, 2).addProperty("immobile_ref_bone", "tip"),
                wire -> withBody(wire, 2, body -> body.withImmobileRefBone("tip")), "immobile_ref_bone"),
            new Mutation("ANIMATION joint with an unbound body", raw -> {
                joint(raw).addProperty("body_b", 2);
                joint(raw).addProperty("target_pose", "ANIMATION");
            }, wire -> withJoint(wire, joint -> joint.withBodyB(2).withTargetPose(PhysicsTargetPose.ANIMATION)),
                "ANIMATION"),
            new Mutation("dynamic target with an unbound endpoint", raw -> {
                joint(raw).addProperty("body_b", 2);
                joint(raw).add("target_pose", JsonParser.parseString("{\"animation_if\":\"0\"}"));
            }, wire -> withJoint(wire, joint -> joint.withBodyB(2)).toBuilder()
                .addSources(program(TARGET_POSE,
                    PhysicsTargetProto.newBuilder().setKind(JOINT).setIndex(0).setField(TARGET_POSE).build()))
                .build(), "ANIMATION"),
            new Mutation("dynamic gravity does not excuse static overshoot",
                raw -> raw.add("gravity", JsonParser.parseString("[80,80,\"0\"]")),
                wire -> wire.toBuilder()
                    .setGravity(com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto.newBuilder().setX(80)
                        .setY(80).build())
                    .addSources(program(GRAVITY,
                        PhysicsTargetProto.newBuilder().setKind(MODEL).setField(GRAVITY).setAxis(2).build()))
                    .build(),
                "gravity magnitude"),
            new Mutation("nonfinite scalar", raw -> body(raw, 1).add("gravity_scale", JsonParser.parseString("1e400")),
                wire -> withBody(wire, 1, body -> body.withGravityScale(Float.NaN)), "gravity_scale"),
            new Mutation("cone limit greater than pi",
                raw -> joint(raw).getAsJsonObject("rotation_limit").addProperty("cone_half_angle", 181),
                wire -> withJoint(wire,
                    joint -> joint.withCone(joint.cone().withConeHalfAngle((float)Math.PI + 0.01f))),
                "cone_half_angle"),
            new Mutation("missing required zero-valued scalar", raw -> joint(raw).remove("body_a"),
                wire -> withJoint(wire, joint -> joint.toBuilder().clearBodyA().build()), "body_a"),
            new Mutation("out-of-range non_collision_set", raw -> body(raw, 1).addProperty("non_collision_set", 65536),
                wire -> withBody(wire, 1, body -> body.withNonCollisionSet(65536)), "non_collision_set"),
            new Mutation("missing required vector component",
                raw -> body(raw, 0).getAsJsonArray("local_position").remove(2),
                wire -> withBody(wire, 0,
                    body -> body.withLocalPosition(body.localPosition().toBuilder().clearZ().build())),
                "local_position", "local_position.z"),
            new Mutation("unknown mode", raw -> body(raw, 0).addProperty("mode", "UNKNOWN_MODE"),
                wire -> withBody(wire, 0, body -> body.withModeValue(99)), "mode"),
            new Mutation("513 bodies", raw -> {
                var bodies = raw.getAsJsonArray("rigid_bodies");
                for (int index = 0; index < 510; index++)
                    bodies.add(body(raw, 2));
            }, wire -> wire.toBuilder().addAllRigidBodies(Collections.nCopies(510, wire.rigidBodies().get(2))).build(),
                "rigid body count"),
            new Mutation("1025 joints", raw -> {
                var joints = raw.getAsJsonArray("joints");
                for (int index = 0; index < 1024; index++)
                    joints.add(joint(raw));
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
                    .putPhysics("main", definition.physics().get("main")).build();
                var match = additionalTarget == RenderTargetKind.PROJECTILE ? "minecraft:arrow" : "minecraft:boat";
                manifest.addRenderTargets(
                    player.toBuilder().setKind(additionalTarget).setTargetId(nonPlayerTargetId(additionalTarget))
                        .addMatch(match).setBlobId(writer.addProtoBlob(nonPlayer, 0)).build());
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
        byte[] exportedBytes) {
    }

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
