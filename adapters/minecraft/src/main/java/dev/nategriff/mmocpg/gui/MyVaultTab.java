package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.ItemDisplay;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * Read-only listing of everything the vault currently holds for this player.
 *
 * <p>The rows themselves are still drawn as plain text out of
 * {@link #renderExtra} rather than added as widgets — nothing in a listing is
 * clickable in Phase 1. No scroll widget either — the vault won't hold more than
 * a screenful during Phase 1 dev and testing (YAGNI); anything past what fits is
 * summarised as a "...and N more" line so the overflow is at least visible
 * rather than silently dropped.
 *
 * <p>The one widget this tab does have is {@link TierHelp}'s button, added in
 * {@link #build} (issue #24). It is a widget because it has to be: a tooltip
 * only exists on an {@code AbstractWidget}, and hand-drawn text cannot be
 * hovered. It sits on its own control line above the rows — the same {@code y}
 * {@link ImportTab} and {@link CheckoutTab} put their controls on, which is why
 * {@link #ROW_START_Y} moved down to match theirs rather than the rows being
 * left where they were and the button squeezed into the 10px gap under the tab
 * bar.
 *
 * <p>The fetch is a blocking HTTP call made from {@link #build} on the render
 * thread — the accepted Phase 1 tradeoff, since it runs once when the tab is
 * opened and the vault is a localhost process. {@link LinkTab} and
 * {@link ShopTab}'s listing fetch have the same shape; {@code ShopTab}'s
 * Buy/Sell handlers are where that stopped being an acceptable trade, and its
 * class javadoc explains why.
 */
public class MyVaultTab implements VaultTab {
    /**
     * Rows start below the control line. 64 rather than the 50 this tab used
     * before it had a control line, matching {@link ImportTab} and
     * {@link CheckoutTab} exactly so a player switching tabs does not see the
     * lists jump. The cost is two rows of a list that already truncates
     * gracefully; the alternative was a 16px button in a 10px gap.
     */
    private static final int ROW_START_Y = 64;
    private static final int ROW_HEIGHT = 12;
    private static final int ROW_X = 20;

    /** Sits in the gap between the tab bar (bottom edge y=40) and {@link #ROW_START_Y}. */
    private static final int CONTROL_Y = 42;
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
        // Added before the fetch, so the explanation is there whether or not the
        // vault answered. The screen cleared its widget set before calling this,
        // so nothing has to be removed first.
        screen.addRenderableWidget(TierHelp.button(ROW_X, CONTROL_Y));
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

        int capacity = rowCapacity(currentScreen.height);
        boolean truncated = items.size() > capacity;
        // One row of the budget goes to the "...and N more" line when there is one.
        int shown = truncated ? capacity - 1 : items.size();

        int y = ROW_START_Y;
        for (int i = 0; i < shown; i++) {
            graphics.text(currentScreen.font(), Component.literal(rowLabel(items.get(i))), ROW_X, y, COLOR_TEXT);
            y += ROW_HEIGHT;
        }
        if (truncated) {
            graphics.text(currentScreen.font(),
                Component.literal("...and " + (items.size() - shown) + " more"), ROW_X, y, COLOR_MUTED);
        }
    }

    /**
     * What one row says: the item's readable name, then the three facts a name
     * cannot carry — its cross-game tier, how many of it there are, and which
     * state the vault is holding it in.
     *
     * <p>The name comes from {@link ItemDisplay} rather than the bare
     * {@code subcategory} this printed before issue #24, so two swords that
     * differ only by material or enchantment are no longer two identical rows.
     * The tier stays outside the name and keeps its own {@code (T<n>)} — what it
     * means is a hover away on {@link TierHelp}'s button.
     *
     * <p>Package-private and static so {@code MyVaultTabTest} can assert the
     * string without a live screen, the same seam {@code CheckoutTab.rowLabel}
     * provides.
     */
    static String rowLabel(VaultApiClient.CanonicalItem item) {
        return String.format("%s (T%d) x%d [%s]",
            ItemDisplay.name(item), item.tier(), item.quantity(), item.vaultState());
    }

    /**
     * Rows that fit between the first row and the strip reserved for "Back to
     * Game". At least one, so a degenerate height still draws something rather
     * than an empty tab that looks broken.
     *
     * <p>Takes the height rather than the screen so {@code MyVaultTabTest} can
     * check the budget without a live game — same shape
     * {@code CheckoutTab.rowCapacity} takes.
     */
    static int rowCapacity(int screenHeight) {
        return Math.max(1, (screenHeight - ROW_START_Y - BOTTOM_RESERVED) / ROW_HEIGHT);
    }

    // ------------------------------------------------------------------
    // Layout arithmetic, split out so MyVaultTabTest can check the placement
    // without a live screen: the collisions that matter (the tab bar above,
    // the first row below, the scrollbar gutter on the narrowest window) are
    // only visible while playing.
    // ------------------------------------------------------------------

    static int controlLineTop() {
        return CONTROL_Y;
    }

    static int controlLineBottom() {
        return CONTROL_Y + TierHelp.HEIGHT;
    }

    static int rowStartY() {
        return ROW_START_Y;
    }

    static int tierHelpRight() {
        return ROW_X + TierHelp.WIDTH;
    }
}
