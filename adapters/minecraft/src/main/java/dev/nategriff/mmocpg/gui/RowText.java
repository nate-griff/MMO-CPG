package dev.nategriff.mmocpg.gui;

import net.minecraft.client.StringSplitter;
import net.minecraft.network.chat.Style;

/**
 * Truncates a piece of row text to a pixel budget, ellipsising rather than
 * silently overflowing, shared by {@link MyVaultTab} and {@link CheckoutTab}.
 *
 * <p>{@link dev.nategriff.mmocpg.ItemDisplay#name} (issue #24) can produce
 * names far longer than the {@code subcategory} both tabs used to print —
 * {@code "Enchanted Netherite Sword (Sharpness V, Unbreaking III)"} instead of
 * {@code "Sword"} — and both tabs put the name FIRST and the fields that must
 * stay on screen (tier, quantity, vault state / eligibility reason) LAST. A
 * row with no width bound simply runs the trailing fields off the edge of the
 * screen once the name is long enough, which is exactly backwards: the reader
 * loses the one piece of information a name alone cannot carry. This exists so
 * both tabs can build their suffix first, measure it, and truncate only the
 * name against whatever budget is left — see {@link MyVaultTab#rowLabel(
 * dev.nategriff.mmocpg.VaultApiClient.CanonicalItem, StringSplitter, int)} and
 * {@link CheckoutTab#rowLabel(CheckoutTab.CheckoutRow, StringSplitter, int)}.
 *
 * <p>Takes a {@link StringSplitter} rather than a {@link
 * net.minecraft.client.gui.Font}: {@code Font} needs a real glyph {@code
 * Provider} to construct, which only exists with a running game, while {@code
 * StringSplitter} takes a one-method {@code WidthProvider} functional
 * interface and so can be built by hand in a plain-JUnit test — the same
 * concession the rest of this package's tests take to avoid needing a live
 * game (see {@code CheckoutTabTest}'s class javadoc). Verified against 26.2's
 * real decompiled bytecode rather than assumed: {@code
 * Font.plainSubstrByWidth(String, int)} is nothing but {@code
 * getSplitter().plainHeadByWidth(text, width, Style.EMPTY)}, and {@code
 * Font.width(String)} is nothing but {@code Mth.ceil(getSplitter().
 * stringWidth(text))} — so measuring and truncating through the splitter
 * directly is exactly what the {@code Font}-level helpers the finding named
 * do underneath, not a reimplementation of them.
 */
final class RowText {
    /**
     * What a truncated name ends in. Vanilla's own {@code MultiLineLabel}
     * (what {@link net.minecraft.client.gui.components.Checkbox} wraps its
     * label with) uses the same three dots for its own row-overflow case, read
     * out of 26.2's decompiled source.
     */
    private static final String ELLIPSIS = "...";

    private RowText() {}

    /**
     * Returns {@code text} unchanged if it already fits in {@code maxWidth}
     * pixels, otherwise the longest leading substring that fits alongside
     * {@link #ELLIPSIS}, with the ellipsis appended.
     *
     * <p>{@code maxWidth <= 0} (a suffix alone already exceeds the row's
     * budget on a degenerate/very narrow screen) degrades to an empty name
     * rather than throwing or returning something wider than asked for — the
     * caller's suffix is what has to survive, not the name, so losing the name
     * entirely is the correct failure mode here, not a bug.
     */
    static String truncate(StringSplitter splitter, String text, int maxWidth) {
        if (maxWidth <= 0) {
            return "";
        }
        if (splitter.stringWidth(text) <= maxWidth) {
            return text;
        }
        int ellipsisWidth = (int) Math.ceil(splitter.stringWidth(ELLIPSIS));
        if (ellipsisWidth >= maxWidth) {
            // Not even room for "..." beside the budget; better to show nothing
            // than a partial ellipsis that reads as a typo.
            return "";
        }
        String head = splitter.plainHeadByWidth(text, maxWidth - ellipsisWidth, Style.EMPTY);
        return head + ELLIPSIS;
    }
}
