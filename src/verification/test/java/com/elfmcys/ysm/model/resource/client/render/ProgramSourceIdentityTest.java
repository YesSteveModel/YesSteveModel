package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.client.gui.CustomGuiPlayerEntity;
import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.ExpressionArtifactStore;
import com.elfmcys.ysm.expression.aot.ExpressionEngineMetrics;
import com.elfmcys.ysm.expression.aot.ExpressionWarning;
import com.elfmcys.ysm.expression.aot.RenderTargetExpressionModuleFactory;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.host.InvocationInputs;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.geckolib3.core.keyframe.bone.BoneKeyFrame;
import com.elfmcys.ysm.geckolib3.file.AnimationControllerFile;
import com.elfmcys.ysm.model.domain.Hash256;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.ModelResourceFailureGate;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationReferenceProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneAnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.StateProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.TransitionProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.testutil.DerivedStorageTestScope;
import com.elfmcys.ysm.util.ProtoUtil;
import dev.semaweave.compilation.CompilerOptions;
import net.minecraft.world.entity.Entity;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static com.elfmcys.ysm.model.resource.client.render.GuiPlayerAnimationCacheTest.CONTAINER;
import static com.elfmcys.ysm.model.resource.client.render.GuiPlayerAnimationCacheTest.SETTINGS;
import static org.junit.jupiter.api.Assertions.*;

class ProgramSourceIdentityTest {
    private static final String FILE = "movements/%";
    private static final String FIRST = "alpha";
    private static final String SECOND = "alpha/bone/nest";
    private static final String THIRD = "alpha%2Fbone%2Fnest";
    private static final String CONTROLLERS = "controls/%";
    private static final String FIRST_CONTROLLER = "machine";
    private static final String SECOND_CONTROLLER = "machine/state/nested";
    private static final EntityExpressionRuntime.InvocationInputs INPUTS =
        new EntityExpressionRuntime.InvocationInputs(new InvocationInputs<Entity>() {});

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void twoCardsKeepTheirSourcesRegardlessOfFirstSampler(boolean reverse, @TempDir Path root) throws Exception {
        var metrics = new ExpressionEngineMetrics();
        var factory = GuiPlayerAnimationCacheTest.factory(root, metrics);
        try (var store = store(factory, model(false), ModelResourcePurpose.GUI);
            var first = new EntityExpressionRuntime(); var second = new EntityExpressionRuntime()) {
            GuiSegmentResidencyTest.install(first, store);
            GuiSegmentResidencyTest.install(second, store);
            store.get(FIRST);
            store.get(SECOND);
            store.get(THIRD);
            assertEquals(0, store.diagnostics().programCount());
            assertEquals(0, store.boundProgramCount());

            var leading = reverse ? segment(second, store, SECOND) : segment(first, store, FIRST);
            assertEquals(1, store.diagnostics().programCount());
            assertEquals(0, store.boundProgramCount());
            assertEquals(reverse ? 22f : 11f, sample(reverse ? second : first, leading));
            assertEquals(1, store.boundProgramCount());

            assertPair(store, first, second);
            assertEquals(2, store.diagnostics().programCount());
            assertEquals(2, store.boundProgramCount());
            assertSame(leading, reverse ? segment(second, store, SECOND) : segment(first, store, FIRST));
            assertPair(store, first, second);
            assertEquals(2, store.diagnostics().programCount());
            assertEquals(2, store.boundProgramCount());

            assertEquals(33f, sample(first, segment(first, store, THIRD)));
            assertEquals(3, store.boundProgramCount());
        }
        assertEquals(0, GuiPlayerAnimationCacheTest.compilations(metrics));
    }

    @Test
    void coldAndDiskFullKeepBothValuesAndBothWarningLocations(@TempDir Path root) throws Exception {
        var model = model(true);
        for (var expected : List.of(ExpressionArtifactStore.Source.COLD, ExpressionArtifactStore.Source.DISK)) {
            var metrics = new ExpressionEngineMetrics();
            var factory = GuiPlayerAnimationCacheTest.factory(root, metrics);
            try (var store = store(factory, model, ModelResourcePurpose.FULL);
                var first = new EntityExpressionRuntime(); var second = new EntityExpressionRuntime()) {
                assertEquals(expected, store.source());
                GuiSegmentResidencyTest.install(first, store);
                GuiSegmentResidencyTest.install(second, store);
                assertPair(store, first, second);
                assertEquals(33f, sample(first, segment(first, store, THIRD)));
                assertWarningLocations(store);
            }
            assertEquals(expected == ExpressionArtifactStore.Source.COLD ? 1 : 0,
                GuiPlayerAnimationCacheTest.compilations(metrics));
            DerivedStorageTestScope.drain();
        }
    }

    @Test
    void guiReportsEachWarningWhenItsOwnSourceIsFirstEvaluated(@TempDir Path root) throws Exception {
        var factory = GuiPlayerAnimationCacheTest.factory(root, new ExpressionEngineMetrics());
        try (var store = store(factory, model(true), ModelResourcePurpose.GUI);
            var first = new EntityExpressionRuntime(); var second = new EntityExpressionRuntime()) {
            GuiSegmentResidencyTest.install(first, store);
            GuiSegmentResidencyTest.install(second, store);
            var segment = segment(second, store, SECOND);
            assertTrue(store.statementWarnings().isEmpty());
            assertEquals(22f, sample(second, segment));
            assertEquals(1, store.statementWarnings().size());
            assertPair(store, first, second);
            assertWarningLocations(store);
            assertEquals(2, store.boundProgramCount());
        }
    }

    private static void assertWarningLocations(AnimationStore store) {
        var warnings = store.statementWarnings();
        assertEquals(2, warnings.size());
        assertEquals(2, warnings.stream().map(ExpressionWarning::programKey).distinct().count());
        assertEquals(
            Set.of("player/animation/movements%2F%25/alpha/bone/nest%2Fbone%2Froot%25/position/0/pre/0",
                "player/animation/movements%2F%25/alpha%2Fbone%2Fnest/bone/root%25/position/0/pre/0"),
            warnings.stream().map(ExpressionWarning::sourceLocation).collect(Collectors.toSet()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void controllerAndStateNamesHaveSeparateComponents(boolean gui, @TempDir Path root) throws Exception {
        var definition = ModelDataProto.newBuilder()
            .putAnimationControllers(CONTROLLERS,
                AnimationControllerFileProto.newBuilder()
                    .addControllers(controller(FIRST_CONTROLLER, "nested/state/ready%", true))
                    .addControllers(controller(SECOND_CONTROLLER, "ready%", false)).build())
            .build();
        var factory = GuiPlayerAnimationCacheTest.factory(root, new ExpressionEngineMetrics());
        var purpose = gui ? ModelResourcePurpose.GUI : ModelResourcePurpose.FULL;
        try (var store = store(factory, definition, purpose); var runtime = new EntityExpressionRuntime()) {
            GuiSegmentResidencyTest.install(runtime, store);
            var controllers = store.controllers().get(CONTROLLERS).animationControllers();
            runtime.observe(INPUTS, evaluation -> {
                for (var name : List.of(FIRST_CONTROLLER, SECOND_CONTROLLER)) {
                    var controller = controllers.get(name);
                    var state = controller.states().get(controller.initialState());
                    assertEquals(name.equals(FIRST_CONTROLLER),
                        evaluation.evaluate(state.animations().get(0).getValue()));
                    assertEquals(name.equals(SECOND_CONTROLLER),
                        evaluation.evaluate(state.transitions().get(0).right()));
                    state.onEntry().forEach(evaluation::execute);
                    state.onExit().forEach(evaluation::execute);
                }
                return null;
            });
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theSameAuthorNamesRemainIndependentAcrossLocalAndBorrowedFiles(boolean gui, @TempDir Path root)
        throws Exception {
        var local =
            ModelDataProto.newBuilder()
                .putAnimationFiles(FILE,
                    AnimationFileProto.newBuilder().addAnimations(animation(SECOND, "root%", 11, true)).build())
                .build();
        var borrowed =
            ModelDataProto.newBuilder()
                .putAnimationFiles(FILE,
                    AnimationFileProto.newBuilder().addAnimations(animation(SECOND, "root%", 22, true)).build())
                .build();
        var source = new DefaultAnimationRuntime.Source(new Hash256(new byte[Hash256.SIZE]), "projectile/0000",
            ExpressionSet.MAIN, borrowed, null).borrowed();
        var factory = GuiPlayerAnimationCacheTest.factory(root, new ExpressionEngineMetrics());
        var purpose = gui ? ModelResourcePurpose.GUI : ModelResourcePurpose.FULL;
        try (var store = store(factory, local, purpose, source); var runtime = new EntityExpressionRuntime()) {
            GuiSegmentResidencyTest.install(runtime, store);
            assertEquals(11f, sample(runtime, segment(runtime, store, SECOND)));
            var localFailure = new IllegalArgumentException("Local animation unavailable");
            var fallback = store.view(name -> new ModelResourceFailureGate() {
                @Override
                public Optional<Throwable> failure() {
                    return Optional.of(localFailure);
                }

                @Override
                public void fail(Throwable cause) {
                    org.junit.jupiter.api.Assertions.fail("Unexpected local source load", cause);
                }
            }).resolve(SECOND);
            assertTrue(fallback.fallback());
            var bone = fallback.animation().boneAnimations.get(0);
            var segment = runtime.observe(INPUTS, evaluation -> bone.positionCursor(evaluation).search(0));
            assertEquals(22f, sample(runtime, segment));
            var warnings = store.statementWarnings();
            var suffix = "movements%2F%25/alpha%2Fbone%2Fnest/bone/root%25/position/0/pre/0";
            assertEquals(2, warnings.size());
            assertEquals(
                Set.of("player/animation/" + suffix,
                    "player/default/animation/fallback/" + source.source().containerId() + "/projectile%2F0000/main/"
                        + suffix),
                warnings.stream().map(ExpressionWarning::sourceLocation).collect(Collectors.toSet()));
        }
    }

    private static AnimationStore store(RenderTargetExpressionModuleFactory factory, ModelDataProto definition,
        ModelResourcePurpose purpose) throws Exception {
        return store(factory, definition, purpose, null);
    }

    private static AnimationStore store(RenderTargetExpressionModuleFactory factory, ModelDataProto definition,
        ModelResourcePurpose purpose, DefaultAnimationRuntime.BorrowedSource defaults) throws Exception {
        var binding = purpose.isGui()
            ? factory.linkInterpreterBinding(factory.expressionBinding(CustomGuiPlayerEntity.FakePlayer.class))
            : factory.expressionBinding();
        var store = factory.createStore(() -> false, CONTAINER, "player", ExpressionSet.MAIN, binding, definition, null,
            SETTINGS, ProtoUtil.serializeToArray(SETTINGS), purpose, CompilerOptions.DEFAULT, null, defaults);
        try (var preparation = store.prepare()) {
            var controllers = new LinkedHashMap<String, AnimationControllerFile>();
            definition.animationControllers().forEach((name, source) -> controllers.put(name,
                AnimationProtoMapper.controllerFile(source, name, preparation.programBinder())));
            var borrowed = defaults == null ? null
                : preparation.borrowedAnimations(defaults.source().animations(), defaults.namespace());
            preparation.initialize(preparation.animations(definition.animationFiles().keySet()), borrowed, controllers,
                Map.of(), Map.of());
            return store;
        } catch (Exception | Error failure) {
            store.close();
            throw failure;
        }
    }

    private static ModelDataProto model(boolean badStatement) throws Exception {
        var file = AnimationFileProto.newBuilder().addAnimations(animation(FIRST, "nest/bone/root%", 11, badStatement))
            .addAnimations(animation(SECOND, "root%", 22, badStatement))
            .addAnimations(animation(THIRD, "root%", 33, false)).build();
        return ModelDataProto.newBuilder().putAnimationFiles(FILE, file).build();
    }

    private static AnimationProto animation(String name, String boneName, int value, boolean badStatement)
        throws Exception {
        var source = (badStatement ? "q.anim_time=1;" : "") + "return " + value + ";";
        var input = ExpressionValueProto.newBuilder().setProgram(program(source)).build();
        var frame = BoneKeyFrameProto.newBuilder().setStartTick(0).addPre(input).build();
        var bone = BoneAnimationProto.newBuilder().setBoneName(boneName).addPosition(frame).build();
        return AnimationProto.newBuilder().setName(name).setLength(10).addBoneAnimations(bone).build();
    }

    private static AnimationControllerProto controller(String name, String state, boolean active) throws Exception {
        var source = StateProto.newBuilder().setName(state)
            .addAnimations(AnimationReferenceProto.newBuilder().setName(FIRST)
                .setCondition(program(Boolean.toString(active))).build())
            .addTransitions(
                TransitionProto.newBuilder().setDst(state).setCondition(program(Boolean.toString(!active))).build())
            .addOnEntry(program("v.value=1")).addOnExit(program("v.value=2")).build();
        return AnimationControllerProto.newBuilder().setName(name).setDefaultState(state).addStates(source).build();
    }

    private static ProgramProto program(String source) throws Exception {
        return EncodedProgramMapper.toProto(new MolangFrontend()
            .compile(source, MolangFrontend.SourceMode.EXPRESSION, new MolangFrontend.SourceLocation("source-identity"))
            .program());
    }

    private static void assertPair(AnimationStore store, EntityExpressionRuntime first,
        EntityExpressionRuntime second) {
        assertEquals(11f, sample(first, segment(first, store, FIRST)));
        assertEquals(22f, sample(second, segment(second, store, SECOND)));
    }

    private static BoneKeyFrame segment(EntityExpressionRuntime runtime, AnimationStore store, String name) {
        var bone = store.get(name).boneAnimations.get(0);
        return runtime.observe(INPUTS, evaluation -> bone.positionCursor(evaluation).search(0));
    }

    private static float sample(EntityExpressionRuntime runtime, BoneKeyFrame segment) {
        return runtime.observe(INPUTS, evaluation -> segment.getLerpPoint(evaluation, 1, new Vector3f()).x);
    }
}
