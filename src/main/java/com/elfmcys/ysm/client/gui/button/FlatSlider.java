package com.elfmcys.ysm.client.gui.button;

import com.elfmcys.ysm.YesSteveModel;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraftforge.client.gui.widget.ForgeSlider;

import java.text.DecimalFormat;
import java.util.function.DoubleConsumer;

@SuppressWarnings("removal")
public class FlatSlider extends ForgeSlider implements IConfigFormsButton {
    private static final ResourceLocation BUTTON_TEXTURE =
        new ResourceLocation(YesSteveModel.MOD_ID, "texture/roulette.png");
    private static final DecimalFormat DECIMAL_FORMAT = new DecimalFormat("#.##");
    private final DoubleConsumer submit;

    public FlatSlider(int x, int y, Component prefix, double currentValue, DoubleConsumer submit, double step,
        double min, double max) {
        super(x, y, 115, 15, prefix, Component.empty(), min, max, currentValue, step, 0, true);
        this.submit = submit;
    }

    @Override
    protected void applyValue() {
        try {
            submit.accept(getValue());
        } catch (RuntimeException exception) {
            YesSteveModel.LOGGER.error(exception);
        }
    }

    @Override
    public String getValueString() {
        return DECIMAL_FORMAT.format(this.getValue());
    }

    public void setDisplayedValue(double value) {
        // Projection refresh must not write the observed value back to Molang.
        this.setValue(value);
    }

    @Override
    public void renderWidget(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
        final Minecraft mc = Minecraft.getInstance();
        guiGraphics.blitWithBorder(BUTTON_TEXTURE, this.getX(), this.getY(), 0, getTextureY() + 24, this.width,
            this.height, 200, 15, 2, 3, 2, 2);
        guiGraphics.blitWithBorder(BUTTON_TEXTURE, this.getX() + (int)(this.value * (double)(this.width - 8)),
            this.getY(), 0, getHandleTextureY() + 24, 8, this.height, 200, 15, 2, 3, 2, 2);
        renderScrollingString(guiGraphics, mc.font, 2, getFGColor() | Mth.ceil(this.alpha * 255.0F) << 24);
    }
}
