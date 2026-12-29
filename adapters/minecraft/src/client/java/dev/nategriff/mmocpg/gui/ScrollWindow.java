package dev.nategriff.mmocpg.gui;

import net.minecraft.client.gui.GuiGraphicsExtractor;

/**
 * The arithmetic and the indicator behind a hand-rolled scrolling row list,
 * shared by the tabs that have one ({@link ShopTab}, {@link ImportTab}).
 *
 * <p>Neither tab uses Minecraft's own {@code AbstractSelectionList}: its
 * constructors want a live {@code Minecraft} instance, which would mean this
 * package's tests could no longer run against plain JUnit with
 * {@code Bootstrap.bootStrap()} for the registries. So each tab draws its own
 * window into its own row list — but the numbers that make a window a window
 * are not about rows at all. They are four ints (offset, visible, total, track
 * height), identical in both tabs, and duplicating them would mean any later
 * fix to the thumb geometry had to be made twice and could silently be made
 * only once.
 *
 * <p>What deliberately stays with the tabs is everything the ints do not
 * describe: which field holds the offset, what a row is, how many rows fit, and
 * what rebuilding a row costs. This class knows none of that, which is why it
 * can be shared without either tab having to look like the other.
 */
final class ScrollWindow {
    /**
     * Rows the window moves per wheel notch. One, because a row in both tabs is
     * a clickable widget rather than a line of text: overshooting the row you
     * were aiming at costs a click to correct, and the lists these screens show
     * are tens of entries, not thousands.
     */
    static final int ROWS_PER_NOTCH = 1;

    private static final int WIDTH = 4;
    /** Gap between the scrollbar and the right edge of the screen. */
    private static final int RIGHT_MARGIN = 6;
    /** Floor on the thumb so a very long list still leaves something visible to grab. */
    private static final int MIN_THUMB = 8;
    private static final int COLOR_TRACK = 0xFF8B8B8B;
    private static final int COLOR_THUMB = 0xFF373737;

    private ScrollWindow() {}

    /** Keeps the window inside the list: never negative, never past the last full page. */
    static int clamp(int offset, int total, int visible) {
        return Math.max(0, Math.min(offset, total - visible));
    }

    /** Left edge of the scrollbar gutter for a given screen width. */
    static int left(int screenWidth) {
        return screenWidth - RIGHT_MARGIN - WIDTH;
    }

    /**
     * Height of the thumb: the visible fraction of the list, floored so a very
     * long list still draws something, and capped at the track so the floor
     * cannot push it past the end.
     */
    static int thumbHeight(int trackHeight, int visible, int total) {
        int proportional = trackHeight * visible / Math.max(1, total);
        return Math.min(trackHeight, Math.max(MIN_THUMB, proportional));
    }

    /**
     * How far below the top of the track the thumb sits: the scroll position as
     * a fraction of the reachable offsets, over the travel the thumb leaves
     * free.
     */
    static int thumbOffset(int trackHeight, int thumbHeight, int offset, int visible, int total) {
        int reachable = total - visible;
        if (reachable <= 0) {
            return 0;
        }
        return Math.max(0, trackHeight - thumbHeight) * offset / reachable;
    }

    /**
     * Track plus thumb down the right-hand gutter, drawn only when there is
     * something off screen — otherwise the bar would fill its own track and say
     * nothing. Two filled rectangles rather than a widget: the wheel is the
     * interaction, and this is only the indicator that tells the player how much
     * of the list it still has to cover.
     */
    static void draw(
        GuiGraphicsExtractor graphics,
        int screenWidth,
        int top,
        int trackHeight,
        int offset,
        int visible,
        int total
    ) {
        drawAt(graphics, left(screenWidth), top, trackHeight, offset, visible, total);
    }

    /** The same bar at a given place, for the grid inside the vault screen's panel. */
    static void drawAt(
        GuiGraphicsExtractor graphics,
        int left,
        int top,
        int trackHeight,
        int offset,
        int visible,
        int total
    ) {
        if (visible <= 0 || total <= visible) {
            return;
        }
        int right = left + WIDTH;
        graphics.fill(left, top, right, top + trackHeight, COLOR_TRACK);

        int thumb = thumbHeight(trackHeight, visible, total);
        int thumbTop = top + thumbOffset(trackHeight, thumb, offset, visible, total);
        graphics.fill(left, thumbTop, right, thumbTop + thumb, COLOR_THUMB);
    }
}
