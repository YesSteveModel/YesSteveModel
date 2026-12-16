package com.elfmcys.ysm.client.gui.overlay;

import com.elfmcys.ysm.client.input.ExtraPlayerConfigKey;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraftforge.client.gui.overlay.IGuiOverlay;
import net.minecraftforge.client.settings.KeyModifier;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.glfw.GLFW;

/** The client thread gives the HUD slot and its layout shortcut to the same overlay. */
public abstract class EditableOverlay {
    private static final int HANDLE_SIZE = 8;
    protected static final int MIN_WIDTH = 128;
    private static final int MIN_HEIGHT = 36;
    private static final float FONT_SCALE_STEP = 0.125F;
    private static final int FRAME = 0xFFCCCCCC;
    private static @Nullable EditableOverlay active;

    private final String editorTitle;
    private @Nullable LayoutEditor editor;
    private @Nullable Bounds layout;
    protected float fontScale;
    private boolean customScale;

    protected EditableOverlay(String editorTitle, float fontScale) {
        this.editorTitle = editorTitle;
        this.fontScale = fontScale;
    }

    public final boolean isVisible() {
        return active == this;
    }

    public final void show() {
        if (isVisible())
            return;
        if (active != null)
            active.hide();
        active = this;
        visibilityChanged(true);
    }

    public final void hide() {
        if (!isVisible())
            return;
        active = null;
        visibilityChanged(false);
        if (editor != null)
            editor.onClose();
    }

    protected void visibilityChanged(boolean visible) {}

    public final IGuiOverlay getGuiOverlay() {
        return (gui, graphics, partialTick, width, height) -> {
            if (isVisible() && editor == null)
                render(graphics, gui.getFont(), bounds(width, height));
        };
    }

    /** Called for the initial in-game key press. The screen handles subsequent presses. */
    public static boolean openEditor() {
        if (active == null)
            return false;
        Minecraft.getInstance().setScreen(active.new LayoutEditor());
        return true;
    }

    private Bounds bounds(int screenWidth, int screenHeight) {
        return (layout == null ? defaultBounds(screenWidth, screenHeight) : layout).clamp(screenWidth, screenHeight);
    }

    protected final boolean hasCustomBounds() {
        return layout != null;
    }

    protected final boolean hasCustomScale() {
        return customScale;
    }

    protected abstract Bounds defaultBounds(int screenWidth, int screenHeight);

    /** Return the actual editing frame when content determines the initial height. */
    protected abstract Bounds render(GuiGraphics graphics, Font font, Bounds bounds);

    public record Bounds(int x, int y, int width, int height) {
        Bounds clamp(int screenWidth, int screenHeight) {
            int width = Math.min(this.width, screenWidth);
            int height = Math.min(this.height, screenHeight);
            return new Bounds(Mth.clamp(x, 0, screenWidth - width), Mth.clamp(y, 0, screenHeight - height), width,
                height);
        }

        Bounds drag(int dx, int dy, boolean resizing, int screenWidth, int screenHeight) {
            if (!resizing)
                return new Bounds(x + dx, y + dy, width, height).clamp(screenWidth, screenHeight);
            int maxWidth = screenWidth - x;
            int maxHeight = screenHeight - y;
            return new Bounds(x, y, Mth.clamp(width + dx, Math.min(MIN_WIDTH, maxWidth), maxWidth),
                Mth.clamp(height + dy, Math.min(MIN_HEIGHT, maxHeight), maxHeight));
        }

        boolean contains(double mouseX, double mouseY) {
            return mouseX >= x && mouseX < x + width && mouseY >= y && mouseY < y + height;
        }

        int handleLeft() {
            return x + Math.max(0, width - HANDLE_SIZE);
        }

        int handleTop() {
            return y + Math.max(0, height - HANDLE_SIZE);
        }
    }

    private final class LayoutEditor extends Screen {
        private Bounds frame;
        private Bounds dragOrigin;
        private double pressX;
        private double pressY;
        private boolean resizing;
        private boolean shortcutReleased;

        LayoutEditor() {
            super(Component.literal(editorTitle));
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }

        @Override
        protected void init() {
            editor = this;
            dragOrigin = null;
            frame = bounds(width, height);
        }

        @Override
        public void removed() {
            editor = null;
        }

        @Override
        public void render(@NotNull GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
            frame = EditableOverlay.this.render(graphics, font, bounds(width, height));
            graphics.renderOutline(frame.x, frame.y, frame.width, frame.height, FRAME);
            graphics.fill(frame.handleLeft(), frame.handleTop(), frame.x + frame.width, frame.y + frame.height, FRAME);
        }

        @Override
        public boolean mouseClicked(double mouseX, double mouseY, int button) {
            if (button != GLFW.GLFW_MOUSE_BUTTON_LEFT || !frame.contains(mouseX, mouseY))
                return false;
            dragOrigin = frame;
            pressX = mouseX;
            pressY = mouseY;
            resizing = mouseX >= frame.handleLeft() && mouseY >= frame.handleTop();
            return true;
        }

        @Override
        public boolean mouseDragged(double mouseX, double mouseY, int button, double deltaX, double deltaY) {
            var origin = dragOrigin;
            if (button != GLFW.GLFW_MOUSE_BUTTON_LEFT || origin == null)
                return false;
            int dx = (int)Math.round(mouseX - pressX);
            int dy = (int)Math.round(mouseY - pressY);
            layout = origin.drag(dx, dy, resizing, width, height);
            return true;
        }

        @Override
        public boolean mouseReleased(double mouseX, double mouseY, int button) {
            if (button != GLFW.GLFW_MOUSE_BUTTON_LEFT || dragOrigin == null)
                return false;
            dragOrigin = null;
            return true;
        }

        @Override
        public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
            if (delta != 0) {
                fontScale = Mth.clamp(fontScale + (delta > 0 ? FONT_SCALE_STEP : -FONT_SCALE_STEP), 0.5F, 3.0F);
                customScale = true;
            }
            return true;
        }

        @Override
        public boolean keyReleased(int keyCode, int scanCode, int modifiers) {
            if (ExtraPlayerConfigKey.EXTRA_PLAYER_RENDER_KEY.matches(keyCode, scanCode))
                shortcutReleased = true;
            return super.keyReleased(keyCode, scanCode, modifiers);
        }

        @Override
        @SuppressWarnings("removal")
        public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
            var shortcut = ExtraPlayerConfigKey.EXTRA_PLAYER_RENDER_KEY;
            if (shortcut.matches(keyCode, scanCode) && shortcut.getKeyModifier() == KeyModifier.getActiveModifier()) {
                // Ignore repeat events from the press that opened the editor.
                if (shortcutReleased)
                    onClose();
                return true;
            }
            return super.keyPressed(keyCode, scanCode, modifiers);
        }
    }
}
