package com.elfmcys.ysm.client.gui.overlay;

import com.elfmcys.ysm.client.input.ExtraPlayerConfigKey;
import com.elfmcys.ysm.client.gui.overlay.TraceOverlayRecords.DisplayRecord;
import net.minecraft.client.Minecraft;
import net.minecraft.client.StringSplitter;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.Mth;
import net.minecraftforge.client.gui.overlay.IGuiOverlay;
import net.minecraftforge.client.settings.KeyModifier;
import org.apache.logging.log4j.Level;
import org.jetbrains.annotations.NotNull;
import org.lwjgl.glfw.GLFW;

import java.text.BreakIterator;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Client HUD and layout editor with a shared buffer for cross-thread host deliveries. */
public final class TraceOverlay {
    private static final int PADDING = 3;
    private static final int HANDLE_SIZE = 8;
    private static final int MIN_WIDTH = 128;
    private static final int MIN_HEIGHT = 36;
    private static final int MAX_LINES = 12;
    private static final float FONT_SCALE_STEP = 0.125F;
    private static final int BACKGROUND = 0x4C000000;
    private static final int FRAME = 0xFFCCCCCC;
    private static final DateTimeFormatter TIME =
        DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT).withZone(ZoneId.systemDefault());
    private static final TraceOverlay INSTANCE = new TraceOverlay();

    private final TraceOverlayRecords records = new TraceOverlayRecords();
    private Bounds layout;
    private float fontScale = 0.875F;

    private TraceOverlay() {}

    public static TraceOverlay get() {
        return INSTANCE;
    }

    public boolean isVisible() {
        return records.isVisible();
    }

    /** Applies effective visibility on the client thread and closes an active editor when hidden. */
    public void setVisible(boolean visible) {
        if (records.setVisible(visible) && !visible && Minecraft.getInstance().screen instanceof LayoutEditor editor)
            editor.onClose();
    }

    public void clear() {
        records.clear();
    }

    public void accept(long timeMillis, Level level, String scope, String content) {
        records.accept(timeMillis, level, scope, content);
    }

    public IGuiOverlay getGuiOverlay() {
        return (gui, graphics, partialTick, width, height) -> {
            if (isVisible() && !(Minecraft.getInstance().screen instanceof LayoutEditor))
                render(graphics, gui.getFont(), bounds(width, height));
        };
    }

    /** Opens from the in-game layout shortcut, which has already handled its initial key press. */
    public void openEditor() {
        if (!isVisible())
            return;
        var minecraft = Minecraft.getInstance();
        if (minecraft.screen instanceof LayoutEditor editor)
            editor.onClose();
        else if (minecraft.screen == null)
            minecraft.setScreen(new LayoutEditor());
    }

    private Bounds bounds(int screenWidth, int screenHeight) {
        if (layout != null)
            return layout.clamp(screenWidth, screenHeight);
        int width = Mth.clamp(screenWidth * 2 / 3, MIN_WIDTH, 360);
        int height = 138;
        return new Bounds(screenWidth - width - 6, screenHeight - height - 40, width, height).clamp(screenWidth,
            screenHeight);
    }

    private void render(GuiGraphics graphics, Font font, Bounds bounds) {
        int lineHeight = font.lineHeight + 2;
        int textAreaWidth = bounds.width - 2 * PADDING;
        int textAreaHeight = bounds.height - 2 * PADDING;
        if (textAreaWidth < 1 || textAreaHeight < 1)
            return;

        var snapshot = records.latest(MAX_LINES);
        if (snapshot.length == 0)
            return;

        var prefixes = new String[snapshot.length];
        int widestPrefix = 1;
        for (int index = 0; index < snapshot.length; index++) {
            var prefix = prefix(snapshot[index]);
            prefixes[index] = prefix;
            widestPrefix = Math.max(widestPrefix, font.width(FormattedCharSequence.forward(prefix, Style.EMPTY)));
        }
        // The whole prefix must fit on its first row even when the selected scale would split it.
        float scale = Math.min(fontScale, textAreaWidth / (float)widestPrefix);
        int textWidth = Math.max(widestPrefix, (int)(textAreaWidth / scale));
        int lineLimit = Math.min(MAX_LINES, (int)(textAreaHeight / (lineHeight * scale)));
        if (lineLimit < 1)
            return;

        var lines = new ArrayList<Line>(lineLimit);
        var breaks = BreakIterator.getLineInstance(Locale.ROOT);
        var splitter = font.getSplitter();
        for (int index = 0; index < snapshot.length; index++) {
            lines.addAll(0,
                wrap(splitter, breaks, snapshot[index], prefixes[index], textWidth, lineLimit - lines.size()));
            if (lines.size() == lineLimit)
                break;
        }
        int widest = 0;
        for (var line : lines)
            widest = Math.max(widest, font.width(line.text));

        int x = bounds.x + PADDING;
        int y = bounds.y + PADDING;
        int bottom = y + Mth.ceil(lines.size() * lineHeight * scale);
        graphics.fill(x, y, x + Math.min(textAreaWidth, Mth.ceil(widest * scale)), bottom, BACKGROUND);
        graphics.enableScissor(x, y, x + textAreaWidth, bottom);
        var pose = graphics.pose();
        pose.pushPose();
        try {
            pose.translate(x, y, 0);
            pose.scale(scale, scale, 1.0F);
            for (int index = 0; index < lines.size(); index++) {
                var line = lines.get(index);
                graphics.drawString(font, line.text, 0, index * lineHeight, line.color, false);
            }
        } finally {
            pose.popPose();
            graphics.disableScissor();
        }
    }

    private static String prefix(DisplayRecord record) {
        return "[" + TIME.format(Instant.ofEpochMilli(record.timeMillis())) + "] [" + record.scope() + "]";
    }

    private static List<Line> wrap(StringSplitter splitter, BreakIterator breaks, DisplayRecord record, String prefix,
        int width, int lineLimit) {
        String text = prefix + " " + record.content();
        int color = record.level() == Level.ERROR ? 0xFFFF5555 : 0xFFFFFFFF;
        var lines = new ArrayList<Line>();
        breaks.setText(text);
        int start = 0;
        while (start < text.length() && lines.size() < lineLimit) {
            int end = start + splitter.plainIndexAtWidth(text.substring(start), width, Style.EMPTY);
            if (end == start) {
                end += Character.charCount(text.codePointAt(start));
            } else if (end < text.length() && text.charAt(end) != ' ') {
                int boundary = breaks.preceding(end + 1);
                if (boundary > start)
                    end = boundary;
            }
            if (start == 0)
                end = Math.max(end, prefix.length());
            // Use the literal glyphs so business text cannot override the report color with legacy formatting.
            var literal = FormattedCharSequence.forward(text.substring(start, end).stripTrailing(), Style.EMPTY);
            lines.add(new Line(literal, color));
            start = end;
            while (start < text.length() && text.charAt(start) == ' ')
                start++;
        }
        return lines;
    }

    private record Line(FormattedCharSequence text, int color) {
    }

    private record Bounds(int x, int y, int width, int height) {
        Bounds clamp(int screenWidth, int screenHeight) {
            int width = Math.min(this.width, screenWidth);
            int height = Math.min(this.height, screenHeight);
            return new Bounds(Mth.clamp(x, 0, screenWidth - width), Mth.clamp(y, 0, screenHeight - height), width,
                height);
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
        private Bounds dragOrigin;
        private double pressX;
        private double pressY;
        private boolean resizing;
        private boolean shortcutReleased;

        LayoutEditor() {
            super(Component.literal("Trace overlay layout"));
        }

        @Override
        public boolean isPauseScreen() {
            return false;
        }

        @Override
        protected void init() {
            dragOrigin = null;
        }

        @Override
        public void render(@NotNull GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
            var bounds = bounds(width, height);
            TraceOverlay.this.render(graphics, font, bounds);
            graphics.renderOutline(bounds.x, bounds.y, bounds.width, bounds.height, FRAME);
            graphics.fill(bounds.handleLeft(), bounds.handleTop(), bounds.x + bounds.width, bounds.y + bounds.height,
                FRAME);
        }

        @Override
        public boolean mouseClicked(double mouseX, double mouseY, int button) {
            var bounds = bounds(width, height);
            if (button != GLFW.GLFW_MOUSE_BUTTON_LEFT || !bounds.contains(mouseX, mouseY))
                return false;
            dragOrigin = bounds;
            pressX = mouseX;
            pressY = mouseY;
            resizing = mouseX >= bounds.handleLeft() && mouseY >= bounds.handleTop();
            return true;
        }

        @Override
        public boolean mouseDragged(double mouseX, double mouseY, int button, double deltaX, double deltaY) {
            var origin = dragOrigin;
            if (button != GLFW.GLFW_MOUSE_BUTTON_LEFT || origin == null)
                return false;
            int dx = (int)Math.round(mouseX - pressX);
            int dy = (int)Math.round(mouseY - pressY);
            if (resizing) {
                int maxWidth = width - origin.x;
                int maxHeight = height - origin.y;
                int resizedWidth = Mth.clamp(origin.width + dx, Math.min(MIN_WIDTH, maxWidth), maxWidth);
                int resizedHeight = Mth.clamp(origin.height + dy, Math.min(MIN_HEIGHT, maxHeight), maxHeight);
                layout = new Bounds(origin.x, origin.y, resizedWidth, resizedHeight);
            } else {
                layout = new Bounds(origin.x + dx, origin.y + dy, origin.width, origin.height).clamp(width, height);
            }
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
            if (delta != 0)
                fontScale = Mth.clamp(fontScale + (delta > 0 ? FONT_SCALE_STEP : -FONT_SCALE_STEP), 0.5F, 3.0F);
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
