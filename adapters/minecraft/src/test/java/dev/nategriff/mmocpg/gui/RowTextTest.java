package dev.nategriff.mmocpg.gui;

import net.minecraft.client.StringSplitter;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RowText#truncate} against a real {@link StringSplitter} — not a fake
 * of it — built with a hand-written {@link StringSplitter.WidthProvider} that
 * hands back a fixed 6px per character. No live game is needed for that: the
 * splitter's own {@code plainHeadByWidth}/{@code stringWidth} logic (what
 * {@code Font.plainSubstrByWidth}/{@code Font.width} are nothing but thin
 * wrappers over — confirmed against 26.2's decompiled bytecode, see
 * {@link RowText}'s class javadoc) is exercised for real; only the per-glyph
 * width numbers feeding it are synthetic, the same concession a real font
 * {@code Provider} would force without a running game.
 */
class RowTextTest {
    private static final int CHAR_WIDTH = 6;
    private static final StringSplitter SPLITTER =
        new StringSplitter((codePoint, style) -> CHAR_WIDTH);

    private static int widthOf(String text) {
        return text.length() * CHAR_WIDTH;
    }

    @Test
    void textThatAlreadyFitsIsReturnedUnchanged() {
        String text = "Iron Sword";
        assertEquals(text, RowText.truncate(SPLITTER, text, widthOf(text)));
        assertEquals(text, RowText.truncate(SPLITTER, text, widthOf(text) + 100));
    }

    /**
     * The case this exists for: a name too long for its budget is cut down to
     * a leading prefix plus an ellipsis, and the result actually fits — proving
     * the ellipsis's own width was accounted for, not just appended on top of
     * a prefix already at the limit.
     */
    @Test
    void tooLongTextIsTruncatedWithAnEllipsisThatFits() {
        String text = "Enchanted Netherite Sword (Sharpness V, Unbreaking III)";
        int budget = widthOf("Enchanted Nether"); // deliberately mid-word

        String result = RowText.truncate(SPLITTER, text, budget);

        assertTrue(result.endsWith("..."), result);
        assertTrue(text.startsWith(result.substring(0, result.length() - 3)), result);
        assertTrue(widthOf(result) <= budget, () -> result + " (" + widthOf(result) + "px) must fit in " + budget + "px");
    }

    @Test
    void zeroOrNegativeBudgetProducesAnEmptyName() {
        assertEquals("", RowText.truncate(SPLITTER, "Iron Sword", 0));
        assertEquals("", RowText.truncate(SPLITTER, "Iron Sword", -10));
    }

    /** Not even room for "..." itself must degrade to nothing rather than a partial ellipsis. */
    @Test
    void aBudgetNarrowerThanTheEllipsisProducesAnEmptyName() {
        String result = RowText.truncate(SPLITTER, "Iron Sword", widthOf("..") /* narrower than "..." */);
        assertEquals("", result);
    }
}
