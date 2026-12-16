package com.elfmcys.ysm.geckolib3.core.controller;

import com.elfmcys.ysm.client.entity.GuiExpressionTestEntity;
import com.elfmcys.ysm.client.entity.PlayerAnimationHostFixture;
import com.elfmcys.ysm.client.sound.instance.AudioPlaybackFactory;
import com.elfmcys.ysm.client.sound.instance.ICanStopSound;
import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.ExpressionArtifactStore;
import com.elfmcys.ysm.expression.aot.ExpressionEngineMetrics;
import com.elfmcys.ysm.expression.aot.FloatExpression;
import com.elfmcys.ysm.expression.aot.RenderTargetExpressionModuleFactory;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.HostAvailability;
import com.elfmcys.ysm.expression.host.InvocationInputs;
import com.elfmcys.ysm.expression.host.SubjectSample;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.geckolib3.core.AnimationState;
import com.elfmcys.ysm.geckolib3.core.PlayState;
import com.elfmcys.ysm.geckolib3.core.builder.Animation;
import com.elfmcys.ysm.geckolib3.core.builder.controller.AnimationControllerData;
import com.elfmcys.ysm.geckolib3.core.controller.transition.SegmentedBlendTransition;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.geckolib3.core.keyframe.AnimationVec3;
import com.elfmcys.ysm.geckolib3.core.snapshot.BoneTopLevelSnapshot;
import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoBone;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoBone;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.elfmcys.ysm.geckolib3.model.provider.data.EntityModelData;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.render.AnimationInputStore;
import com.elfmcys.ysm.model.resource.client.render.AnimationProtoMapper;
import com.elfmcys.ysm.model.storage.AtomicSharedCache;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationReferenceProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BlendTransitionProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneAnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EventKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.InstructionKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.LoopType;
import com.elfmcys.ysm.proto.mixel.asset.model.data.StateProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.TransitionProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.proto.mixel.manifest.info.SettingsProto;
import com.elfmcys.ysm.util.ResourceTransaction;
import dev.semaweave.RoamingRole;
import dev.semaweave.compilation.CompilerOptions;
import it.unimi.dsi.fastutil.objects.Object2ReferenceMaps;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
class AnimationPlaybackTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void keyframesUsePlaybackTimeAcrossLoopAndObservation(boolean bedrock, @TempDir Path root) throws Exception {
        try (var playback = new Playback(root, bedrock, 0, playbackDefinitions(), timedClip("clip", 4))) {
            assertEquals(2f, playback.advance(0, 1, true).position());
            assertEquals(5f, playback.advance(3, 1, true).position());
            assertEquals(5f, playback.resample(2).position());
            assertEquals(3f, playback.advance(5, 1, true).position());
            assertEquals(3f, playback.observe().position());
        }
    }

    @Test
    void bedrockRetryRestoresPoseTogetherWithEvents(@TempDir Path root) throws Exception {
        try (var playback = new Playback(root, LoopType.LOOP, true)) {
            playback.owner.unavailable = "clip";
            assertEquals(new Frame(0, 0, null), playback.advance(0, 1, true));
            playback.owner.unavailable = null;
            assertEquals(new Frame(1, 0, 2f), playback.advance(1, 1, true));
            assertEquals(List.of("sound0", "action0"), playback.owner.sounds);
            assertEquals("playing", playback.controller.getStateName());
        }
    }

    @Test
    void lateFirstLayerBlendsFromTheStateEntryPose(@TempDir Path root) throws Exception {
        var state = StateProto.newBuilder().setName("playing")
            .setBlendTransition(BlendTransitionProto.newBuilder().setLinearLength(0.2f).build())
            .addAnimations(layer("late")).addAnimations(layer("base")).build();
        var definitions = AnimationControllerFileProto.newBuilder().addControllers(AnimationControllerProto.newBuilder()
            .setName("playback").setDefaultState("playing").addStates(state).build()).build();
        try (var playback = new Playback(root, true, 0, definitions, timedClip("late", 2), timedClip("base", 4))) {
            playback.owner.unavailable = "late";
            var bone = playback.bones.get(0).bone;
            bone.setPosition(10, 0, 0);
            assertEquals(10f, playback.advance(0, 1, true).position());
            assertEquals(8f, playback.advance(1, 1, true).position());
            bone.setPosition(8, 0, 0);
            playback.owner.unavailable = null;
            assertEquals(7f, playback.advance(2, 1, true).position());
            assertEquals(7f, playback.observe().position());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void poseSamplesCompletionAfterTheCurrentAdvance(boolean bedrock, @TempDir Path root) throws Exception {
        var clip = expressionClip("clip", 4, "return (q.any_animation_finished?1:0)+(q.all_animations_finished?2:0);");
        try (var playback = new Playback(root, bedrock, 0, playbackDefinitions(), clip)) {
            assertEquals(0f, playback.advance(0, 1, true).position());
            assertEquals(3f, playback.advance(5, 1, true).position());
            assertEquals(3f, playback.observe().position());
        }
    }

    @Test
    void lateBedrockLayerSharesTransitionButKeepsItsOwnPlaybackTime(@TempDir Path root) throws Exception {
        var state = StateProto.newBuilder().setName("playing")
            .setBlendTransition(BlendTransitionProto.newBuilder().setLinearLength(0.1f).build())
            .addAnimations(layer("late")).addAnimations(layer("base")).build();
        var definitions = AnimationControllerFileProto.newBuilder().addControllers(AnimationControllerProto.newBuilder()
            .setName("playback").setDefaultState("playing").addStates(state).build()).build();
        try (var playback = new Playback(root, true, 0, definitions, timedClip("late", 2), timedClip("base", 4))) {
            playback.owner.unavailable = "late";
            assertEquals(0f, playback.advance(0, 1, true).position());
            assertEquals(2f, playback.advance(2, 1, true).position());
            playback.owner.unavailable = null;
            assertEquals(5f, playback.advance(3, 1, true).position());
            assertEquals(7f, playback.advance(4, 1, true).position());
            assertEquals(7f, playback.observe().position());
            assertEquals(9f, playback.advance(6, 1, true).position());
            assertEquals(9f, playback.resample(2).position());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void nestedExitUsesChildThenParentAndMissingChildDoesNotReplayOldDefinition(boolean completed, @TempDir Path root)
        throws Exception {
        var parent = StateProto.newBuilder().setName("ysm-entry-child")
            .addTransitions(TransitionProto.newBuilder().setDst("ysm-entry-missing")
                .setCondition(program("return q.delta_time>0.075;", MolangFrontend.SourceMode.EXPRESSION)).build())
            .addOnExit(
                program("v.order=v.order*10+(q.all_animations_finished?2:4);", MolangFrontend.SourceMode.INSTRUCTION))
            .build();
        var child = StateProto.newBuilder().setName("playing").addAnimations(layer("clip"))
            .addOnExit(program("v.order=q.any_animation_finished?3:1;", MolangFrontend.SourceMode.INSTRUCTION)).build();
        var definitions = AnimationControllerFileProto.newBuilder()
            .addControllers(AnimationControllerProto.newBuilder().setName("playback").setDefaultState("ysm-entry-child")
                .addStates(parent).addStates(StateProto.newBuilder().setName("ysm-entry-missing").build()).build())
            .addControllers(AnimationControllerProto.newBuilder().setName("playback.child").setDefaultState("playing")
                .addStates(child).build())
            .build();
        try (var playback = new Playback(root, true, 0, definitions, timedClip("clip", 4))) {
            assertEquals(2f, playback.advance(0, 1, true).position());
            if (completed)
                assertEquals(3f, playback.advance(5, 1, true).position());
            assertEquals(new Frame(completed ? 32 : 12, 0, null), playback.advance(6, 2, true));
            assertEquals("ysm-entry-missing", playback.controller.getStateName());
            assertNull(playback.advance(7, 1, true).position());
        }
    }

    @Test
    void unchangedTransitionSecondsPreserveTheAuthoredCurve(@TempDir Path root) throws Exception {
        try (var playback = new Playback(root, LoopType.LOOP, false)) {
            var coded = (CodedAnimationController<Owner>)playback.controller;
            coded.setBeginningTransition(
                new SegmentedBlendTransition(new float[] {0, 0.1f, 0.2f}, new float[] {1, 0.25f, 0}));
            coded.setBeginningTransitionLength(0.2f);
            playback.advance(0, 1, true);
            assertEquals(1.5f, playback.advance(2, 1, true).position());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void mutedLoopConsumesItsOldTailAndNewHead(boolean bedrock, @TempDir Path root) throws Exception {
        try (var fixture = new Playback(root, LoopType.LOOP, bedrock)) {
            assertEquals(new Frame(1, 0, 2f), fixture.advance(0, 1, true));
            assertEquals(List.of("sound0", "action0"), fixture.owner.sounds);

            fixture.playState = PlayState.PAUSE;
            assertEquals(new Frame(123, 0, null), fixture.advance(2, 0, true));
            assertEquals(new Frame(123512, 4, null), fixture.advance(5, 0, true));
            assertEquals(List.of("sound0", "action0"), fixture.owner.sounds);
            assertEquals(List.of("sound0", "action0"), fixture.owner.stoppedSounds);

            fixture.playState = PlayState.CONTINUE;
            var resumed = new Frame(1235123, 4, 4f);
            assertEquals(resumed, fixture.advance(6, 1, true));
            assertEquals(resumed, fixture.observe());
            assertEquals(resumed, fixture.observe());
            assertEquals(List.of("sound0", "action0", "sound2", "action2"), fixture.owner.sounds);
        }
    }

    @Test
    void loopSkipsWholeCyclesAndDropsUnreachedSoundKeyframes(@TempDir Path root) throws Exception {
        try (var fixture = new Playback(root, LoopType.LOOP, false)) {
            assertEquals(new Frame(1, 0, 2f), fixture.advance(0, 1, true));

            assertEquals(new Frame(123512, 4, 3f), fixture.advance(13, 1, true));
            assertEquals(
                List.of("sound0", "action0", "action1", "action2", "action4", "sound0", "sound1", "action0", "action1"),
                fixture.owner.sounds);
            assertEquals(List.of("sound0", "action0", "action1", "action2", "action4"), fixture.owner.stoppedSounds);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void naturalEndConsumesScriptTailButDropsUnreachedSoundKeyframes(boolean paused, @TempDir Path root)
        throws Exception {
        try (var fixture = new Playback(root, LoopType.PLAY_ONCE, false)) {
            assertEquals(new Frame(1, 0, 2f), fixture.advance(0, 1, true));
            fixture.playState = paused ? PlayState.PAUSE : PlayState.CONTINUE;

            var end = fixture.advance(5, 1, true);
            assertEquals(1235, end.instructionOrder());
            assertEquals(4, end.tailTick());
            assertEquals(AnimationState.ENDING_TRANSITION, fixture.owner.animation.codedState("playback"));
            if (paused)
                assertNull(end.position());
            var sounds =
                paused ? List.of("sound0", "action0") : List.of("sound0", "action0", "action1", "action2", "action4");
            assertEquals(sounds, fixture.owner.sounds);
            assertEquals(sounds, fixture.owner.stoppedSounds);

            fixture.playState = PlayState.CONTINUE;
            assertEquals(new Frame(1235, 4, null), fixture.advance(8, 1, true));
            assertEquals(AnimationState.IDLE, fixture.owner.animation.codedState("playback"));
            assertEquals(sounds, fixture.owner.sounds);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void endingTransitionStartsAtMainPoseAfterResampling(boolean bedrock, @TempDir Path root) throws Exception {
        var position =
            BoneKeyFrameProto.newBuilder().setStartTick(0)
                .addPre(ExpressionValueProto.newBuilder()
                    .setProgram(program("return q.delta_time*20;", MolangFrontend.SourceMode.EXPRESSION)).build())
                .build();
        var track = BoneAnimationProto.newBuilder().setBoneName("root").addPosition(position).build();
        var clip = AnimationProto.newBuilder().setName("clip").setLoop(LoopType.PLAY_ONCE).setLength(4)
            .addBoneAnimations(track).build();

        try (var playback = new Playback(root, bedrock, 0, playbackDefinitions(), clip)) {
            assertEquals(1f, playback.advance(0, 1, false).position());
            assertEquals(3f, playback.resample(3).position());
            assertEquals(1f, playback.advance(4, 1, false).position());
        }
    }

    @Test
    void mutedHoldKeepsItsLastPoseWhenApplicationStaysEnabled(@TempDir Path root) throws Exception {
        try (var fixture = new Playback(root, LoopType.HOLD_ON_LAST_FRAME, true)) {
            fixture.advance(0, 1, true);
            var last = new Frame(1235, 4, 6f);
            assertEquals(last, fixture.advance(5, 1, false));
            assertEquals(last, fixture.advance(6, 1, true));
            assertEquals(List.of("sound0", "action0"), fixture.owner.sounds);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void explicitExitLeavesUnreachedInstructionsUnexecuted(boolean bedrock, @TempDir Path root) throws Exception {
        try (var fixture = new Playback(root, LoopType.LOOP, bedrock)) {
            fixture.advance(0, 1, true);
            fixture.playState = PlayState.STOP;
            assertEquals(1, fixture.advance(5, 2, true).instructionOrder());
            assertEquals(1, fixture.advance(6, 2, true).instructionOrder());
            assertEquals(new Frame(1, 0, null), fixture.advance(8, 2, true));
            assertEquals(List.of("sound0", "action0"), fixture.owner.sounds);
            assertEquals(List.of("sound0", "action0"), fixture.owner.stoppedSounds);
        }
    }

    record Frame(float instructionOrder, float tailTick, Float position, Vector3f rotation) {
        Frame(float instructionOrder, float tailTick, Float position) {
            this(instructionOrder, tailTick, position, null);
        }
    }

    static final class Playback implements AutoCloseable {
        private static final RenderContext GUI_CONTEXT =
            new RenderContext(false, false, false, true, false, false, false);

        final Owner owner;
        final AtomicSharedCache cache;
        final AnimationStore store;
        final EntityExpressionRuntime runtime;
        final EntityExpressionRuntime.InvocationInputs inputs;
        final List<BoneTopLevelSnapshot> bones;
        final IAnimationController<Owner> controller;
        final FloatExpression order;
        final FloatExpression tailTick;
        final FloatExpression scope;
        PlayState playState = PlayState.CONTINUE;

        Playback(Path root, LoopType loop, boolean bedrock) throws Exception {
            this(root, bedrock, 0, playbackDefinitions(), clip(loop));
        }

        Playback(Path root, float transitionSeconds, AnimationProto clip) throws Exception {
            this(root, false, transitionSeconds, AnimationControllerFileProto.newBuilder().build(), clip);
        }

        Playback(Path root, boolean bedrock, float transitionSeconds, AnimationControllerFileProto definitions,
            AnimationProto... clips) throws Exception {
            var subject = PlayerAnimationHostFixture.animationSubject();
            owner = new Owner(subject);
            runtime = owner.getExpressionRuntime();
            inputs = new EntityExpressionRuntime.InvocationInputs(new InvocationInputs<Entity>() {
                @Override
                public Entity entity() {
                    return subject;
                }
            });
            var animations =
                AnimationFileProto.newBuilder().addAnimations(clips).addAnimations(probe("order", "return v.order??0;"))
                    .addAnimations(probe("tail", "return r.tail_tick??0;")).addAnimations(probe("scope",
                        "return q.anim_time+(q.any_animation_finished?1:0)+(q.all_animations_finished?2:0);"))
                    .build();
            var model = ModelDataProto.newBuilder().putAnimationFiles("main", animations)
                .putAnimationControllers("main", definitions).build();
            try (var resources = new ResourceTransaction()) {
                cache = resources.own(new AtomicSharedCache(root));
                var host = ExpressionHost.create(HostAvailability.none());
                var factory = new RenderTargetExpressionModuleFactory(new ExpressionArtifactStore(root, cache),
                    new AnimationInputStore(root, cache), host, new ExpressionEngineMetrics());
                var binding = factory.linkInterpreterBinding(factory.expressionBinding());
                store = resources.own(
                    factory.createStore(() -> false, new Hash256(new byte[Hash256.SIZE]), "player", ExpressionSet.MAIN,
                        binding, model, StringDataProto.newBuilder().build(), SettingsProto.newBuilder().build(),
                        new byte[0], ModelResourcePurpose.GUI, CompilerOptions.DEFAULT));
                try (var preparation = store.prepare()) {
                    var binder = preparation.programBinder();
                    var file = AnimationProtoMapper.controllerFile(definitions, "main", binder);
                    preparation.initialize(preparation.animations(List.of("main")), null, Map.of("main", file),
                        Map.of(), Map.of());
                }
                order = store.get("order").blendWeight;
                tailTick = store.get("tail").blendWeight;
                scope = store.get("scope").blendWeight;
                owner.source = store.view();
                resources.own(owner);
                owner.installExpressionTarget(GuiExpressionTestEntity.expressionTarget(store));

                var bone = new GeoBone(
                    BoneProto.newBuilder().setName("root").addRotate(0, 0, 0).addPivot(0, 0, 0).build(), null);
                bones = List.of(new BoneTopLevelSnapshot(
                    new AnimatedGeoBone(bone, new float[AnimatedGeoModel.BONE_ATTRIBUTE_COUNT], 0)));
                controller = bedrock ? new BedrockAnimationController<>(owner, "playback", transitionSeconds)
                    : newCodedController("playback", transitionSeconds);
                resources.own(controller::clear);
                if (bedrock) {
                    controller.updateModel(bones, Object2ReferenceMaps.emptyMap(), owner.source.controllers()::get);
                }
                resources.commit();
            }
        }

        CodedAnimationController<Owner> newCodedController(String name, float transitionSeconds) {
            var coded = new CodedAnimationController<>(owner, name, transitionSeconds, event -> {
                if (playState == PlayState.CONTINUE)
                    event.getCodedController().setAnimation("clip");
                return playState;
            });
            coded.updateModel(bones, Object2ReferenceMaps.emptyMap(), owner.source.controllers()::get);
            return coded;
        }

        Frame advance(float tick, int sampleSpan, boolean allowEmitting) {
            return advance(controller, tick, sampleSpan, allowEmitting);
        }

        Frame advance(IAnimationController<Owner> activeController, float tick, int sampleSpan, boolean allowEmitting) {
            int wholeTick = (int)tick;
            float partialTick = tick - wholeTick;
            var event = new AnimationEvent<>(owner, wholeTick, partialTick, partialTick, GUI_CONTEXT,
                new EntityModelData(), null);
            return runtime.update(inputs, evaluation -> {
                evaluation.captureSubjectSample(sample(sampleSpan));
                activeController.process(event, evaluation, allowEmitting);
                assertEquals(0f, evaluation.evaluate(scope), "controller leaked after advancement");
                return read(evaluation, activeController);
            });
        }

        Frame resample(int sampleSpan) {
            return runtime.animationPassProjected(inputs, false, evaluation -> {
                evaluation.captureSubjectSample(sample(sampleSpan));
                return read(evaluation, controller);
            }, null);
        }

        private static SubjectSample sample(int span) {
            var sample = new SubjectSample.Draft();
            sample.position(0, 0, 0, 0, 0, 0, span, 0, 0, 0, 0);
            return sample.freeze();
        }

        Frame observe() {
            return runtime.observe(inputs, evaluation -> read(evaluation, controller));
        }

        private Frame read(EntityExpressionRuntime.Evaluation evaluation,
            IAnimationController<Owner> activeController) {
            var positions = new ArrayList<Float>(1);
            var rotations = new ArrayList<Vector3f>(1);
            var blendedPoint = new AnimationVec3();
            var sampledPoint = new Vector3f();
            activeController.visitBoneAnimationQueues(queue -> {
                if (queue.pollPositionPoint(evaluation, blendedPoint, sampledPoint)) {
                    positions.add(blendedPoint.x);
                }
                if (queue.pollRotationPoint(evaluation, blendedPoint, sampledPoint)) {
                    rotations.add(new Vector3f(blendedPoint));
                }
            });
            assertEquals(0f, evaluation.evaluate(scope), "playback leaked after sampling");
            var frame = new Frame(evaluation.evaluate(order), evaluation.evaluate(tailTick),
                positions.isEmpty() ? null : positions.get(0), rotations.isEmpty() ? null : rotations.get(0));
            evaluation.failure().ifPresent(cause -> fail("playback evaluation failed", cause));
            return frame;
        }

        @Override
        public void close() {
            try (cache; store; owner) {
                controller.clear();
            } catch (Exception failure) {
                throw new AssertionError("could not close playback fixture", failure);
            }
        }
    }

    private static AnimationControllerFileProto playbackDefinitions() throws Exception {
        var playing = StateProto.newBuilder().setName("playing")
            .addAnimations(AnimationReferenceProto.newBuilder().setName("clip")
                .setCondition(program("return q.delta_time>0;", MolangFrontend.SourceMode.EXPRESSION)).build())
            .addTransitions(TransitionProto.newBuilder().setDst("stopped")
                .setCondition(program("return q.delta_time>0.075;", MolangFrontend.SourceMode.EXPRESSION)).build());
        return AnimationControllerFileProto.newBuilder()
            .addControllers(AnimationControllerProto.newBuilder().setName("playback").setDefaultState("playing")
                .addStates(playing.build()).addStates(StateProto.newBuilder().setName("stopped").build()).build())
            .build();
    }

    private static AnimationReferenceProto layer(String name) throws Exception {
        return AnimationReferenceProto.newBuilder().setName(name)
            .setCondition(program("return 1;", MolangFrontend.SourceMode.EXPRESSION)).build();
    }

    private static AnimationProto timedClip(String name, float length) throws Exception {
        return expressionClip(name, length, "return 2+q.anim_time*20;");
    }

    private static AnimationProto expressionClip(String name, float length, String source) throws Exception {
        var position = BoneKeyFrameProto.newBuilder().setStartTick(0).addPre(
            ExpressionValueProto.newBuilder().setProgram(program(source, MolangFrontend.SourceMode.EXPRESSION)).build())
            .build();
        return AnimationProto.newBuilder().setName(name).setLoop(LoopType.LOOP).setLength(length)
            .addBoneAnimations(BoneAnimationProto.newBuilder().setBoneName("root").addPosition(position).build())
            .build();
    }

    private static AnimationProto clip(LoopType loop) throws Exception {
        var clip =
            AnimationProto.newBuilder().setName("clip").setLoop(loop).setLength(4).addBoneAnimations(BoneAnimationProto
                .newBuilder().setBoneName("root").addPosition(position(0, 2)).addPosition(position(4, 6)).build());
        for (int tick : new int[] {0, 1, 2, 4}) {
            var script = "v.order=(v.order??0)*10+" + (tick + 1) + "; "
                + (tick == 4 ? "r.tail_tick=q.anim_time*20; " : "") + "ysm.play_sound(0,'action" + tick + "');";
            clip.addInstructionKeyframes(InstructionKeyFrameProto.newBuilder().setStartTick(tick)
                .addPrograms(program(script, MolangFrontend.SourceMode.INSTRUCTION)).build())
                .addSoundKeyframes(EventKeyFrameProto.newBuilder().setStartTick(tick).setData("sound" + tick).build());
        }
        return clip.build();
    }

    private static BoneKeyFrameProto position(int tick, int x) {
        return BoneKeyFrameProto.newBuilder().setStartTick(tick)
            .addPre(ExpressionValueProto.newBuilder().setNum(x).build())
            .addPre(ExpressionValueProto.newBuilder().setNum(0).build())
            .addPre(ExpressionValueProto.newBuilder().setNum(0).build()).build();
    }

    private static AnimationProto probe(String name, String source) throws Exception {
        return AnimationProto.newBuilder().setName(name).setLength(0).setBlendWeight(
            ExpressionValueProto.newBuilder().setProgram(program(source, MolangFrontend.SourceMode.EXPRESSION)).build())
            .build();
    }

    static ProgramProto program(String source, MolangFrontend.SourceMode mode) throws Exception {
        return EncodedProgramMapper.toProto(
            new MolangFrontend().compile(source, mode, new MolangFrontend.SourceLocation("playback")).program());
    }

    static final class Owner extends GuiExpressionTestEntity {
        AnimationStore.View source;
        private String unavailable;
        final List<String> sounds = new ArrayList<>();
        final List<String> stoppedSounds = new ArrayList<>();

        Owner(Entity subject) {
            super(subject);
        }

        @Override
        protected AnimationStore.View animationSource() {
            return unavailable == null ? source : null;
        }

        @Override
        public AnimationControllerData getAnimationControllerData(String name) {
            return source.controllers().get(name);
        }

        @Override
        public Animation getAnimation(String name) {
            return name.equals(unavailable) ? null : readAnimation(source, name);
        }

        @Override
        public Optional<AudioPlaybackFactory> getSoundPlayback(String name) {
            return Optional.of(control -> {
                sounds.add(name);
                return new ICanStopSound() {
                    private boolean stopped;

                    @Override
                    public void setStopped() {
                        stoppedSounds.add(name);
                        stopped = true;
                    }

                    @Override
                    public boolean isPlaybackStopped() {
                        return stopped;
                    }
                };
            });
        }

        @Override
        public int getFrameRateLimit() {
            return 60;
        }

        @Override
        public ResourceLocation getTextureLocation() {
            throw new UnsupportedOperationException();
        }

        @Override
        public float getWidthScale() {
            return 1;
        }

        @Override
        public float getHeightScale() {
            return 1;
        }

        @Override
        protected RoamingRole roamingRole() {
            return RoamingRole.PRODUCER;
        }
    }
}
