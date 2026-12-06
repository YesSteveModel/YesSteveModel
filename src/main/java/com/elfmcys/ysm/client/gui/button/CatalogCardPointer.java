package com.elfmcys.ysm.client.gui.button;

import com.elfmcys.ysm.model.selection.SelectionTarget;
import java.util.List;
import net.minecraft.client.gui.components.events.GuiEventListener;
import org.jetbrains.annotations.Nullable;

public final class CatalogCardPointer {
    // Minecraft changes its last input type on mouse press, but hovering needs no click.
    private boolean mouseMovedSinceKey;

    public void mouseMoved() {
        mouseMovedSinceKey = true;
    }

    public void keyPressed() {
        mouseMovedSinceKey = false;
    }

    public boolean usesKeyboard(boolean keyboard) {
        return !mouseMovedSinceKey && keyboard;
    }

    public @Nullable SelectionTarget current(boolean keyboard, @Nullable GuiEventListener focused,
        List<? extends CatalogPageFrame.Card> cards, double mouseX, double mouseY) {
        if (usesKeyboard(keyboard))
            return focused instanceof CatalogPageFrame.Card card ? card.target() : null;
        return cards.stream().filter(card -> card.containsPointer(mouseX, mouseY)).map(CatalogPageFrame.Card::target)
            .findFirst().orElse(null);
    }
}
