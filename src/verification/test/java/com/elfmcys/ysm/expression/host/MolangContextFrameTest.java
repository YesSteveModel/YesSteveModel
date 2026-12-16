package com.elfmcys.ysm.expression.host;

import dev.semaweave.ExecutionLimits;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class MolangContextFrameTest {
    private static final ExecutionLimits LIMITS = new ExecutionLimits(1);

    @Test
    void roundCloseReleasesCapturedSubjectInputs() {
        var context = frame();
        var draft = new SubjectSample.Draft();
        draft.position(17, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        context.captureSubjectInputs(draft.freeze());
        assertEquals(17, context.subjectSample().position(0));
        context.closeRound();
        org.junit.jupiter.api.Assertions.assertSame(SubjectSample.MISSING, context.subjectSample());
        org.junit.jupiter.api.Assertions.assertSame(PlayerQueryProjection.MISSING, context.playerProjection());
    }

    @Test
    void failureReportsContainTopLevelIdentityAndOriginalThrowable() {
        var frame = frame();
        try (var logs = new com.elfmcys.ysm.testutil.LogCapture(com.elfmcys.ysm.YesSteveModel.LOGGER)) {
            frame.beginTopLevel(false);
            frame.reportFailure("sample.ysm", PROVENANCE, new IllegalStateException("original-cause"));
            var messages = logs.events().stream().map(event -> event.getMessage().getFormattedMessage()).toList();
            assertEquals(1, messages.size());
            assertEquals(org.apache.logging.log4j.Level.DEBUG, logs.events().get(0).getLevel());
            assertTrue(messages.get(0)
                .contains("sample.ysm / " + PROVENANCE.targetId() + " / " + PROVENANCE.programLocation()));
            assertEquals("original-cause", logs.events().get(0).getThrown().getMessage());
        }
    }

    @Test
    void depthFailureReportUsesTopLevelProvenance() {
        assertDepthFailure(frame -> {
            frame.enterUserFunction();
            frame.enterUserFunction();
        });
    }

    @Test
    void recursionAndTopLevelScopesAreBalancedAndReusable() {
        var frame = frame();
        frame.beginTopLevel(false);
        frame.enterUserFunction();
        assertThrows(MolangContext.UserFunctionDepthExceeded.class, frame::enterUserFunction);
        frame.exitUserFunction();
        frame.endTopLevel();

        frame.beginTopLevel(false);
        frame.enterUserFunction();
        frame.exitUserFunction();
        frame.endTopLevel();
        frame.releaseExpression();
    }

    @Test
    void topLevelResetAndEntityIsolationKeepIndependentDepth() {
        var first = frame();
        var other = frame();
        first.beginTopLevel(false);
        first.enterUserFunction();
        assertThrows(MolangContext.UserFunctionDepthExceeded.class, first::enterUserFunction);
        other.beginTopLevel(false);
        other.enterUserFunction();
        other.exitUserFunction();
        other.endTopLevel();
        first.endTopLevel();
        first.beginTopLevel(false);
        first.enterUserFunction();
        first.exitUserFunction();
        first.endTopLevel();
    }

    @Test
    void diceRetainLegacySampling() {
        var random = net.minecraft.util.RandomSource.create(41);
        var expected = net.minecraft.util.RandomSource.create(41);
        var owner = TestComponentHolders.<net.minecraft.world.entity.Entity>owner(null);
        TestComponentHolders.installProcessor(owner, random,
            new com.elfmcys.ysm.client.sound.instance.SoundInstanceManager());
        var dice = new com.elfmcys.ysm.expression.host.builtin.RandomBuiltins(owner);
        var frame = frame();
        frame.configureLimits(new ExecutionLimits(1));
        frame.beginTopLevel(false);
        assertEquals(2 + expected.nextFloat() * 3 + 2 + expected.nextFloat() * 3, dice.roll(frame, 2.9f, 5, 2),
            0.000001f);
        assertEquals(expected.nextFloat(), dice.dieRoll(frame, 1, 0, 1));
        assertEquals(16f, dice.dieRollInteger(frame, 4, 4, 5));
        frame.endTopLevel();

        frame.beginTopLevel(false);
        assertEquals(8f, dice.rolli(frame, 1.5f, 5, 4));
        assertEquals(12f, dice.dieRollInteger(frame, 3, 4.9f, 4.1f));
        frame.endTopLevel();
        frame.releaseExpression();
        frame.closeRound();
    }

    @Test
    void diceBoundWorkAndPreserveWideSamplesAndTotals() {
        var random = net.minecraft.util.RandomSource.create(41);
        var expected = net.minecraft.util.RandomSource.create(41);
        var owner = TestComponentHolders.<net.minecraft.world.entity.Entity>owner(null);
        TestComponentHolders.installProcessor(owner, random,
            new com.elfmcys.ysm.client.sound.instance.SoundInstanceManager());
        var dice = new com.elfmcys.ysm.expression.host.builtin.RandomBuiltins(owner);
        var frame = frame();
        frame.beginTopLevel(false);
        assertEquals(0f, dice.rolli(frame, -1, 0, 2));
        assertEquals(0f, dice.roll(frame, 0, 0, 2));
        assertEquals(6_000_000_000f, dice.rolli(frame, 3, 2_000_000_000f, 2_000_000_000f));
        long offset = (expected.nextLong() >>> 1) % 0xffff_ffffL;
        assertEquals((float)(Integer.MIN_VALUE + offset),
            dice.dieRollInteger(frame, 1, Float.MAX_VALUE, -Float.MAX_VALUE));
        float sample = (float)((expected.nextFloat() * 2.0d - 1) * Float.MAX_VALUE);
        assertEquals(sample, dice.dieRoll(frame, 1, -Float.MAX_VALUE, Float.MAX_VALUE));
        long total = 6_000_000_000L + expected.nextInt(128) + expected.nextInt(128) + expected.nextInt(128);
        assertEquals((float)total, dice.dieRollInteger(frame, 3, 2_000_000_000f, 2_000_000_128f));
        assertEquals(1024f, dice.rolli(frame, Float.MAX_VALUE, 1, 2));
        assertEquals(1024f, dice.roll(frame, Float.MAX_VALUE, 1, 1));
        random.setSeed(0);
        expected.setSeed(0);
        double partial = 0;
        for (int i = 0; i < 2; i++)
            partial += (float)((expected.nextFloat() * 2.0d - 1) * Float.MAX_VALUE);
        assertTrue(partial > Float.MAX_VALUE);
        partial += (float)((expected.nextFloat() * 2.0d - 1) * Float.MAX_VALUE);
        assertTrue(Float.isFinite((float)partial));
        assertEquals((float)partial, dice.dieRoll(frame, 3, -Float.MAX_VALUE, Float.MAX_VALUE));
        frame.endTopLevel();
        frame.releaseExpression();
        frame.closeRound();
    }

    private static void assertDepthFailure(java.util.function.Consumer<MolangContext<?>> body) {
        var frame = frame();
        frame.beginTopLevel(false);
        var failure = assertThrows(MolangContext.UserFunctionDepthExceeded.class, () -> body.accept(frame));
        assertEquals(LIMITS.maxUserFunctionDepth(), failure.maximum());
        try (var logs = new com.elfmcys.ysm.testutil.LogCapture(com.elfmcys.ysm.YesSteveModel.LOGGER)) {
            frame.reportFailure("sample.ysm", PROVENANCE, failure);
            assertEquals(1, logs.events().size());
            var event = logs.events().get(0);
            assertTrue(event.getMessage().getFormattedMessage().startsWith("Molang user-function depth exhausted:"));
            assertTrue(event.getMessage().getFormattedMessage().contains("maximum 1"));
            assertTrue(event.getMessage().getFormattedMessage()
                .contains("sample.ysm / " + PROVENANCE.targetId() + " / " + PROVENANCE.programLocation()));
            assertEquals(failure, event.getThrown());
        }
    }

    private static MolangContext<net.minecraft.world.entity.Entity> frame() {
        var context = MolangContext.observation(ENTITY_VIEW, RENDER_VIEW,
            com.elfmcys.ysm.expression.TestRoamingStates.create(null, dev.semaweave.RoamingRole.CONSUMER));
        context.configureLimits(LIMITS);
        context.bindExpression(true);
        return context;
    }

    private static final InvocationProvenance PROVENANCE = new InvocationProvenance("target", "program", 5, 7, 9);
    private static final EntityView ENTITY_VIEW = new EntityView() {};
    private static final RenderView RENDER_VIEW = new RenderView() {};

}
