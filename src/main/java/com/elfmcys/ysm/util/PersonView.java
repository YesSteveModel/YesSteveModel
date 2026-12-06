package com.elfmcys.ysm.util;

import com.elfmcys.ysm.client.entity.IPreviewEntity;
import com.elfmcys.ysm.geckolib3.core.event.predicate.AnimationEvent;
import com.elfmcys.ysm.client.entity.AnimatableEntity;
import com.elfmcys.ysm.geckolib3.geo.RenderContext;
import net.minecraft.client.CameraType;
import net.minecraft.client.Minecraft;

public final class PersonView {
    public static boolean isFirstPersonView(AnimatableEntity<?> animatable, RenderContext context) {
        var minecraft = Minecraft.getInstance();
        return context.isWorldBody() && animatable.getEntity() == minecraft.player
            && minecraft.options.getCameraType() == CameraType.FIRST_PERSON;
    }

    public static boolean isInInventory(AnimationEvent<?> event) {
        return event.getAnimatableEntity() instanceof IPreviewEntity || event.getRenderContext().inventory();
    }
}
