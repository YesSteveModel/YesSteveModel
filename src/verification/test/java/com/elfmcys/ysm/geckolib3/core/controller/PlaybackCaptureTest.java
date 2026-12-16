package com.elfmcys.ysm.geckolib3.core.controller;

import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.ExpressionArtifactStore;
import com.elfmcys.ysm.expression.aot.ExpressionEngineMetrics;
import com.elfmcys.ysm.expression.aot.RenderTargetExpressionModuleFactory;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.HostAvailability;
import com.elfmcys.ysm.expression.host.InvocationInputs;
import com.elfmcys.ysm.expression.host.TestComponentHolders;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.geckolib3.core.controller.AnimationPlaybackTest.Owner;
import com.elfmcys.ysm.geckolib3.core.controller.PlaybackCapture.Sample;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.geckolib3.core.snapshot.BoneTopLevelSnapshot;
import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoBone;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoBone;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.elfmcys.ysm.geckolib3.model.provider.data.EntityModelData;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.render.AnimationInputStore;
import com.elfmcys.ysm.model.resource.client.render.AnimationProtoMapper;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.*;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;
import dev.semaweave.RoamingRole;
import dev.semaweave.compilation.CompilerOptions;
import it.unimi.dsi.fastutil.objects.Object2ReferenceMaps;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import net.minecraft.world.entity.Entity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static com.elfmcys.ysm.geckolib3.core.AnimationState.*;
import static com.elfmcys.ysm.geckolib3.core.controller.AnimationPlaybackTest.program;
import static org.junit.jupiter.api.Assertions.*;

class PlaybackCaptureTest {
    private static final EntityExpressionRuntime.InvocationInputs INPUTS =
        new EntityExpressionRuntime.InvocationInputs(new InvocationInputs<Entity>() {});

    @Test
    void oneAdvanceKeepsLayerOrderAndUsesEachWeightExactlyOnce(@TempDir Path root) throws Exception {
        var host = ExpressionHost.create(HostAvailability.none());
        var model = model();
        var definitions = model.animationControllers().get("main");
        try (var cache = new AtomicSharedCache(root)) {
            var factory = new RenderTargetExpressionModuleFactory(new ExpressionArtifactStore(root, cache),
                new AnimationInputStore(root, cache), host, new ExpressionEngineMetrics());
            try (var store = factory.createStore(() -> false, new Hash256(new byte[Hash256.SIZE]), "player",
                ExpressionSet.MAIN, host.expressionBinding(), model, StringDataProto.newBuilder().build(),
                SettingsProto.newBuilder().build(), new byte[0], ModelResourcePurpose.FULL, CompilerOptions.DEFAULT);
                var owner = new Owner(null);
                var runtime = new EntityExpressionRuntime()) {
                try (var preparation = store.prepare()) {
                    var file = AnimationProtoMapper.controllerFile(definitions, "main", preparation.programBinder());
                    preparation.initialize(preparation.animations(List.of("main")), null, Map.of("main", file),
                        Map.of(), Map.of());
                }
                owner.source = store.view();
                runtime.replace(store, TestComponentHolders.linkageScope(owner), RoamingRole.PRODUCER);
                var controller = new BedrockAnimationController<>(owner, "root", 0);
                var bone = new GeoBone(
                    BoneProto.newBuilder().setName("root").addRotate(0, 0, 0).addPivot(0, 0, 0).build(), null);
                var bones = List.of(new BoneTopLevelSnapshot(
                    new AnimatedGeoBone(bone, new float[AnimatedGeoModel.BONE_ATTRIBUTE_COUNT], 0)));
                controller.updateModel(bones, Object2ReferenceMaps.emptyMap(), owner.source.controllers()::get);
                try {
                    verify(runtime, owner, controller);
                } finally {
                    controller.clear();
                }
            }
        }
    }

    private static void verify(EntityExpressionRuntime runtime, Owner owner,
        BedrockAnimationController<Owner> controller) {
        var event = new AnimationEvent<>(owner, 0, 0, 0, RenderContext.levelImmutable(), new EntityModelData(), null);
        var first = advance(runtime, controller, event, 0, true);
        advance(runtime, controller, event, 1, false);
        var next = advance(runtime, controller, event, 7, true);
        assertEquals(List.of(new Sample("root", "child", 0, "clip", BEGINNING_TRANSITION, 0f, 0f, 1f),
            new Sample("root", "child", 1, "clip", BEGINNING_TRANSITION, 0f, 0f, 2f),
            new Sample("root", "child", 2, "once", BEGINNING_TRANSITION, 0f, 0f, 1f)), first.samples());
        assertEquals(List.of(new Sample("root", "child", 0, "clip", RUNNING, 0.05f, null, 5f),
            new Sample("root", "child", 1, "clip", RUNNING, 0.05f, null, 6f),
            new Sample("root", "child", 2, "once", RUNNING, 0.25f, null, 1f)), next.samples());
        assertEquals(new Sample("root", "child", 2, "once", ENDING_TRANSITION, null, 0f, 1f),
            advance(runtime, controller, event, 8, true).samples().get(2));
        assertEquals(new Sample("root", "child", 2, "once", ENDING_TRANSITION, null, 0.05f, 1f),
            advance(runtime, controller, event, 9, true).samples().get(2));
        assertEquals(2, advance(runtime, controller, event, 11, true).samples().size());
    }

    private static PlaybackCapture advance(EntityExpressionRuntime runtime, BedrockAnimationController<Owner> controller,
        AnimationEvent<Owner> event, float tick, boolean recording) {
        event.renderTicks = tick;
        return runtime.update(INPUTS, evaluation -> {
            assertNull(evaluation.playback());
            if (recording)
                evaluation.capturePlayback(new PlaybackCapture());
            controller.process(event, evaluation, false);
            return evaluation.playback();
        });
    }

    private static ModelDataProto model() throws Exception {
        var weight = program("v.count=(v.count??0)+1;return v.count;", MolangFrontend.SourceMode.EXPRESSION);
        var point = BoneKeyFrameProto.newBuilder().setStartTick(0)
            .addPre(ExpressionValueProto.newBuilder().setNum(1).build()).build();
        var track = BoneAnimationProto.newBuilder().setBoneName("root").addPosition(point).build();
        var animations = AnimationFileProto.newBuilder()
            .addAnimations(AnimationProto.newBuilder().setName("clip").setLoop(LoopType.LOOP).setLength(4)
                .setBlendWeight(ExpressionValueProto.newBuilder().setProgram(weight).build())
                .addBoneAnimations(track).build())
            .addAnimations(AnimationProto.newBuilder().setName("once").setLoop(LoopType.PLAY_ONCE).setLength(6)
                .addBoneAnimations(track).build()).build();
        var state = StateProto.newBuilder().setName("playing")
            .setBlendTransition(BlendTransitionProto.newBuilder().setLinearLength(0.1f).build());
        for (String clip : List.of("clip", "clip", "once"))
            state.addAnimations(AnimationReferenceProto.newBuilder().setName(clip)
                .setCondition(program("return 1;", MolangFrontend.SourceMode.EXPRESSION)).build());
        var controllers = AnimationControllerFileProto.newBuilder()
            .addControllers(AnimationControllerProto.newBuilder().setName("root").setDefaultState("ysm-entry-child")
                .addStates(StateProto.newBuilder().setName("ysm-entry-child").build()).build())
            .addControllers(AnimationControllerProto.newBuilder().setName("root.child").setDefaultState("playing")
                .addStates(state.build()).build()).build();
        return ModelDataProto.newBuilder().putAnimationFiles("main", animations)
            .putAnimationControllers("main", controllers).build();
    }
}
