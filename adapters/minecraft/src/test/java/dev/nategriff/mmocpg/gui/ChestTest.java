package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.ItemDisplay;
import dev.nategriff.mmocpg.VaultApiClient;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChestTest {
    /** Minecraft's smallest scaled screen, a common one, and a tall one. */
    private static final int[][] SCREENS = {{320, 240}, {427, 240}, {854, 480}};

    @Test
    void everythingStaysOnTheScreenAndNothingOverlaps() {
        for (int[] size : SCREENS) {
            Chest chest = Chest.of(size[0], size[1]);
            String at = size[0] + "x" + size[1];
            assertTrue(chest.left() >= 0 && chest.right() <= size[0], at);
            assertTrue(chest.top() >= 0 && chest.bottom() <= size[1], at);
            assertTrue(chest.controlsY() + Chest.BUTTON_HEIGHT <= chest.gridY(), at);
            assertTrue(chest.statusY() + 2 * Chest.LINE <= chest.bottomRowY(), at);
            assertTrue(chest.bottomRowY() + Chest.BUTTON_HEIGHT <= chest.bottom(), at);
            assertTrue(chest.scrollbarX() + 4 <= chest.detailX(), at);
            assertTrue(chest.detailWidth() >= 100, at);
            // Room for the picture and name, two lines, and the buy and sell buttons.
            assertTrue(chest.gridHeight() >= 24 + 2 * Chest.LINE + 38, at);
        }
    }

    @Test
    void theDetailsBoxStopsAboveTheButtonsUnderIt() {
        for (int[] size : SCREENS) {
            Chest chest = Chest.of(size[0], size[1]);
            String at = size[0] + "x" + size[1];
            assertEquals(chest.gridBottom(), chest.detailBottom(0), at);
            // The box is painted over the widgets, so any overlap hides a button.
            assertTrue(chest.detailBottom(2) <= chest.detailButtonY(0, 2), at);
            assertTrue(chest.detailButtonY(0, 2) + Chest.BUTTON_HEIGHT <= chest.detailButtonY(1, 2), at);
            assertTrue(chest.detailButtonY(1, 2) + Chest.BUTTON_HEIGHT <= chest.gridBottom(), at);
            // Still room for the picture and name, then the two prices and what is carried.
            assertTrue(chest.detailBottom(2) - chest.gridY() >= 24 + 3 * Chest.LINE, at);
        }
    }

    @Test
    void theGridFillsFromTheTopLeftNineToALine() {
        Chest chest = Chest.of(320, 240);
        assertEquals(chest.gridX(), chest.cellX(0));
        assertEquals(chest.gridX() + 8 * Chest.SLOT, chest.cellX(8));
        assertEquals(chest.gridX(), chest.cellX(9));
        assertEquals(chest.gridY() + Chest.SLOT, chest.cellY(9));
    }

    @Test
    void aScrolledGridStaysOnALineAndInsideTheList() {
        // 70 items on a grid of 63: one more line to see.
        assertEquals(9, Chest.clampOffset(9, 70, 63, 9));
        assertEquals(9, Chest.clampOffset(27, 70, 63, 9));
        assertEquals(0, Chest.clampOffset(-9, 70, 63, 9));
        assertEquals(0, Chest.clampOffset(9, 10, 63, 9), "a list that fits does not scroll");
        assertEquals(61, Chest.shown(9, 70, 63));
        // One column is the plain window.
        assertEquals(7, Chest.clampOffset(20, 10, 3, 1));
    }

    @Test
    void aSlotWritesShortCounts() {
        assertEquals("", SlotButton.countLabel(1));
        assertEquals("64", SlotButton.countLabel(64));
        assertEquals("2k", SlotButton.countLabel(2500));
        assertEquals("3m", SlotButton.countLabel(3_000_000));
    }

    @Test
    void anIneligibleItemSaysWhyAndKeepsItsFullName() {
        VaultApiClient.CanonicalItem item = new VaultApiClient.CanonicalItem(
            "1", "Weapon", "Sword", 10, "Netherite", List.of("enchant:sharpness:5"), 1, "Stored");
        CheckoutTab.CheckoutRow row = new CheckoutTab.CheckoutRow(item, false, "tier too high");

        assertEquals("Enchanted Netherite Sword (Sharpness V)", ItemDisplay.name(item));
        assertEquals(List.of("Tier 10", "Quantity 1", "Cannot check out: tier too high"), CheckoutTab.details(row));
    }

    @Test
    void theHelpNamesTheKeyAndSaysWhoMayMoveItems() {
        List<String> alone = InfoTab.paragraphs(false, "G");
        assertTrue(alone.getFirst().contains("Press G,"), alone.getFirst());
        assertTrue(alone.getLast().contains("cheats"), alone.getLast());
        assertTrue(InfoTab.paragraphs(true, "G").stream().noneMatch(line -> line.contains("cheats")));
    }
}
