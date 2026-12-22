package com.elfmcys.ysm.client.gui.button;

import com.elfmcys.ysm.client.entity.EffectSettings;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.network.chat.Component;
import net.minecraftforge.common.ForgeConfigSpec;

public class ConfigCheckBox extends Checkbox {
    private final ForgeConfigSpec.BooleanValue configSpec;

    public ConfigCheckBox(int pX, int pY, String key, ForgeConfigSpec.BooleanValue configSpec) {
        super(pX, pY, 400, 20, Component.translatable("gui.yes_steve_model.config." + key), configSpec.get());
        this.configSpec = configSpec;
    }

    @Override
    public void onPress() {
        super.onPress();
        this.configSpec.set(!this.configSpec.get());
        EffectSettings.reload();
    }
}
