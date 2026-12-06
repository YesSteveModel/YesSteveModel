package com.elfmcys.ysm.model.resource.client.render;

import com.elfmcys.ysm.expression.aot.BooleanProgram;
import com.elfmcys.ysm.expression.aot.FloatExpression;
import com.elfmcys.ysm.expression.aot.RenderTargetExpressionModule;
import com.elfmcys.ysm.expression.aot.VoidProgram;
import com.elfmcys.ysm.expression.inventory.ModelProgramInventory.SemanticLocation;
import com.elfmcys.ysm.expression.inventory.ProgramRole;
import com.elfmcys.ysm.expression.inventory.ProgramSourcePath;
import com.elfmcys.ysm.geckolib3.core.builder.Animation;
import com.elfmcys.ysm.geckolib3.core.builder.controller.AnimationControllerData;
import com.elfmcys.ysm.geckolib3.core.builder.controller.AnimationControllerState;
import com.elfmcys.ysm.geckolib3.core.controller.transition.IBlendTransition;
import com.elfmcys.ysm.geckolib3.core.controller.transition.LinearBlendTransition;
import com.elfmcys.ysm.geckolib3.core.controller.transition.SegmentedBlendTransition;
import com.elfmcys.ysm.geckolib3.file.AnimationControllerFile;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BlendPointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.StateProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;
import com.elfmcys.ysm.util.ResourceDiagnostics;
import it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap;
import org.apache.commons.lang3.tuple.Pair;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public final class AnimationProtoMapper {
    private AnimationProtoMapper() {}

    public static Animation animation(AnimationProto source, String filePath, ProgramBinder binder) {
        return animation(source, filePath, binder, false);
    }

    public static Animation animation(AnimationProto source, String filePath, ProgramBinder binder, boolean indexed) {
        var base = ProgramSourcePath.animation(filePath, source.name());
        var animation = BakedAnimationMapper.animation(source, base, binder, indexed);
        ResourceDiagnostics.track(ResourceDiagnostics.Kind.ANIM, animation,
            base + " bones=" + animation.boneAnimations.size() + " ticks=" + animation.animationLength);
        return animation;
    }

    public static AnimationControllerFile controllerFile(AnimationControllerFileProto source, String file,
        ProgramBinder binder) {
        var filePath = ProgramSourcePath.controllerFile(file);
        var controllers = new Object2ReferenceOpenHashMap<String, AnimationControllerData>();
        for (var controller : source.controllers()) {
            var controllerPath = ProgramSourcePath.controller(filePath, controller.name());
            var states = new AnimationControllerState[controller.states().size()];
            for (var index = 0; index < states.length; index++) {
                states[index] = state(controller.states().get(index), controllerPath, binder);
            }
            controllers.put(controller.name(),
                new AnimationControllerData(controller.defaultState().orElse(""), states));
        }
        return new AnimationControllerFile(controllers);
    }

    @SuppressWarnings("unchecked")
    private static AnimationControllerState state(StateProto source, String controllerPath, ProgramBinder binder) {
        var base = ProgramSourcePath.state(controllerPath, source.name());
        var animations = new Pair[source.animations().size()];
        for (var index = 0; index < animations.length; index++) {
            var animation = source.animations().get(index);
            animations[index] =
                Pair.of(animation.name(), binder.bindBoolean(base + "/animation", ProgramRole.CONTROLLER_ANIMATION,
                    ProgramSourcePath.indexedName(animation.name(), index), animation.condition()));
        }
        var transitions = new Pair[source.transitions().size()];
        for (var index = 0; index < transitions.length; index++) {
            var transition = source.transitions().get(index);
            transitions[index] =
                Pair.of(transition.dst(), binder.bindBoolean(base + "/transition", ProgramRole.CONTROLLER_TRANSITION,
                    ProgramSourcePath.indexedName(transition.dst(), index), transition.condition()));
        }
        var onEntry = instructions(source.onEntry(), base + "/on-entry", ProgramRole.CONTROLLER_ON_ENTRY, binder);
        var onExit = instructions(source.onExit(), base + "/on-exit", ProgramRole.CONTROLLER_ON_EXIT, binder);
        var soundEffects = new String[source.soundEffects().size()];
        for (var index = 0; index < soundEffects.length; index++) {
            soundEffects[index] = source.soundEffects().get(index);
        }
        return new AnimationControllerState(source.name(), animations, transitions, soundEffects, onEntry, onExit,
            blend(source), false);
    }

    private static VoidProgram[] instructions(List<ProgramProto> source, String location, ProgramRole role,
        ProgramBinder binder) {
        var programs = new VoidProgram[source.size()];
        for (var index = 0; index < programs.length; index++) {
            programs[index] = binder.bindVoid(location, role, Integer.toString(index), source.get(index));
        }
        return programs;
    }

    private static IBlendTransition blend(StateProto source) {
        if (!source.hasBlendTransition()) {
            return new LinearBlendTransition(0);
        }
        var blend = source.blendTransition().orElseThrow();
        if (blend.hasLinearLength()) {
            return new LinearBlendTransition(blend.linearLengthUnsafe());
        }
        if (blend.points().size() < 2) {
            return new LinearBlendTransition(0);
        }
        var points = new ArrayList<BlendPointProto>();
        blend.points().forEach(points::add);
        points.sort(Comparator.comparingDouble(BlendPointProto::key));
        var times = new float[points.size()];
        var positions = new float[points.size()];
        for (var index = 0; index < points.size(); index++) {
            times[index] = points.get(index).key();
            positions[index] = points.get(index).value_();
        }
        return new SegmentedBlendTransition(times, positions);
    }

    public static ProgramBinder programBinder(RenderTargetExpressionModule module) {
        return programBinder(module, false);
    }

    public static ProgramBinder programBinder(RenderTargetExpressionModule module, boolean borrowed) {
        return new ProgramBinder() {
            private SemanticLocation location(String location, ProgramRole role, String discriminator) {
                return new SemanticLocation(module.targetId(), module.set(), location, role, discriminator, borrowed);
            }

            @Override
            public FloatExpression.Program bindFloat(String location, ProgramRole role, String discriminator,
                ProgramProto source) {
                return module.requireFloatProgram(location(location, role, discriminator), source);
            }

            @Override
            public BooleanProgram bindBoolean(String location, ProgramRole role, String discriminator,
                ProgramProto source) {
                return module.requireBooleanProgram(location(location, role, discriminator), source);
            }

            @Override
            public VoidProgram bindVoid(String location, ProgramRole role, String discriminator, ProgramProto source) {
                return module.requireVoidProgram(location(location, role, discriminator), source);
            }
        };
    }

    public interface ProgramBinder {
        FloatExpression.Program bindFloat(String location, ProgramRole role, String discriminator, ProgramProto source);

        BooleanProgram bindBoolean(String location, ProgramRole role, String discriminator, ProgramProto source);

        VoidProgram bindVoid(String location, ProgramRole role, String discriminator, ProgramProto source);
    }
}
