package com.elfmcys.ysm.client.entity;

import com.elfmcys.ysm.expression.host.builtin.RenderBuiltins;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import com.elfmcys.ysm.geckolib3.model.provider.data.EntityModelData;
import org.junit.jupiter.api.Test;

import static com.elfmcys.ysm.client.entity.PlayerPoseSource.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class PlayerPoseSourceTest {
    @Test
    void embeddedAndStandalonePassesUseTheInstalledPoliciesIndependently() {
        assertEquals(WORLD, select(RenderContext.levelImmutable(), true, true, true));
        for (boolean level : new boolean[] {false, true}) {
            var shadow = new RenderContext(level, true, false, false, false, false, false);
            var doll = new RenderContext(level, false, false, false, true, false, false);
            var inventory = new RenderContext(level, false, false, true, false, false, false);
            assertEquals(INVENTORY, select(inventory, true, false, false));
            assertEquals(INVENTORY, select(inventory, true, true, true));
            assertEquals(WORLD, select(shadow, true, true, false));
            assertEquals(SHADOW, select(shadow, true, false, true));
            assertEquals(SHADOW, select(shadow.withImmutable(true), true, true, true));
            assertEquals(WORLD, select(shadow, false, true, true));
            assertEquals(WORLD, select(doll, true, false, true));
            assertEquals(PAPER_DOLL, select(doll, false, true, false));
            assertEquals(PAPER_DOLL, select(doll, true, true, true));
        }
    }

    @Test
    void unknownScopesCapturesAndFirstPersonBodiesStayOutsidePoseHistory() {
        assertNull(select(new RenderContext(false, false, false, false, false, false, false), true, true, true));
        assertNull(select(new RenderContext(true, false, false, true, false, true, true), true, true, true));
        assertNull(select(new RenderContext(false, true, true, false, false, false, false), true, true, true));
    }

    @Test
    void queriesFollowTheBorrowedEvaluationAcrossIndependentAndSharedRequests() {
        var builtins = new RenderBuiltins(null);
        for (var source : new PlayerPoseSource[] {SHADOW, WORLD, INVENTORY, PAPER_DOLL, WORLD}) {
            var context = source.context();
            assertEquals(source == WORLD, context.immutable());
            assertEquals(source == WORLD, context.level());
            builtins.beginEval(new AnimationEvent<>(null, 0, 0, 0, context, new EntityModelData(), null));
            try {
                assertEquals(source == SHADOW, builtins.renderingInShadow(null));
                assertEquals(source == INVENTORY, builtins.renderingInInventory(null));
                assertEquals(source == PAPER_DOLL, builtins.renderingInPaperdoll(null));
            } finally {
                builtins.endEval();
            }
        }
    }
}
