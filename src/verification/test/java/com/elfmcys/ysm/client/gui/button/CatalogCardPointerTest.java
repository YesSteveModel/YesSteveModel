package com.elfmcys.ysm.client.gui.button;

import com.elfmcys.ysm.model.domain.ModelId;
import com.elfmcys.ysm.model.selection.SelectionTarget;
import java.util.List;
import net.minecraft.client.gui.components.events.GuiEventListener;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CatalogCardPointerTest {
    @Test
    void mouseMotionOverridesKeyboardFocusWithoutAButtonPress() {
        var pointer = new CatalogCardPointer();
        var first = new Card(0);
        var second = new Card(1);
        var cards = List.of(first, second);
        assertEquals(first.target(), pointer.current(true, first, cards, 1, 0));
        pointer.mouseMoved();
        assertEquals(first.target(), pointer.current(true, first, cards, 0, 0));
        assertEquals(second.target(), pointer.current(true, first, cards, 1, 0));
        assertNull(pointer.current(true, first, cards, 2, 0));
        pointer.keyPressed();
        assertEquals(second.target(), pointer.current(true, second, cards, 0, 0));
        assertNull(pointer.current(true, null, cards, 0, 0));
    }

    private record Card(int x) implements CatalogPageFrame.Card, GuiEventListener {
        public SelectionTarget target() {
            return new SelectionTarget(ModelId.parse("fixture/model"), Integer.toString(x));
        }

        public boolean containsPointer(double mouseX, double mouseY) {
            return mouseX == x;
        }

        public CatalogModelCardState prepareFrame(float partialTick, int mouseX, int mouseY, long now) {
            throw new AssertionError("Hit testing must not prepare a resource");
        }

        public void setFocused(boolean focused) {}

        public boolean isFocused() {
            return false;
        }
    }
}
