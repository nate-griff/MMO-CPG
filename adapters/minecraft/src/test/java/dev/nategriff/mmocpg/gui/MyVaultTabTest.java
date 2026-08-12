package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.SharedConstants;
import net.minecraft.client.StringSplitter;
import net.minecraft.client.gui.components.Button;
import net.minecraft.server.Bootstrap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What issue #24 gave the My Vault tab: rows that name the item rather than its
 * shape, and the tab's first widget — {@link TierHelp}'s button — to say what
 * the {@code T<n>} beside each of them means.
 *
 * <p>The tab renders by hand and has no fetch worth faking, so there is no
 * {@code HttpServer} here and no {@code VaultScreen} either (it needs a running
 * game). What is worth pinning is what a player actually reads and where it is
 * drawn: the row string, and the layout budget that changed when the rows moved
 * down to make room for the control line. Both are package-private statics for
 * that reason, the same seams {@code CheckoutTab} exposes.
 */
class MyVaultTabTest {
    /** {@code Button.builder(...)} needs the game's registries populated, nothing more. */
    @BeforeAll
    static void bootstrapGameRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static VaultApiClient.CanonicalItem item(
        String subcategory, String material, List<String> tags, long quantity, String vaultState
    ) {
        return new VaultApiClient.CanonicalItem(
            "item-1", "Weapon", subcategory, 10, material, tags, quantity, vaultState);
    }

    /**
     * The row still carries everything it did before — tier, count, vault state
     * — and now says which sword it is. Dropping any of the three would make
     * this a redesign rather than the display fix issue #24 asked for: the state
     * is the only place a {@code Locked} item announces itself, and this is the
     * one tab that shows non-{@code Stored} rows at all.
     */
    @Test
    void aRowNamesTheItemAndKeepsItsTierCountAndVaultState() {
        assertEquals("Enchanted Netherite Sword (Sharpness V) (T10) x2 [Stored]",
            MyVaultTab.rowLabel(item("Sword", "Netherite", List.of("enchant:sharpness:5"), 2, "Stored")));
        assertEquals("Coal (T10) x64 [Locked]",
            MyVaultTab.rowLabel(item("Coal", null, List.of(), 64, "Locked")));
    }

    /** Gson leaves an omitted field null, and a render pass is the worst place to find that out. */
    @Test
    void aRowWithNoMaterialOrTagsStillRenders() {
        assertEquals("Sword (T10) x1 [Stored]",
            MyVaultTab.rowLabel(item("Sword", null, null, 1, "Stored")));
    }

    // ------------------------------------------------------------------
    // Width-bounded rows: a long ItemDisplay name must not push the tier,
    // quantity or vault state off the row. See RowTextTest for the truncation
    // algorithm itself; these pin the integration — that MyVaultTab reserves
    // the suffix's width before truncating the name, at the narrowest
    // GUI-scaled width this codebase already treats as its floor.
    // ------------------------------------------------------------------

    /**
     * A real {@link StringSplitter}, not a fake of it, driven by a
     * hand-written {@code WidthProvider} rather than a live font — see
     * {@code RowTextTest}'s class javadoc for why that is a faithful stand-in
     * and not a shortcut: {@code Font.plainSubstrByWidth}/{@code Font.width}
     * are themselves nothing but thin wrappers over exactly this splitter,
     * confirmed against 26.2's decompiled bytecode.
     */
    private static final int CHAR_WIDTH = 6;
    private static final StringSplitter FIXED_WIDTH_SPLITTER =
        new StringSplitter((codePoint, style) -> CHAR_WIDTH);

    /**
     * The finding this fix answers: a fully-enchanted item's {@link
     * dev.nategriff.mmocpg.ItemDisplay#name} is long enough to overflow a row
     * even at the narrowest GUI-scaled width ({@code ScrollWindow.left(320)}),
     * and the tier/quantity/vault-state suffix — the one thing a name alone
     * cannot say — sits after the name and so is exactly what gets clipped
     * first with no bound in place. Pins that the suffix survives whole and
     * the whole row actually fits in the budget it was truncated against.
     */
    @Test
    void aLongNameIsTruncatedButTierCountAndVaultStateSurviveAtTheNarrowestGuiScaledWidth() {
        VaultApiClient.CanonicalItem fullyEnchanted = item("Sword", "Netherite",
            List.of("enchant:sharpness:5", "enchant:unbreaking:3"), 1, "Stored");
        int maxWidth = MyVaultTab.rowMaxWidth(320);

        String label = MyVaultTab.rowLabel(fullyEnchanted, FIXED_WIDTH_SPLITTER, maxWidth);

        assertTrue(label.endsWith(" (T10) x1 [Stored]"), "the suffix must survive whole: " + label);
        assertTrue(label.contains("..."), "the long name must actually have been truncated: " + label);
        assertTrue(label.length() * CHAR_WIDTH <= maxWidth,
            () -> label + " (" + label.length() * CHAR_WIDTH + "px) must fit in " + maxWidth + "px");
    }

    /** A name short enough to already fit must render exactly as it always has — truncation is a fallback, not a rewrite. */
    @Test
    void aShortNameIsUntouchedEvenAtTheNarrowestGuiScaledWidth() {
        VaultApiClient.CanonicalItem plain = item("Coal", null, List.of(), 64, "Locked");
        int maxWidth = MyVaultTab.rowMaxWidth(320);

        assertEquals(MyVaultTab.rowLabel(plain), MyVaultTab.rowLabel(plain, FIXED_WIDTH_SPLITTER, maxWidth));
    }

    /**
     * Rows have to fit between the first row and the strip reserved for "Back to
     * Game" — a fixed count runs straight through that button at the default GUI
     * scale, where the scaled screen is only ~240px tall.
     */
    @Test
    void rowCapacityLeavesTheCloseButtonsStripClear() {
        // 64 (first row) + 11*12 (rows) + 34 (reserved) = 230 <= 240, and a
        // twelfth row would reach 242.
        assertEquals(11, MyVaultTab.rowCapacity(240));
        assertEquals(1, MyVaultTab.rowCapacity(0),
            "a degenerate height still draws one row rather than an empty tab that looks broken");
    }

    /**
     * The control line the tier explanation sits on has to clear the tab bar
     * above it (bottom edge y=40), sit entirely above the first row, and stay
     * out of the scrollbar gutter on the narrowest window Minecraft's GUI
     * scaling produces — collisions that are only visible while playing.
     */
    @Test
    void theTierExplanationFitsBetweenTheTabBarAndTheRows() {
        assertTrue(MyVaultTab.controlLineTop() >= 40, "the control line must clear the tab bar");
        assertTrue(MyVaultTab.controlLineBottom() <= MyVaultTab.rowStartY(),
            "and must sit entirely above the first row");
        assertTrue(MyVaultTab.tierHelpRight() <= ScrollWindow.left(320),
            "and must not reach into the scrollbar gutter at the minimum GUI-scaled width");
    }

    /**
     * The tooltip itself is unreadable from here — {@code AbstractWidget} keeps
     * its {@code WidgetTooltipHolder} private and offers no getter — so what
     * this can check is that building the widget with 26.2's {@code
     * Button.Builder.tooltip(Tooltip.create(...))} works at all outside a running
     * game, and that the button is the size and shape the two tabs lay out
     * against. The wording is asserted directly, since that is the part a player
     * reads.
     */
    @Test
    void theTierButtonBuildsWithTheExplanationItAdvertises() {
        Button button = TierHelp.button(20, 42);

        assertEquals(TierHelp.LABEL, button.getMessage().getString());
        assertEquals(20, button.getX());
        assertEquals(42, button.getY());
        assertEquals(TierHelp.WIDTH, button.getWidth());
        assertEquals(TierHelp.HEIGHT, button.getHeight());
        assertTrue(button.active, "an inactive widget takes no keyboard focus, and so never shows its tooltip");
        assertTrue(TierHelp.EXPLANATION.contains("T1-T10"),
            "the explanation has to name the thing it is explaining");
        assertFalse(TierHelp.EXPLANATION.isBlank());
    }
}
