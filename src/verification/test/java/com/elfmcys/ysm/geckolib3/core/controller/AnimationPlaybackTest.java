package com.elfmcys.ysm.geckolib3.core.controller;

import com.elfmcys.ysm.client.entity.AnimatableEntity;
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
import com.elfmcys.ysm.expression.host.ComponentScope;
import com.elfmcys.ysm.expression.host.ExpressionHost;
import com.elfmcys.ysm.expression.host.HostAvailability;
import com.elfmcys.ysm.expression.host.InvocationInputs;
import com.elfmcys.ysm.expression.host.SubjectSample;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.geckolib3.core.AnimationState;
import com.elfmcys.ysm.geckolib3.core.PlayState;
import com.elfmcys.ysm.geckolib3.core.builder.Animation;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.geckolib3.core.keyframe.AnimationVec3;
import com.elfmcys.ysm.geckolib3.core.manager.AnimationData;
import com.elfmcys.ysm.geckolib3.core.snapshot.BoneTopLevelSnapshot;
import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoBone;
import com.elfmcys.ysm.geckolib3.geo.render.built.GeoModel;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoBone;
import com.elfmcys.ysm.geckolib3.model.AnimatedGeoModel;
import com.elfmcys.ysm.geckolib3.model.provider.data.EntityModelData;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.ModelRenderTarget;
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
            assertEquals(AnimationState.ENDING_TRANSITION, fixture.owner.getCodedAnimationStates("playback"));
            if (paused)
                assertNull(end.position());
            var sounds =
                paused ? List.of("sound0", "action0") : List.of("sound0", "action0", "action1", "action2", "action4");
            assertEquals(sounds, fixture.owner.sounds);
            assertEquals(sounds, fixture.owner.stoppedSounds);

            fixture.playState = PlayState.CONTINUE;
            assertEquals(new Frame(1235, 4, null), fixture.advance(8, 1, true));
            assertEquals(AnimationState.IDLE, fixture.owner.getCodedAnimationStates("playback"));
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
        final ComponentScope components;
        final EntityExpressionRuntime runtime;
        final EntityExpressionRuntime.InvocationInputs inputs;
        final List<BoneTopLevelSnapshot> bones;
        final IAnimationController<Owner> controller;
        final FloatExpression order;
        final FloatExpression tailTick;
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
                    .addAnimations(probe("tail", "return r.tail_tick??0;")).build();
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
                owner.source = store.view();
                components = store.prepareComponents(owner, null);
                resources.own(components::invalidate);
                resources.own(owner::retire);
                runtime.replace(store, components, RoamingRole.PRODUCER);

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
            var frame = new Frame(evaluation.evaluate(order), evaluation.evaluate(tailTick),
                positions.isEmpty() ? null : positions.get(0), rotations.isEmpty() ? null : rotations.get(0));
            evaluation.failure().ifPresent(cause -> fail("playback evaluation failed", cause));
            return frame;
        }

        @Override
        public void close() {
            try (cache; store; AutoCloseable invalidate = components::invalidate;
                AutoCloseable retire = owner::retire) {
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

    static final class Owner extends AnimatableEntity<Entity> {
        private AnimationStore.View source;
        final List<String> sounds = new ArrayList<>();
        final List<String> stoppedSounds = new ArrayList<>();

        Owner(Entity subject) {
            super(subject);
        }

        @Override
        protected AnimationStore.View animationSource() {
            return source;
        }

        @Override
        public Animation getAnimation(String name) {
            return readAnimation(source, name);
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
        protected void prepareAnimationControllers(ModelRenderTarget target, AnimationData animations) {
            throw new UnsupportedOperationException();
        }

        @Override
        protected GeoModel resolveGeoModel(ModelRenderTarget target, String texture) {
            throw new UnsupportedOperationException();
        }
    }
}
