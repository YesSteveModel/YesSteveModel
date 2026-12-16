package com.elfmcys.ysm.mixin.client;

import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(LivingEntity.class)
public interface LivingEntityAccessor {
    @Invoker("setLivingEntityFlag")
    void setFlag(int pKey, boolean pValue);

    @Accessor("lerpSteps")
    int ysm$remainingLerpSteps();

    @Accessor("lerpX")
    double ysm$lerpX();

    @Accessor("lerpY")
    double ysm$lerpY();

    @Accessor("lerpZ")
    double ysm$lerpZ();

}
