package com.elfmcys.ysm.geckolib3.core.controller;

import com.elfmcys.ysm.expression.frontend.MolangFrontend.SourceMode;
import com.elfmcys.ysm.geckolib3.core.controller.AnimationPlaybackTest.Playback;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerFileProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationControllerProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.AnimationReferenceProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneAnimationProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.BoneKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.EasingType;
import com.elfmcys.ysm.proto.mixel.asset.model.data.ExpressionValueProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.InstructionKeyFrameProto;
import com.elfmcys.ysm.proto.mixel.asset.model.data.LoopType;
import com.elfmcys.ysm.proto.mixel.asset.model.data.StateProto;

import java.nio.file.Path;

import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import static com.elfmcys.ysm.geckolib3.core.controller.AnimationPlaybackTest.program;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@EnabledIfSystemProperty(named = "ysm.renderTargetPreparation", matches = "true")
class GuiSegmentAnimationPlaybackTest {
    @Test
    void beginningTransitionTargetsFirstPreAndPlaybackContinuesFromFirstPost(@TempDir Path root) throws Exception {
        var track = BoneAnimationProto.newBuilder().setBoneName("root").addPosition(position(6, 20, 24))
            .addPosition(position(2, 8, 12));
        var clip = clip(8, track).build();

        try (var playback = new Playback(root, 0.2f, clip)) {
            assertEquals(0f, playback.advance(0, 1, true).position());
            assertEquals(4f, playback.advance(2, 1, true).position());
            assertEquals(8f, playback.advance(4, 1, true).position());
            assertEquals(8f, playback.advance(5, 1, true).position());
            assertEquals(12f, playback.advance(6, 1, true).position());
            assertEquals(16f, playback.advance(8, 1, true).position());
            assertEquals(24f, playback.advance(10, 1, true).position());
        }
    }

    @Test
    void duplicateEndpointKeepsEachPlayersOwnHistory(@TempDir Path root) throws Exception {
        var track = BoneAnimationProto.newBuilder().setBoneName("root").addPosition(position(4, 60, 70))
            .addPosition(position(2, 20, 26)).addPosition(position(0, 1, 10)).addPosition(position(4, 90, 95));
        var clip = clip(8, track).build();

        try (var playback = new Playback(root, 0, clip)) {
            var second = playback.newCodedController("second", 0);
            try {
                assertEquals(10f, playback.advance(0, 1, true).position());
                assertEquals(10f, playback.advance(second, 0, 1, true).position());
                assertEquals(26f, playback.advance(second, 2, 1, true).position());
                assertEquals(43f, playback.advance(second, 3, 1, true).position());
                assertEquals(95f, playback.advance(4, 1, true).position());
                assertEquals(70f, playback.advance(second, 4, 1, true).position());
            } finally {
                second.clear();
            }
        }
    }

    @Test
    void distantJumpsAndLoopWrapPreserveFractionalRemainder(@TempDir Path root) throws Exception {
        var track = BoneAnimationProto.newBuilder().setBoneName("root");
        for (int tick = 0; tick <= 32; tick += 2) {
            track.addPosition(BoneKeyFrameProto.newBuilder().setStartTick(tick).addPre(number(tick * tick)).build());
        }
        var clip = clip(32, track).setLoop(LoopType.LOOP).build();

        try (var playback = new Playback(root, 0, clip)) {
            assertEquals(0f, playback.advance(0, 1, true).position());
            assertEquals(651f, playback.advance(25.5f, 1, true).position());
            assertEquals(31f, playback.advance(5.5f, 1, true).position());
            assertEquals(757f, playback.advance(27.5f, 1, true).position());
            assertEquals(21f, playback.advance(68.5f, 1, true).position());
            assertEquals(21f, playback.observe().position());
            assertEquals(31f, playback.advance(69.5f, 1, true).position());
        }
    }

    @Test
    void catmullRomUsesTheFourSidedValuesFromUnsortedSourceFrames(@TempDir Path root) throws Exception {
        var track = BoneAnimationProto.newBuilder().setBoneName("root")
            .addPosition(BoneKeyFrameProto
                .newBuilder().setStartTick(8).addPre(expression("return 44;")).addPost(number(72)).build())
            .addPosition(position(6, 32, 50))
            .addPosition(BoneKeyFrameProto.newBuilder().setStartTick(0).addPre(number(6))
                .addPost(expression("return 20;")).build())
            .addPosition(BoneKeyFrameProto.newBuilder().setStartTick(2).setEasingType(EasingType.CATMULLROM)
                .addPre(number(0)).addPost(number(8)).build());
        var clip = clip(8, track).build();

        try (var playback = new Playback(root, 0, clip)) {
            assertEquals(20f, playback.advance(0, 1, true).position());
            assertEquals(8f, playback.advance(2, 1, true).position());
            // The midpoint weights are (-1, 9, 9, -1) / 16 for (20, 8, 32, 44).
            assertEquals(18.5f, playback.advance(4, 1, true).position());
            assertEquals(50f, playback.advance(6, 1, true).position());
            assertEquals(72f, playback.advance(8, 1, true).position());
        }
    }

    @Test
    void cachedRotationSegmentReadsCurrentValuesAndConvertsEachAxis(@TempDir Path root) throws Exception {
        var track = BoneAnimationProto.newBuilder().setBoneName("root")
            .addRotation(
                BoneKeyFrameProto.newBuilder().setStartTick(8).addPre(number(80), number(-24), number(96)).build())
            .addRotation(BoneKeyFrameProto.newBuilder().setStartTick(0)
                .addPre(expression("return v.angle;"), expression("return v.angle*2;"), expression("return v.angle*3;"))
                .build());
        var clip = clip(8, track).addInstructionKeyframes(instruction(0, "v.angle=24;"))
            .addInstructionKeyframes(instruction(3, "v.angle=64;")).build();

        try (var playback = new Playback(root, 0, clip)) {
            assertRotation(-24, -48, 72, playback.advance(0, 1, true).rotation());
            assertRotation(-38, -30, 78, playback.advance(2, 1, true).rotation());
            assertRotation(-70, -71, 156, playback.advance(3, 1, true).rotation());
            // Revisiting the same time isolates the changed script state from interpolation progress.
            assertRotation(-68, -90, 168, playback.advance(2, 1, true).rotation());
        }
    }

    @Test
    void bedrockLayersContributeCurrentBlendWeightsAndRespectConditions(@TempDir Path root) throws Exception {
        var base = BoneAnimationProto.newBuilder().setBoneName("root").addPosition(position(0, 2, 4))
            .addPosition(position(8, 12, 12));
        var overlay = BoneAnimationProto.newBuilder().setBoneName("root").addPosition(position(0, 3, 6))
            .addPosition(position(8, 14, 14));
        var baseClip = clip(8, base).setBlendWeight(expression("return v.weight;"))
            .addInstructionKeyframes(instruction(0, "v.weight=0.5;"))
            .addInstructionKeyframes(instruction(4, "v.weight=0.75;")).build();
        var overlayClip = clip(8, overlay).setName("overlay").setBlendWeight(number(0.25f)).build();
        var state = StateProto.newBuilder().setName("playing")
            .addAnimations(AnimationReferenceProto.newBuilder().setName("clip")
                .setCondition(program("return 1;", SourceMode.EXPRESSION)).build())
            .addAnimations(AnimationReferenceProto.newBuilder().setName("overlay")
                .setCondition(program("return q.delta_time<0.075;", SourceMode.EXPRESSION)).build());
        var definitions = AnimationControllerFileProto.newBuilder().addControllers(AnimationControllerProto.newBuilder()
            .setName("playback").setDefaultState("playing").addStates(state.build()).build()).build();

        try (var playback = new Playback(root, true, 0, definitions, baseClip, overlayClip)) {
            assertEquals(3.5f, playback.advance(0, 1, true).position());
            assertEquals(8.5f, playback.advance(4, 1, true).position());
            assertEquals(6.75f, playback.advance(5, 2, true).position());
        }
    }

    private static AnimationProto.Builder clip(float length, BoneAnimationProto.Builder track) {
        return AnimationProto.newBuilder().setName("clip").setLength(length).setLoop(LoopType.HOLD_ON_LAST_FRAME)
            .addBoneAnimations(track.build());
    }

    private static BoneKeyFrameProto position(float tick, float pre, float post) {
        return BoneKeyFrameProto.newBuilder().setStartTick(tick).addPre(number(pre)).addPost(number(post)).build();
    }

    private static InstructionKeyFrameProto instruction(float tick, String source) throws Exception {
        return InstructionKeyFrameProto.newBuilder().setStartTick(tick)
            .addPrograms(program(source, SourceMode.INSTRUCTION)).build();
    }

    private static ExpressionValueProto expression(String source) throws Exception {
        return ExpressionValueProto.newBuilder().setProgram(program(source, SourceMode.EXPRESSION)).build();
    }

    private static ExpressionValueProto number(float value) {
        return ExpressionValueProto.newBuilder().setNum(value).build();
    }

    private static void assertRotation(float xDegrees, float yDegrees, float zDegrees, Vector3f actual) {
        assertNotNull(actual);
        assertEquals(Math.toRadians(xDegrees), actual.x(), 0.000001);
        assertEquals(Math.toRadians(yDegrees), actual.y(), 0.000001);
        assertEquals(Math.toRadians(zDegrees), actual.z(), 0.000001);
    }
}
