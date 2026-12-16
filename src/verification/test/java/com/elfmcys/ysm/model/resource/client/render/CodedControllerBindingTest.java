package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.client.animation.condition.ConditionArmor;
import com.elfmcys.ysm.client.controller.ArmorControllerDiscovery;
import com.elfmcys.ysm.client.controller.MultiControllerDiscovery;
import com.elfmcys.ysm.client.controller.ParallelControllerDiscovery;
import com.elfmcys.ysm.client.controller.ResourceAdapter;
import com.elfmcys.ysm.client.controller.SingleControllerDiscovery;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.client.entity.PlayerAnimationHostFixture;
import com.elfmcys.ysm.client.sound.instance.SoundInstanceManager;
import com.elfmcys.ysm.expression.EncodedProgramMapper;
import com.elfmcys.ysm.expression.aot.EntityExpressionRuntime;
import com.elfmcys.ysm.expression.aot.ExpressionEngineMetrics;
import com.elfmcys.ysm.expression.aot.FloatExpression;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.host.InvocationInputs;
import com.elfmcys.ysm.expression.host.TestComponentHolders;
import com.elfmcys.ysm.expression.inventory.ExpressionSet;
import com.elfmcys.ysm.geckolib3.core.PlayState;
import com.elfmcys.ysm.geckolib3.core.builder.controller.AnimationControllerData;
import com.elfmcys.ysm.geckolib3.core.controller.CodedAnimationController;
import com.elfmcys.ysm.geckolib3.core.controller.IAnimationController;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.geckolib3.model.provider.data.EntityModelData;
import com.elfmcys.ysm.model.resource.client.AnimationStore;
import com.elfmcys.ysm.model.resource.client.ModelResourcePurpose;
import com.elfmcys.ysm.model.resource.client.PlayerModelResources;
import com.elfmcys.ysm.proto.mixel.asset.model.ModelDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.StringDataProto;
import com.elfmcys.ysm.proto.mixel.asset.strings.data.UserFunctionProto;
import com.elfmcys.ysm.util.ProtoUtil;
import dev.semaweave.compilation.CompilerOptions;
import it.unimi.dsi.fastutil.objects.Object2ReferenceMap;
import it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.elfmcys.ysm.model.resource.client.render.GuiPlayerAnimationCacheTest.CONTAINER;
import static com.elfmcys.ysm.model.resource.client.render.GuiPlayerAnimationCacheTest.SETTINGS;
import static org.junit.jupiter.api.Assertions.*;

class CodedControllerBindingTest {
    private final List<String> delegated = new ArrayList<>();

    @ParameterizedTest
    @EnumSource(ModelResourcePurpose.class)
    void scriptOnlyControllersUseTheFirstDeclarationAndDelegateUnrecognizedResults(ModelResourcePurpose purpose,
        @TempDir Path root) throws Exception {
        var factory = GuiPlayerAnimationCacheTest.factory(root, new ExpressionEngineMetrics());
        var binding =
            purpose.isGui() ? factory.linkInterpreterBinding(factory.expressionBinding()) : factory.expressionBinding();
        var set = purpose.isGui() ? ExpressionSet.MAIN : ExpressionSet.FP_ARM;
        var strings =
            StringDataProto.newBuilder().addUserFunctions(handler("player_ctrl_parallel_blink-fast", "return 3;"))
                .addUserFunctions(handler("player_ctrl_pre_main_眨眼", "return 3;"))
                .addUserFunctions(handler("player_ctrl_pre_main_blink", "return 3;"))
                .addUserFunctions(handler("player_ctrl_parallel_a_ctrl_b", "return 3;"))
                .addUserFunctions(handler("fp.arm_ctrl_misc", "return 3;"))
                .addUserFunctions(handler("fp_ctrl_arm_ctrl_misc", "return ctrl.state_bypass;"))
                .addUserFunctions(handler("fp_ctrl_arm_ctrl_parallel_blink-fast", "return 3;"))
                .addUserFunctions(handler("fp.arm_ctrl_armor_head", "return ctrl.state_bypass;"))
                .addUserFunctions(handler("player_ctrl_assign", "v.count = 2; v.count = v.count + 1;"))
                .addUserFunctions(handler("player_ctrl_tail", "4.9;"))
                .addUserFunctions(handler("player_ctrl_action", "ctrl.indicate_reload();"))
                .addUserFunctions(handler("player_ctrl_branch", "1 ? { v.x = 3; };"))
                .addUserFunctions(handler("player_ctrl_normal", "9;"))
                .addUserFunctions(handler("player_ctrl_string", "v.name = '3';"))
                .addUserFunctions(handler("player_ctrl_unset", "v.missing;"))
                .addUserFunctions(handler("player_ctrl_bool", "1 == 1;"))
                .addUserFunctions(handler("player_ctrl_mixed", "0 ? {return 0;};"))
                .addUserFunctions(handler("player_ctrl_nested", "1 ? {return 0;};"))
                .addUserFunctions(handler("player_ctrl_unknown", "return 5.9;"))
                .addUserFunctions(handler("player_ctrl_early", "1 ? {return 2.9;}; return 0;"))
                .addUserFunctions(handler("player_ctrl_rejected", "q.anim_time=1;")).build();
        try (var store =
            factory.createStore(() -> false, CONTAINER, "player", set, binding, ModelDataProto.newBuilder().build(),
                strings, SETTINGS, ProtoUtil.serializeToArray(SETTINGS), purpose, CompilerOptions.DEFAULT)) {
            try (var preparation = store.prepare()) {
                preparation.initialize(AnimationStore.Index.eager(Map.of()), null, Map.of(), strings, Set.of());
            }
            assertEquals(2, store.eventHandlers().get("fp_ctrl_arm_ctrl_misc").size());
            verifyControllers(store, PlayerAnimationHostFixture.animationSubject());
        }
    }

    private void verifyControllers(AnimationStore store, Entity subject) {
        var owner = TestComponentHolders.owner(subject);
        TestComponentHolders.installProcessor(owner, RandomSource.create(1), new SoundInstanceManager());
        var components = store.prepareComponents(owner, null);
        try (var runtime = new EntityExpressionRuntime()) {
            runtime.replace(store, components);
            var event = new AnimationEvent<>(owner, 0, 0, 0, null, new EntityModelData(), null);
            var inputs = new EntityExpressionRuntime.InvocationInputs(new InvocationInputs<Entity>() {
                @Override
                public Entity entity() {
                    return subject;
                }
            });
            var controllers = discover(store.view(), owner);
            assertEquals(
                List.of("player.pre_main_Blink", "player.pre_main_眨眼", "player.parallel_a.b",
                    "player.parallel_blink-fast", "fp.arm.misc", "fp.arm.parallel_blink-fast", "fp.arm.armor_head"),
                controllers.stream().map(IAnimationController::getName).toList());
            controllers.add(controller("player.absent", owner));
            runtime.update(inputs, evaluation -> {
                for (var controller : controllers) {
                    controller.prepareResourceBinding(store.eventHandlers(), name -> null).run();
                    controller.process(event, evaluation, false);
                }
                return null;
            });
            assertEquals(List.of("fp.arm.armor_head", "player.absent"), delegated);
            runtime.update(inputs, evaluation -> {
                java.util.function.Function<String, PlayState> result = name -> evaluation
                    .codedController((FloatExpression.Program)store.eventHandlers().get("player_ctrl_" + name).get(0));
                assertEquals(PlayState.STOP, result.apply("assign"));
                assertEquals(PlayState.PAUSE, result.apply("tail"));
                assertEquals(PlayState.CONTINUE, result.apply("early"));
                assertNull(result.apply("normal"));
                assertNull(result.apply("string"));
                assertNull(result.apply("unset"));
                assertNull(result.apply("bool"));
                assertEquals(PlayState.STOP, result.apply("branch"));
                assertNull(result.apply("action"));
                assertNull(result.apply("mixed"));
                return null;
            });
            for (var name : List.of("player.unknown", "player.nested", "player.rejected")) {
                var controller = controller(name, owner);
                controller.prepareResourceBinding(store.eventHandlers(), key -> null).run();
                runtime.update(inputs, evaluation -> {
                    controller.process(event, evaluation, false);
                    return null;
                });
                assertNull(event.getCodedController());
            }
            assertFalse(store.statementWarnings().isEmpty());
            assertEquals(
                List.of("fp.arm.armor_head", "player.absent", "player.unknown", "player.nested", "player.rejected"),
                delegated);
        } finally {
            components.invalidate();
        }
    }

    private List<IAnimationController<AnimatableEntity<Entity>>> discover(AnimationStore.View animations,
        AnimatableEntity<Entity> owner) {
        var adapter = new ResourceAdapter<PlayerModelResources>() {
            public Object2ReferenceMap<String, AnimationControllerData> getControllers(PlayerModelResources model) {
                var definitions = new Object2ReferenceOpenHashMap<String, AnimationControllerData>();
                definitions.put("player.pre_main_Blink", null);
                definitions.put("player.parallel_a.b", null);
                return definitions;
            }

            public ConditionArmor getArmorCondition(PlayerModelResources model) {
                return new ConditionArmor();
            }
        };
        var results = new ArrayList<IAnimationController<AnimatableEntity<Entity>>>();
        new MultiControllerDiscovery<>("player", "pre_main", adapter, this::controller).process(null, animations)
            .create(owner, results::add);
        parallel("player", adapter).process(null, animations).create(owner, results::add);
        new SingleControllerDiscovery<>("fp.arm", "misc", null, true, adapter, this::controller)
            .process(null, animations).create(owner, results::add);
        parallel("fp.arm", adapter).process(null, animations).create(owner, results::add);
        new ArmorControllerDiscovery<AnimatableEntity<Entity>>("fp.arm", "armor", adapter,
            (name, entity, slot) -> controller(name, entity)).process(null, animations).create(owner, results::add);
        return results;
    }

    private ParallelControllerDiscovery<AnimatableEntity<Entity>, PlayerModelResources> parallel(String category,
        ResourceAdapter<PlayerModelResources> adapter) {
        return new ParallelControllerDiscovery<>(category, "parallel", true, adapter,
            (name, entity, animation) -> controller(name, entity));
    }

    private CodedAnimationController<AnimatableEntity<Entity>> controller(String name, AnimatableEntity<Entity> owner) {
        return new CodedAnimationController<>(owner, name, 0, event -> {
            delegated.add(name);
            return PlayState.STOP;
        });
    }

    private static UserFunctionProto handler(String name, String source) throws Exception {
        var program = new MolangFrontend()
            .compile(source, MolangFrontend.SourceMode.EXPRESSION, new MolangFrontend.SourceLocation(name)).program();
        return UserFunctionProto.newBuilder().setName("@" + name).setBody(EncodedProgramMapper.toProto(program))
            .build();
    }
}
