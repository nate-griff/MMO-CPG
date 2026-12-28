package dev.nategriff.mmocpg.gui;

/**
 * Import, selling from the inventory and Claim each move items in the same
 * inventory, and overlapping runs can store, sell or give the same stack twice.
 * Each asks here before it starts. Render thread only.
 */
final class InventoryBusy {
    private InventoryBusy() {
    }

    /** What is still running, or {@code null} if a new run may start. */
    static String running() {
        if (ImportTab.importRunning()) {
            return "an import";
        }
        if (ShopTab.inventorySellRunning()) {
            return "a sale from your inventory";
        }
        if (CheckoutTab.anyClaimRunning()) {
            return "a claim";
        }
        return null;
    }

    static String waitMessage(String running) {
        return "Wait for " + running + " to finish first.";
    }
}
