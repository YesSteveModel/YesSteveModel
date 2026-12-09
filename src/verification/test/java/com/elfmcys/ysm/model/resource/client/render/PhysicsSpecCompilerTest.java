package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.format.schema.model.physics.PhysicsBindPose;
import com.elfmcys.ysm.format.schema.model.physics.PhysicsDefinitionValidator;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoBone;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.GeoModelProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsModelProto;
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
        var spec = PhysicsSpecCompiler.compileSpec(model, pose, bakedOrder);
        assertEquals(1, spec.dynamicBoneCount());
        assertEquals(2, spec.bones().size());
        assertEquals(3, spec.bodies().size());
        assertEquals(2, spec.joints().size());
        assertEquals(1, spec.distanceJoints().size());
        var golden = resource("bin");
        assertArrayEquals(golden, spec.toByteArray());
    }
}
