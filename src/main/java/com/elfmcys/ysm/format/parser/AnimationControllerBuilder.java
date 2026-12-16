package com.elfmcys.ysm.format.parser;

import com.elfmcys.ysm.format.parser.pojo.controller.AnimationController;
import com.elfmcys.ysm.format.parser.pojo.controller.AnimationControllerFile;
import com.elfmcys.ysm.format.parser.pojo.controller.State;
import com.elfmcys.ysm.expression.frontend.MolangFrontend;
import com.elfmcys.ysm.expression.inventory.ProgramSourcePath;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationReferenceProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BlendPointProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BlendTransitionProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.StateProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.TransitionProto;
import com.elfmcys.ysm.proto.mixel.common.ProgramProto;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

public class AnimationControllerBuilder {
    private final MolangFrontend frontend;
    private final boolean historicalInstructions;
    private final boolean mergeInstructions;
    private final Consumer<MolangFrontend.SourceFailure> diagnostics;

    private AnimationControllerBuilder(MolangFrontend frontend, boolean historicalInstructions,
        boolean mergeInstructions, Consumer<MolangFrontend.SourceFailure> diagnostics) {
        this.frontend = frontend;
        this.historicalInstructions = historicalInstructions;
        this.mergeInstructions = mergeInstructions;
        this.diagnostics = diagnostics;
    }

    public static AnimationControllerFileProto build(AnimationControllerFile pojo) {
        return build(pojo, new MolangFrontend(), "controller", false, false, warning -> {
        });
    }

    static AnimationControllerFileProto build(AnimationControllerFile pojo, MolangFrontend frontend, String sourceName,
        boolean historicalInstructions, boolean mergeInstructions, Consumer<MolangFrontend.SourceFailure> diagnostics) {
        var builder = new AnimationControllerBuilder(frontend, historicalInstructions, mergeInstructions, diagnostics);
        var result = AnimationControllerFileProto.newBuilder();
        var entries = new ArrayList<>(pojo.animationControllers.entrySet());
        entries.sort(java.util.Map.Entry.comparingByKey());
        var filePath = sourceName + "#controller";
        for (var entry : entries) {
            try {
                result.addControllers(builder.toProto(entry.getKey(), entry.getValue(),
                    ProgramSourcePath.controller(filePath, entry.getKey())));
            } catch (RuntimeException failure) {
                throw RawModelSource.atField("animation_controllers." + entry.getKey(), failure);
            }
        }
        return result.build();
    }

    private AnimationControllerProto toProto(String name, AnimationController src, String location) {
        var dst = AnimationControllerProto.newBuilder().setName(name)
            .setDefaultState(Objects.requireNonNullElse(src.initialState, "default"));
        var states = new ArrayList<>(src.states.entrySet());
        states.sort(java.util.Map.Entry.comparingByKey());
        for (var state : states) {
            try {
                dst.addStates(
                    toProto(state.getKey(), state.getValue(), ProgramSourcePath.state(location, state.getKey())));
            } catch (RuntimeException failure) {
                throw RawModelSource.atField("states." + state.getKey(), failure);
            }
        }
        return dst.build();
    }

    private StateProto toProto(String name, State src, String location) {
        var dst = StateProto.newBuilder().setName(name);
        for (var index = 0; index < src.animations.size(); index++) {
            var animation = src.animations.get(index);
            var condition = Objects.requireNonNullElse(animation.condition, "");
            dst.addAnimations(
                AnimationReferenceProto.newBuilder().setName(Objects.requireNonNullElse(animation.name, ""))
                    .setCondition(FrontendPrograms.compile(frontend, condition.isBlank() ? "true" : condition,
                        MolangFrontend.SourceMode.EXPRESSION, location + "/animation/" + index, diagnostics))
                    .build());
        }
        for (var index = 0; index < src.transitions.size(); index++) {
            var transition = src.transitions.get(index);
            dst.addTransitions(TransitionProto.newBuilder().setDst(transition.destStateName)
                .setCondition(FrontendPrograms.compile(frontend, transition.condition,
                    MolangFrontend.SourceMode.EXPRESSION, location + "/transition/" + index, diagnostics))
                .build());
        }
        dst.addAllOnEntry(instructions(src.onEntry, location + "/on_entry"));
        dst.addAllOnExit(instructions(src.onExit, location + "/on_exit"));
        for (var sound : src.soundEffects) {
            dst.addSoundEffects(sound.effect);
        }
        if (src.blendTransition != null) {
            var blend = BlendTransitionProto.newBuilder();
            if (src.blendTransition.linearLength != null) {
                blend.setLinearLength(src.blendTransition.linearLength);
            } else {
                for (var point : src.blendTransition.points.entrySet()) {
                    blend.addPoints(
                        BlendPointProto.newBuilder().setKey(point.getKey()).setValue(point.getValue()).build());
                }
            }
            dst.setBlendTransition(blend.build());
        }
        return dst.build();
    }

    private List<ProgramProto> instructions(List<String> sources, String location) {
        if (sources.stream().anyMatch(Objects::isNull)) {
            sources = sources.stream().map(source -> Objects.requireNonNullElse(source, "")).toList();
        }
        // Controllers join adjacent items without the trailing newline added by the timeline reader.
        if (mergeInstructions && sources.size() > 1) {
            sources = List.of(String.join("\n", sources));
        }
        return FrontendPrograms.compileInstructions(frontend, sources, historicalInstructions, location, diagnostics);
    }
}
