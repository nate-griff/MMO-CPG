package dev.nategriff.mmocpg.gui;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ConfirmLinkScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.item.ItemStack;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Optional;

/**
 * Where everything on the vault screen goes, and the drawing its tabs share: a
 * chest-style panel with a grid of item slots on the left and the chosen item's
 * details on the right.
 *
 * <p>All numbers come from the screen's size alone, so they can be checked in a
 * unit test. The panel fits Minecraft's smallest scaled screen, 320 by 240, and
 * grows by a row of slots or so on taller ones.
 */
record Chest(int left, int top, int width, int height) {
    static final int COLUMNS = 9;
    static final int SLOT = 18;
    private static final int MAX_WIDTH = 312;
    private static final int MIN_HEIGHT = 200;
    private static final int MAX_HEIGHT = 262;
    private static final int PADDING = 8;
    private static final int TITLE_TOP = 6;
    private static final int TABS_TOP = 17;
    private static final int CONTROLS_TOP = 37;
    private static final int GRID_TOP = 57;
    /** Below the grid: two lines of status and the bottom row of buttons. */
    private static final int FOOTER = 52;
    private static final int BOTTOM_ROW = 22;
    private static final int MIN_ROWS = 3;
    private static final int SCROLLBAR_GAP = 2;
    private static final int DETAIL_GAP = 10;

    static final int BUTTON_HEIGHT = 16;
    static final int LINE = 10;

    static final int TEXT = 0xFF303030;
    static final int MUTED = 0xFF5A5A5A;
    static final int ERROR = 0xFF9B0000;
    static final int SUCCESS = 0xFF14521A;
    static final int COINS = 0xFF6B4E00;
    static final int SELECTED = 0xFFFFE640;
    private static final int PANEL = 0xFFC6C6C6;
    private static final int LIGHT = 0xFFFFFFFF;
    private static final int SHADE = 0xFF555555;
    private static final int EDGE = 0xFF000000;
    private static final int INSET = 0xFFB0B0B0;

    static Chest of(int screenWidth, int screenHeight) {
        int width = Math.min(MAX_WIDTH, screenWidth - 4);
        int height = Math.max(MIN_HEIGHT, Math.min(MAX_HEIGHT, screenHeight - 4));
        return new Chest((screenWidth - width) / 2, (screenHeight - height) / 2, width, height);
    }

    int right() {
        return left + width;
    }

    int bottom() {
        return top + height;
    }

    int innerLeft() {
        return left + PADDING;
    }

    int innerWidth() {
        return width - 2 * PADDING;
    }

    int titleY() {
        return top + TITLE_TOP;
    }

    int tabsY() {
        return top + TABS_TOP;
    }

    int controlsY() {
        return top + CONTROLS_TOP;
    }

    int gridX() {
        return left + PADDING;
    }

    int gridY() {
        return top + GRID_TOP;
    }

    int rows() {
        return Math.max(MIN_ROWS, (height - GRID_TOP - FOOTER) / SLOT);
    }

    /** How many slots are on screen at once. */
    int cells() {
        return rows() * COLUMNS;
    }

    int gridWidth() {
        return COLUMNS * SLOT;
    }

    int gridHeight() {
        return rows() * SLOT;
    }

    int gridBottom() {
        return gridY() + gridHeight();
    }

    int cellX(int cell) {
        return gridX() + (cell % COLUMNS) * SLOT;
    }

    int cellY(int cell) {
        return gridY() + (cell / COLUMNS) * SLOT;
    }

    int scrollbarX() {
        return gridX() + gridWidth() + SCROLLBAR_GAP;
    }

    int detailX() {
        return gridX() + gridWidth() + DETAIL_GAP;
    }

    int detailWidth() {
        return right() - PADDING - detailX();
    }

    int statusY() {
        return gridBottom() + 3;
    }

    int bottomRowY() {
        return bottom() - BOTTOM_ROW;
    }

    // ---- Buttons under the details box ----

    /** Top of button {@code i} of {@code count} stacked at the foot of the grid's height, right of the grid. */
    int detailButtonY(int i, int count) {
        return gridBottom() - (count - i) * (BUTTON_HEIGHT + 2) - 2;
    }

    /**
     * Where the details box ends. With buttons it stops above them: the box is
     * drawn after the widgets, so a button inside it would be painted over.
     */
    int detailBottom(int buttons) {
        return buttons == 0 ? gridBottom() : detailButtonY(0, buttons) - 2;
    }

    // ---- Scrolling a grid ----

    /**
     * Keeps a scrolled grid on a row boundary and inside the list. The offset
     * counts items; with one column this is {@link ScrollWindow#clamp}.
     */
    static int clampOffset(int offset, int total, int visible, int columns) {
        int fullRows = (total + columns - 1) / columns;
        int max = Math.max(0, fullRows * columns - visible);
        int aligned = offset - Math.floorMod(offset, columns);
        return Math.max(0, Math.min(aligned, max));
    }

    /** How many items are on screen at this offset. */
    static int shown(int offset, int total, int visible) {
        return Math.max(0, Math.min(visible, total - offset));
    }

    void drawScrollbar(GuiGraphicsExtractor graphics, int offset, int visible, int total, int columns) {
        int fullRows = (total + columns - 1) / columns;
        ScrollWindow.drawAt(graphics, scrollbarX(), gridY(), gridHeight(), offset / columns, visible / columns, fullRows);
    }

    // ---- Drawing ----

    void drawPanel(GuiGraphicsExtractor graphics) {
        graphics.fill(left - 1, top - 1, right() + 1, bottom() + 1, EDGE);
        graphics.fill(left, top, right(), bottom(), PANEL);
        graphics.fill(left, top, right() - 1, top + 2, LIGHT);
        graphics.fill(left, top, left + 2, bottom() - 1, LIGHT);
        graphics.fill(left + 1, bottom() - 2, right(), bottom(), SHADE);
        graphics.fill(right() - 2, top + 1, right(), bottom(), SHADE);
    }

    /** The slots that hold nothing, so that the grid looks like a chest's. */
    void drawEmptySlots(GuiGraphicsExtractor graphics, int from) {
        for (int cell = Math.max(0, from); cell < cells(); cell++) {
            drawSlot(graphics, cellX(cell), cellY(cell));
        }
    }

    static void drawSlot(GuiGraphicsExtractor graphics, int x, int y) {
        graphics.fill(x, y, x + SLOT, y + SLOT, 0xFF8B8B8B);
        graphics.fill(x, y, x + SLOT - 1, y + 1, 0xFF373737);
        graphics.fill(x, y, x + 1, y + SLOT - 1, 0xFF373737);
        graphics.fill(x + 1, y + SLOT - 1, x + SLOT, y + SLOT, LIGHT);
        graphics.fill(x + SLOT - 1, y + 1, x + SLOT, y + SLOT, LIGHT);
    }

    /** The box on the right, with the item's picture and name. Returns where the lines under them start. */
    int drawDetail(GuiGraphicsExtractor graphics, Font font, ItemStack icon, String name) {
        return drawDetail(graphics, font, icon, name, 0);
    }

    /** The same box, leaving room under it for that many buttons. */
    int drawDetail(GuiGraphicsExtractor graphics, Font font, ItemStack icon, String name, int buttons) {
        int x = detailX();
        int y = gridY();
        int bottom = detailBottom(buttons);
        graphics.fill(x, y, x + detailWidth(), bottom, INSET);
        graphics.fill(x, y, x + detailWidth(), y + 1, SHADE);
        graphics.fill(x, y, x + 1, bottom, SHADE);
        if (icon == null) {
            drawWrapped(graphics, font, name, x + 4, y + 5, detailWidth() - 8, 8, MUTED);
            return y + 5;
        }
        graphics.item(icon, x + 4, y + 4);
        int lines = drawWrapped(graphics, font, name, x + 24, y + 4, detailWidth() - 27, 3, TEXT);
        return y + 4 + Math.max(18, lines * LINE) + 2;
    }

    /** Draws at most {@code maxLines} of {@code text} and returns how many it drew. */
    static int drawWrapped(
        GuiGraphicsExtractor graphics, Font font, String text, int x, int y, int width, int maxLines, int color
    ) {
        List<FormattedCharSequence> lines = font.split(FormattedText.of(text), width);
        int count = Math.min(lines.size(), Math.max(0, maxLines));
        for (int i = 0; i < count; i++) {
            graphics.text(font, lines.get(i), x, y + i * LINE, color, false);
        }
        return count;
    }

    /**
     * A message under the grid. A long one, such as a report of what was not
     * sold and why, grows upwards over the grid so that all of it can be read.
     */
    void drawStatus(GuiGraphicsExtractor graphics, Font font, List<Status> messages) {
        List<FormattedCharSequence> lines = new java.util.ArrayList<>();
        List<Integer> colors = new java.util.ArrayList<>();
        for (Status message : messages) {
            if (message.text() == null || message.text().isEmpty()) {
                continue;
            }
            for (FormattedCharSequence line : font.split(FormattedText.of(message.text()), innerWidth() - 4)) {
                lines.add(line);
                colors.add(message.color());
            }
        }
        if (lines.isEmpty()) {
            return;
        }
        int floor = bottomRowY() - 2;
        int count = Math.min(lines.size(), (floor - controlsY()) / LINE);
        int y = Math.min(statusY(), floor - count * LINE);
        if (y < statusY()) {
            graphics.nextStratum();
            graphics.fill(innerLeft(), y - 2, innerLeft() + innerWidth(), y + count * LINE, 0xF0E6E6E6);
        }
        for (int i = 0; i < count; i++) {
            graphics.text(font, lines.get(i), innerLeft() + 2, y + i * LINE, colors.get(i), false);
        }
    }

    record Status(String text, int color) {}

    static void drawText(GuiGraphicsExtractor graphics, Font font, String text, int x, int y, int color) {
        graphics.text(font, Component.literal(text), x, y, color, false);
    }

    /** The text of one line, without its styling. */
    static String plain(FormattedText text) {
        StringBuilder line = new StringBuilder();
        text.visitWithoutResult(part -> {
            line.append(part);
            return Optional.empty();
        });
        return line.toString();
    }

    /** A button press that asks before opening a web page, and does nothing with a broken address. */
    static Button.OnPress openLink(Screen parent, String url, boolean trusted) {
        return button -> {
            URI uri;
            try {
                uri = new URI(url.trim());
            } catch (URISyntaxException e) {
                return;
            }
            ConfirmLinkScreen.confirmLinkNow(parent, uri, trusted);
        };
    }
}
