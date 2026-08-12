package dev.nategriff.mmocpg;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Covers {@link InventoryScanner#buildRemoveCommand}, the one piece of this
 * class's command-string logic that is both load-bearing and otherwise
 * unverifiable without a live server — see issue #40. {@code commandSlotName}'s
 * own slot-index mapping is exercised indirectly here (slot 0) but is not the
 * point of this test class.
 */
class InventoryScannerTest {

    @Test
    void defaultUsesPlainItemCommand() {
        String command = InventoryScanner.buildRemoveCommand(0, false);

        assertEquals("item replace entity @s container.0 with minecraft:air", command);
    }

    @Test
    void namespacedCommandsFlagPrefixesItemWithMinecraft() {
        String command = InventoryScanner.buildRemoveCommand(0, true);

        assertEquals("minecraft:item replace entity @s container.0 with minecraft:air", command);
    }

    /** {@code minecraft:air} is a resource-location item id, not a command name — it never toggles. */
    @Test
    void airArgumentStaysNamespacedRegardlessOfFlag() {
        assertEquals(
            InventoryScanner.buildRemoveCommand(0, false).contains("with minecraft:air"),
            InventoryScanner.buildRemoveCommand(0, true).contains("with minecraft:air")
        );
    }
}
