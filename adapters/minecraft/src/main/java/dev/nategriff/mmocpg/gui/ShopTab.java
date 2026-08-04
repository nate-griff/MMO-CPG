package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * Buys and sells the vault's allowlisted resources.
 *
 * <p>Fixed Buy 1 / Sell 1 buttons rather than a per-row quantity field: a
 * {@code EditBox} per row is real complexity for a Phase 1 criterion that only
 * needs <em>a</em> trade to work, not a flexible one.
 *
 * <p>Unlike {@link CheckoutTab}, nothing here touches game state. Both handlers
 * are pure HTTP calls against the vault — buying mints a {@code Stored} item that
 * comes back into the world later through the normal checkout/claim flow, and
 * selling debits an item that is already vault-side. So none of the
 * client-authority problems that shape {@code CheckoutTab} and
 * {@code InventoryScanner} apply, and there is no command to send.
 *
 * <p>Like {@link WalletTab} and {@link MyVaultTab}, every call is blocking and made
 * from the render thread, so a slow vault stalls the client for up to
 * {@code VaultApiClient}'s 15s request timeout — the accepted Phase 1 tradeoff.
 */
public class ShopTab implements VaultTab {
    private static final int ROW_START_Y = 50;
    private static final int ROW_HEIGHT = 22;
    private static final int SELL_BUTTON_X = 20;
    private static final int BUY_BUTTON_X = 90;
    private static final int TRADE_BUTTON_WIDTH = 60;
    private static final int TRADE_BUTTON_HEIGHT = 18;
    private static final int LABEL_X = 160;
    /** Nudges the row label down to sit on the buttons' vertical centre. */
    private static final int LABEL_Y_OFFSET = 5;
    /**
     * Vertical space kept clear at the bottom for {@code VaultScreen}'s "Back to
     * Game" button, whose top edge sits at {@code height - 26}. Same budget
     * {@link MyVaultTab} uses, and it matters more here than there: these rows are
     * clickable widgets, so a row drawn past the bottom would not merely look
     * wrong, it would sit on top of the close button and steal its clicks.
     */
    private static final int BOTTOM_RESERVED = 34;
    private static final int COLOR_TEXT = 0xFFFFFFFF;
    private static final int COLOR_MUTED = 0xFFAAAAAA;
    private static final int COLOR_SUCCESS = 0xFFAAFFAA;
    private static final int COLOR_ERROR = 0xFFFF5555;

    private List<VaultApiClient.ShopListing> listings = List.of();
    private String statusMessage = "";
    private boolean statusIsError;

    /**
     * How many listings {@link #build} actually created buttons for. Stored rather
     * than recomputed in {@link #renderExtra} so the labels can never drift out of
     * step with the buttons they annotate.
     */
    private int visibleCount;

    /** Stashed in {@link #build} because {@link #renderExtra} needs the font and dimensions. */
    private VaultScreen screen;

    @Override
    public String label() {
        return "Shop";
    }

    @Override
    public void build(VaultScreen screen) {
        this.screen = screen;
        try {
            listings = screen.client().getShopListing("minecraft");
            // Cleared on every success: build() re-runs on each tab switch and
            // screen re-layout, so a stale failure would otherwise outlive it.
            statusMessage = "";
            statusIsError = false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            listings = List.of();
            setStatus("Failed to load shop (interrupted).", true);
        } catch (Exception e) {
            listings = List.of();
            setStatus("Failed to load shop: " + e.getMessage(), true);
        }

        visibleCount = Math.min(listings.size(), rowCapacity(screen));
        int y = ROW_START_Y;
        for (int i = 0; i < visibleCount; i++) {
            String subcategory = listings.get(i).subcategory();
            screen.addRenderableWidget(Button.builder(Component.literal("Sell 1"), b -> sell(subcategory))
                .bounds(SELL_BUTTON_X, y, TRADE_BUTTON_WIDTH, TRADE_BUTTON_HEIGHT)
                .build());
            screen.addRenderableWidget(Button.builder(Component.literal("Buy 1"), b -> buy(subcategory))
                .bounds(BUY_BUTTON_X, y, TRADE_BUTTON_WIDTH, TRADE_BUTTON_HEIGHT)
                .build());
            y += ROW_HEIGHT;
        }
    }

    /**
     * Rows that fit above the close button, less one kept back for the status /
     * "and N more" line so a full listing cannot push that text into the reserved
     * strip.
     */
    private static int rowCapacity(VaultScreen screen) {
        int fits = (screen.height - ROW_START_Y - BOTTOM_RESERVED) / ROW_HEIGHT;
        return Math.max(0, fits - 1);
    }

    private void sell(String subcategory) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        try {
            currentScreen.client().sellShopItem("minecraft", subcategory, 1);
            setStatus("Sold 1 " + subcategory + ".", false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            setStatus("Sell failed (interrupted).", true);
        } catch (Exception e) {
            setStatus("Sell failed: " + e.getMessage(), true);
        }
    }

    private void buy(String subcategory) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        try {
            currentScreen.client().buyShopItem("minecraft", subcategory, 1);
            setStatus("Bought 1 " + subcategory + ". Claim it from the Checkout tab.", false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            setStatus("Buy failed (interrupted).", true);
        } catch (Exception e) {
            setStatus("Buy failed: " + e.getMessage(), true);
        }
    }

    private void setStatus(String message, boolean isError) {
        this.statusMessage = message;
        this.statusIsError = isError;
    }

    @Override
    public void renderExtra(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }

        int y = ROW_START_Y;
        for (int i = 0; i < visibleCount; i++) {
            VaultApiClient.ShopListing listing = listings.get(i);
            String row = listing.subcategory()
                + " — sell " + listing.sellPrice()
                + " / buy " + listing.buyPrice();
            graphics.text(currentScreen.font(), Component.literal(row), LABEL_X, y + LABEL_Y_OFFSET, COLOR_TEXT);
            y += ROW_HEIGHT;
        }

        if (!statusMessage.isEmpty()) {
            graphics.text(currentScreen.font(), Component.literal(statusMessage),
                SELL_BUTTON_X, y + LABEL_Y_OFFSET, statusIsError ? COLOR_ERROR : COLOR_SUCCESS);
        } else if (listings.isEmpty()) {
            // An empty tab is indistinguishable from a broken one during the
            // manual checkpoint, so say which this is.
            graphics.text(currentScreen.font(), Component.literal("The shop has no listings."),
                SELL_BUTTON_X, y + LABEL_Y_OFFSET, COLOR_MUTED);
        } else if (visibleCount < listings.size()) {
            graphics.text(currentScreen.font(),
                Component.literal("...and " + (listings.size() - visibleCount) + " more (resize to see them)"),
                SELL_BUTTON_X, y + LABEL_Y_OFFSET, COLOR_MUTED);
        }
    }
}
