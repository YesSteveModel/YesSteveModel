package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.format.schema.model.physics.PhysicsBindPose;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsDefinitionValidator;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoBone;
import com.elfmcys.ysm.proto.baked.physics.CompiledInitialField;
import com.elfmcys.ysm.proto.baked.physics.CompiledInitialSlotProto;
import com.elfmcys.ysm.proto.baked.physics.CompiledPhysicsSpecProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsSphereProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsTargetPose;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsVec3Proto;
import com.elfmcys.ysm.testutil.ProtobufJavaOracle;
import com.google.protobuf.TextFormat;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PhysicsSpecCompilerTest {
    static GeoModelProto geometry() {
        var root = BoneProto.newBuilder().setName("root").addPivot(16, 0, 0).addRotate(0, 0, 0).build();
        var child =
            BoneProto.newBuilder().setName("child").setParent("root").addPivot(16, 16, 0).addRotate(0, 0, 0).build();
        return RenderTargetPreparationFixture.geometry(child, root);
    }

    static PhysicsModelProto definition() throws IOException {
        var builder = ProtobufJavaOracle.parse("mixel.asset.model.data.PhysicsModel", new byte[0]).toBuilder();
        TextFormat.merge(new String(resource("textproto"), StandardCharsets.UTF_8), builder);
        return PhysicsModelProto.parseFrom(builder.build().toByteArray());
    }

    private static byte[] resource(String extension) throws IOException {
        try (var file = Objects.requireNonNull(
            PhysicsSpecCompilerTest.class.getResourceAsStream("/format/physics-spec-v1." + extension))) {
            return file.readAllBytes();
        }
    }

    @Test
    void compilesAdmittedDefinitionToProtobufSpec() throws Exception {
        var geometry = geometry();
        var pose = PhysicsBindPose.from(geometry);
        var model = PhysicsDefinitionValidator.validate(definition(), pose).definition();
        var bakedOrder =
            List.of(new GeoBone(geometry.bones().get(1), null), new GeoBone(geometry.bones().get(0), null));
        var spec = PhysicsSpecCompiler.compileSpec(model, pose, bakedOrder, PhysicsParameterPlan.Binding.EMPTY);
        assertEquals(1, spec.dynamicBoneCount());
        assertEquals(2, spec.bones().size());
        assertEquals(3, spec.bodies().size());
        assertEquals(2, spec.joints().size());
        assertEquals(1, spec.distanceJoints().size());
        var golden = resource("bin");
        assertArrayEquals(golden, spec.toByteArray());
    }

    private static CompiledInitialSlotProto slot(CompiledInitialField field, int index, int axis) {
        return CompiledInitialSlotProto.newBuilder().setField(field).setIndex(index).setAxis(axis).build();
    }

    // Hand-specified destinations isolate the private ABI from program binding. Input order is deliberately mixed.
    static CompiledPhysicsSpecProto template() throws Exception {
        var source = definition();
        var root = source.rigidBodies().get(0);
        var moving = root.toBuilder().setSphere(PhysicsSphereProto.newBuilder().build())
            .setLocalPosition(root.localPosition().toBuilder().clearY().build()).build();
        var child = source.rigidBodies().get(1).toBuilder().setAdditionalInertia(0.05f).clearMass().build();
        var joint = source.joints().get(0);
        var zero = PhysicsVec3Proto.newBuilder().setX(0).setY(0).setZ(0).build();
        var limit = joint.swingTwist().toBuilder().clearSwingZMin().clearTwistMax().build();
        var driven = joint.toBuilder().setSwingTwist(limit).setLimitPose(PhysicsTargetPose.ANIMATION)
            .setTranslationLimitMin(zero).setTranslationLimitMax(zero).build();
        var model = source.toBuilder().clearRigidBodies().addRigidBodies(moving, child, source.rigidBodies().get(2))
            .clearJoints().addJoints(driven, source.joints().get(1)).build();
        var slots = List.of(slot(CompiledInitialField.ROTATION_LIMIT, 0, 4), slot(CompiledInitialField.MASS, 1, 0),
            slot(CompiledInitialField.LOCAL_POSITION, 0, 1), slot(CompiledInitialField.SHAPE_PARAMETER, 0, 0),
            slot(CompiledInitialField.ROTATION_LIMIT, 0, 1));
        var geometry = geometry();
        var baked = List.of(new GeoBone(geometry.bones().get(1), null), new GeoBone(geometry.bones().get(0), null));
        return PhysicsSpecCompiler.compileSpec(model, PhysicsBindPose.from(geometry), baked,
            new PhysicsParameterPlan.Binding(null, null, slots, List.of()));
    }

    @Test
    void mixedOffsetUsesPivotUntilAllComponentsAreKnown() throws Exception {
        var spec = template();
        var joint = spec.joints().get(0);
        assertEquals(-1, joint.localAnchorA().x());
        assertEquals(-2, joint.localAnchorA().y());
        assertEquals(0.5f, joint.localAnchorA().z());
        assertEquals(1, spec.bodies().get(0).localPos().x());
        assertEquals(1, joint.limitPose());
        try (var golden = PhysicsSpecCompilerTest.class.getResourceAsStream("/format/physics-initial.bin")) {
            assertArrayEquals(Objects.requireNonNull(golden).readAllBytes(), spec.toByteArray());
        }
    }
}
