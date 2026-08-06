package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * Read-only listing of everything the vault currently holds for this player.
 *
 * <p>Nothing here is clickable in Phase 1, so the rows are drawn as plain text
 * out of {@link #renderExtra} rather than added as widgets. No scroll widget
 * either — the vault won't hold more than a screenful during Phase 1 dev and
 * testing (YAGNI); anything past what fits is summarised as a "...and N more"
 * line so the overflow is at least visible rather than silently dropped.
 *
 * <p>The fetch is a blocking HTTP call made from {@link #build} on the render
 * thread — the accepted Phase 1 tradeoff, since it runs once when the tab is
 * opened and the vault is a localhost process. {@link LinkTab} and
 * {@link ShopTab}'s listing fetch have the same shape; {@code ShopTab}'s
 * Buy/Sell handlers are where that stopped being an acceptable trade, and its
 * class javadoc explains why.
 */
public class MyVaultTab implements VaultTab {
    private static final int ROW_START_Y = 50;
    private static final int ROW_HEIGHT = 12;
    private static final int ROW_X = 20;
    /**
     * Vertical space kept clear at the bottom of the screen for
     * {@code VaultScreen}'s "Back to Game" button, whose top edge sits at
     * {@code height - 26}. Rows are capped to what fits above that, because a
     * fixed row count (the plan's 15) runs straight through the button at the
     * default GUI scale, where the scaled screen is only ~240px tall.
     */
    private static final int BOTTOM_RESERVED = 34;
    private static final int COLOR_ERROR = 0xFFFF5555;
    private static final int COLOR_TEXT = 0xFFFFFFFF;
    private static final int COLOR_MUTED = 0xFFAAAAAA;

    private List<VaultApiClient.CanonicalItem> items = List.of();
    private String errorMessage;

    /**
     * The screen this tab was last built against; {@link #renderExtra} isn't
     * handed one but needs its font and height. Same stash-in-build pattern
     * {@link LinkTab} uses, including the null check on the read side.
     */
    private VaultScreen screen;

    @Override
    public String label() {
        return "My Vault";
    }

    @Override
    public void build(VaultScreen screen) {
        this.screen = screen;
        try {
            items = screen.client().getMyItems();
            // Cleared on every success: build() re-runs on each tab switch and
            // screen re-layout, so a stale failure message would otherwise
            // outlive the failure it described.
            errorMessage = null;
        } catch (InterruptedException e) {
            // Re-assert the interrupt rather than swallowing it, matching the
            // rest of this package — whatever owns this thread's interruption
            // policy still needs to see it.
            Thread.currentThread().interrupt();
            errorMessage = "Failed to load vault (interrupted).";
        } catch (Exception e) {
            errorMessage = "Failed to load vault: " + e.getMessage();
        }
    }

    @Override
    public void renderExtra(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        if (errorMessage != null) {
            graphics.text(currentScreen.font(), Component.literal(errorMessage), ROW_X, ROW_START_Y, COLOR_ERROR);
            return;
        }
        if (items.isEmpty()) {
            // An empty tab is indistinguishable from a broken one during the
            // manual checkpoint, so say which this is.
            graphics.text(currentScreen.font(), Component.literal("Your vault is empty."), ROW_X, ROW_START_Y, COLOR_MUTED);
            return;
        }

        int capacity = Math.max(1, (currentScreen.height - ROW_START_Y - BOTTOM_RESERVED) / ROW_HEIGHT);
        boolean truncated = items.size() > capacity;
        // One row of the budget goes to the "...and N more" line when there is one.
        int shown = truncated ? capacity - 1 : items.size();

        int y = ROW_START_Y;
        for (int i = 0; i < shown; i++) {
            VaultApiClient.CanonicalItem item = items.get(i);
            String row = String.format("%s (T%d) x%d [%s]",
                item.subcategory(), item.tier(), item.quantity(), item.vaultState());
            graphics.text(currentScreen.font(), Component.literal(row), ROW_X, y, COLOR_TEXT);
            y += ROW_HEIGHT;
        }
        if (truncated) {
            graphics.text(currentScreen.font(),
                Component.literal("...and " + (items.size() - shown) + " more"), ROW_X, y, COLOR_MUTED);
        }
    }
}
