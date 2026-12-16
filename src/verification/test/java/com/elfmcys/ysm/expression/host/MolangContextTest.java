package com.elfmcys.ysm.expression.host;

import com.elfmcys.ysm.api.molang.MolangContextView;
import dev.semaweave.RoamingRole;
import java.util.List;
import net.minecraft.world.entity.Entity;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class MolangContextTest {
    @Test
    void scopesShareOneObjectAndPermissionStaysFixedUntilEnd() {
        var context = context();
        MolangContextView<Entity> read = context;
        MolangContextView<Entity> action = context;
        assertSame(read, action);
        assertFalse(context.actionAllowed());
        context.bindExpression(true);
        context.beginTopLevel(true);
        assertTrue(context.actionAllowed());
        context.endTopLevel();
        context.releaseExpression();
        assertFalse(context.actionAllowed());
        context.bindExpression(true);
        context.beginTopLevel(false);
        assertFalse(context.actionAllowed());
        context.endTopLevel();
        context.releaseExpression();
    }

    @Test
    void hostWindowIsBoundBeforeActivationAndDoesNotLeakBetweenEntries() {
        var context = context();
        context.bindExpression(false);
        context.beginTopLevel(true);
        assertFalse(context.actionAllowed());
        context.endTopLevel();
        context.releaseExpression();
        context.bindExpression(true);
        context.beginTopLevel(true);
        assertTrue(context.actionAllowed());
        context.endTopLevel();
        context.releaseExpression();
        context.bindExpression(true);
        context.beginTopLevel(false);
        assertFalse(context.actionAllowed());
        context.endTopLevel();
        context.releaseExpression();
        context.closeRound();
    }

    @Test
    void localRoamingWritesDoNotAcquireActionPermission() {
        var context = context();
        context.bindExpression(true);
        context.beginTopLevel(false);
        context.roamingState().write((short)context.roamingState().fieldNames().indexOf("shared"), 7);
        assertEquals(7F, context.roamingState().read((short)context.roamingState().fieldNames().indexOf("shared")));
        assertFalse(context.actionAllowed());
        context.endTopLevel();
        context.releaseExpression();
        context.bindExpression(false);
        context.beginTopLevel(false);
        context.roamingState().write((short)context.roamingState().fieldNames().indexOf("shared"), 9);
        assertEquals(9F, context.roamingState().read((short)context.roamingState().fieldNames().indexOf("shared")));
        assertFalse(context.actionAllowed());
        context.endTopLevel();
        context.releaseExpression();
        context.closeRound();
    }

    @Test
    void resetPreservesCapturedFailureAndReleasesTemporaryState() throws Exception {
        var context = context();
        var cause = new IllegalArgumentException("original");
        context.bindExpression(true);
        context.beginTopLevel(true);
        context.reportFailure("sample.ysm", new InvocationProvenance("target", "first", 3, 7, 9), cause);
        context.endTopLevel();
        context.releaseExpression();
        var snapshot = context.firstFailure();
        assertEquals(new InvocationProvenance("target", "first", 3, 7, 9), snapshot.provenance());
        assertSame(cause, snapshot.cause());
        context.bindExpression(true);
        context.beginTopLevel(false);
        context.endTopLevel();
        context.releaseExpression();
        assertSame(snapshot, context.firstFailure());
        context.closeRound();
        assertNull(context.firstFailure());
        for (var name : List.of("subject", "entityView", "renderView", "roamingState", "controllerContext",
            "animationContext", "originBinding")) {
            var field = MolangContext.class.getDeclaredField(name);
            field.setAccessible(true);
            assertNull(field.get(context), name);
        }
    }

    @Test
    void sampledAnimationSurvivesExpressionResetUntilTheSchedulerChangesIt() {
        var context = context();
        var first = new AnimationExecutionState();
        first.setAnimTime(2.5f);
        context.setAnimationContext(first);
        for (int program = 0; program < 2; program++) {
            context.bindExpression(true);
            context.beginTopLevel(false);
            assertEquals(2.5f, context.inputs().animation().time());
            context.endTopLevel();
            context.releaseExpression();
        }
        var second = new AnimationExecutionState();
        second.setAnimTime(7);
        context.setAnimationContext(second);
        context.bindExpression(true);
        context.beginTopLevel(false);
        assertEquals(7, context.inputs().animation().time());
        context.endTopLevel();
        context.releaseExpression();
        context.closeRound();
    }

    @Test
    void builtinAnimTimeReadsTheCurrentAnimationWithoutAllocating() {
        var context = context();
        var animation = new AnimationExecutionState();
        animation.setAnimTime(2.5f);
        context.setAnimationContext(animation);
        var publicInputs = context.inputs();
        animation.setAnimTime(3);
        assertEquals(2.5f, publicInputs.animation().time());
        var threads = (com.sun.management.ThreadMXBean)java.lang.management.ManagementFactory.getThreadMXBean();
        long thread = Thread.currentThread().getId();
        long best = Long.MAX_VALUE;
        int queries = 100_000;
        for (int pass = 0; pass < 5; pass++) {
            float sum = 0;
            long before = threads.getThreadAllocatedBytes(thread);
            for (int query = 0; query < queries; query++)
                sum += com.elfmcys.ysm.expression.host.builtin.AnimationBuiltins.animTime(context);
            best = Math.min(best, threads.getThreadAllocatedBytes(thread) - before);
            assertEquals(3f * queries, sum);
        }
        System.out.println("ANIM_TIME queries=" + queries + " allocatedBytes=" + best);
        assertEquals(0, best);
        context.closeRound();
    }

    private static MolangContext<Entity> context() {
        return MolangContext.logical(new EntityView() {}, new RenderView() {}, MolangContext.LogicalPhase.UPDATE,
            com.elfmcys.ysm.expression.TestRoamingStates.create(null, RoamingRole.PRODUCER,
                java.util.List.of("shared")));
    }
}
