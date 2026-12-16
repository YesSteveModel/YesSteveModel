package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
import com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

import static com.elfmcys.ysm.proto.mixel.asset.model.data.PhysicsQuantity.*;

/** A real prepared M2 with an upper endpoint before its lower endpoint, including stateful dynamic sources. */
public final class PhysicsInstallationFixture {
    private PhysicsInstallationFixture() {}

    @FunctionalInterface
    public interface Test {
        void run(ModelRenderTarget target, ModelRenderTarget blue) throws Exception;
    }

    public static void run(Path root, Test test) throws Exception {
        RenderTargetPreparationFixture.initializeHost();
        var file = PhysicsProgramBindingTest.compile(root, """
            {"rigid_bodies":[{"mode":"MODE_0_BONE","bone":"P","shape":{"type":"none"}},
              {"mode":"MODE_1_PHYSICS","bone":"H","shape":{"type":"sphere",
                "radius":"r.trace=r.trace*10+3;return 0.02+0.01*r.phase+r.offset;"},
               "mass":"r.trace=r.trace*10+4;return r.mass;",
               "gravity_scale":"r.trace=r.trace*10+6;return r.phase;"}],
             "joints":[{"body_a":0,"body_b":1,"spring":{"type":"FREQUENCY"},
               "rotation_limit":{"type":"SWING_TWIST",
                 "twist_min":"r.trace=r.trace*10+2;return r.lower;",
                 "twist_max":"r.trace=r.trace*10+1;return 10;"}}],
             "distance_joints":[{"body_a":0,"body_b":1,
               "spring":{"type":"FREQUENCY","frequency_hz":"r.trace=r.trace*10+5;return r.drive;"}}]}
            """, """
            {"name":"P"},{"name":"H","parent":"P","pivot":[0,4,0]},{"name":"Leaf","parent":"H","pivot":[1,8,0]}
            """);
        try (var fixture = new RenderTargetPreparationFixture(root)) {
            PhysicsTargetIntegrationTest.publishDefaults(fixture);
            var raw = PhysicsProgramBindingTest.copy(fixture, file);
            var model = raw.view().getPlayer().readDefinition(() -> false, raw.chunks());
            List<PhysicsQuantity> order = List.of(TWIST_MAX, TWIST_MIN, RADIUS, MASS, FREQUENCY_HZ, GRAVITY_SCALE);
            var sources = new ObjectArrayList<>(model.physics().get("main").sources());
            sources.sort(Comparator.comparingInt(source -> order.indexOf(source.quantity())));
            var functions = StringDataProto.newBuilder()
                .addUserFunctions(PhysicsProgramBindingTest.function("@player_init", "r.phase=1;"),
                    PhysicsProgramBindingTest.function("@player_update", "r.phase=args[0]?2:r.phase;"),
                    PhysicsProgramBindingTest.function("@sync", "r.phase=3;"))
                .build();
            var content = fixture.write("ordered",
                model.toBuilder().putPhysics("main", model.physics().get("main").withSources(sources)).build(),
                List.of("drive", "lower", "mass", "offset", "phase", "trace"), functions);
            try (var first = fixture.acquireUnbound(content, "main");
                var second = fixture.acquireUnbound(content, "blue")) {
                test.run(fixture.ready(first), fixture.ready(second));
            }
        }
    }
}
