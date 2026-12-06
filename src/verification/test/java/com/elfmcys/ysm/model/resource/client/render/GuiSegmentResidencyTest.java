package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.client.gui.CustomGuiPlayerEntity;
import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.ExpressionEngineMetrics;
import com.elfmcys.ysm.expression.aot.RenderTargetExpressionModuleFactory;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.host.InvocationInputs;
import com.elfmcys.ysm.expression.host.TestComponentHolders;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.geckolib3.core.keyframe.BoneAnimation;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.BoneKeyFrame;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneAnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.util.ProtoUtil;
import dev.semaweave.RoamingRole;
import dev.semaweave.compilation.CompilerOptions;
import net.minecraft.world.entity.Entity;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static com.elfmcys.ysm.model.resource.client.render.GuiPlayerAnimationCacheTest.SETTINGS;
import static org.junit.jupiter.api.Assertions.*;

class GuiSegmentResidencyTest {
    private static final EntityExpressionRuntime.InvocationInputs INPUTS =
        new EntityExpressionRuntime.InvocationInputs(new InvocationInputs<Entity>() {});

    @Test
    void openingAndJumpingThroughA512SegmentTrackBindsOnlyTheSegmentsVisited(@TempDir Path root) throws Exception {
        var factory = GuiPlayerAnimationCacheTest.factory(root, new ExpressionEngineMetrics());
        try (var store = store(factory, 1, definition(512, 0, true)); var runtime = new EntityExpressionRuntime()) {
            install(runtime, store);
            assertEquals(AnimationStore.State.UNLOADED, store.state("gui"));
            var bone = bone(store);
            assertEquals(AnimationStore.State.READY, store.state("gui"));
            assertSame(bone, bone(store));
            assertEquals(0, store.diagnostics().programCount());
            assertEquals(0, store.boundProgramCount());

            runtime.observe(INPUTS, evaluation -> {
                var first = bone.positionCursor(evaluation);
                var second = bone.positionCursor(evaluation);
                assertEquals(0, store.diagnostics().programCount());
                assertSame(first.search(0), second.search(0));
                assertEquals(1, store.diagnostics().programCount());

                var far = first.search(510.5f);
                assertEquals(510f, far.getStartTick());
                assertEquals(511f, far.getEndTick());
                assertSame(far, second.search(510.5f));
                assertEquals(3, store.diagnostics().programCount());
                assertEquals(0, store.boundProgramCount());

                assertEquals(510.5f, far.getLerpPoint(evaluation, 0.5f, new Vector3f()).x);
                assertEquals(2, store.boundProgramCount());
                assertEquals(3, store.diagnostics().programCount());
                return null;
            });
        }
    }

    @Test
    void fourInstallationsShareTheirSourceAcrossCloseModelSwitchAndSameNameReplacement(@TempDir Path root)
        throws Exception {
        var metrics = new ExpressionEngineMetrics();
        var factory = GuiPlayerAnimationCacheTest.factory(root, metrics);
        try (var shared = store(factory, 1, definition(2, 10, false));
            var otherModel = store(factory, 2, definition(2, 20, false));
            var replacement = store(factory, 3, definition(2, 30, false)); var first = new EntityExpressionRuntime();
            var second = new EntityExpressionRuntime(); var third = new EntityExpressionRuntime();
            var fourth = new EntityExpressionRuntime()) {
            for (var runtime : List.of(first, second, third, fourth))
                install(runtime, shared);
            var source = bone(shared);
            var segments = List.of(segment(first, source), segment(second, source), segment(third, source),
                segment(fourth, source));
            assertEquals(4, shared.activeUses());
            assertEquals(4, segments.stream().distinct().count());
            assertSame(segments.get(1), segment(second, source));
            assertEquals(10.5f, value(first, segments.get(0)));

            first.clear();
            assertEquals(3, shared.activeUses());
            assertEquals(10.5f, value(third, segments.get(2)));
            install(first, shared);
            assertNotSame(segments.get(0), segment(first, source));

            install(first, otherModel);
            assertEquals(3, shared.activeUses());
            var switched = segment(first, bone(otherModel));
            assertEquals(20.5f, value(first, switched));

            install(first, replacement);
            assertEquals(0, otherModel.activeUses());
            var reloaded = segment(first, bone(replacement));
            assertNotSame(switched, reloaded);
            assertEquals(30.5f, value(first, reloaded));
            assertSame(segments.get(3), segment(fourth, source));
            assertEquals(10.5f, value(fourth, segments.get(3)));
        }
        assertEquals(0, GuiPlayerAnimationCacheTest.compilations(metrics));
    }

    static ModelDataProto definition(int frames, int offset, boolean dynamic) throws Exception {
        var sequence = BoneAnimationProto.newBuilder().setBoneName("root");
        var frontend = new MolangFrontend();
        for (int tick = 0; tick < frames; tick++) {
            var value = ExpressionValueProto.newBuilder();
            if (dynamic) {
                value.setProgram(EncodedProgramMapper
                    .toProto(frontend.compile("return " + (tick + offset) + ";", MolangFrontend.SourceMode.EXPRESSION,
                        new MolangFrontend.SourceLocation("gui-segment-residency")).program()));
            } else {
                value.setNum(tick + offset);
            }
            sequence.addPosition(BoneKeyFrameProto.newBuilder().setStartTick(tick).addPre(value.build()).build());
        }
        var animation =
            AnimationProto.newBuilder().setName("gui").setLength(frames).addBoneAnimations(sequence.build());
        return ModelDataProto.newBuilder()
            .putAnimationFiles("main", AnimationFileProto.newBuilder().addAnimations(animation.build()).build())
            .build();
    }

    private static AnimationStore store(RenderTargetExpressionModuleFactory factory, int contentVersion,
        ModelDataProto definition) throws Exception {
        var bytes = new byte[Hash256.SIZE];
        bytes[0] = (byte)contentVersion;
        var binding = factory.linkInterpreterBinding(factory.expressionBinding(CustomGuiPlayerEntity.FakePlayer.class));
        return GuiPlayerAnimationCacheTest.initialize(factory.createStore(() -> false, new Hash256(bytes), "player",
            ExpressionSet.MAIN, binding, definition, null, SETTINGS, ProtoUtil.serializeToArray(SETTINGS),
            ModelResourcePurpose.GUI, CompilerOptions.DEFAULT));
    }

    static void install(EntityExpressionRuntime runtime, AnimationStore store) {
        runtime.install(runtime.prepare(store, TestComponentHolders.linkageScope(), RoamingRole.PRODUCER), () -> {
        });
    }

    static BoneAnimation.Indexed bone(AnimationStore store) {
        return assertInstanceOf(BoneAnimation.Indexed.class, store.get("gui").boneAnimations.get(0));
    }

    static BoneKeyFrame segment(EntityExpressionRuntime runtime, BoneAnimation bone) {
        return runtime.observe(INPUTS, evaluation -> bone.positionCursor(evaluation).search(0.5f));
    }

    static float value(EntityExpressionRuntime runtime, BoneKeyFrame segment) {
        return runtime.observe(INPUTS, evaluation -> segment.getLerpPoint(evaluation, 0.5f, new Vector3f()).x);
    }
}
