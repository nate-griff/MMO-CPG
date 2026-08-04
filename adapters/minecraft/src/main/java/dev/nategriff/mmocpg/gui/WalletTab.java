package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.network.chat.Component;

/**
 * Shows the player's coin balance.
 *
 * <p>{@code getWallet()} is a blocking HTTP call made straight from
 * {@link #build}, i.e. on the render thread, so a slow or unreachable vault
 * stalls the client for up to {@code VaultApiClient}'s 15s request timeout.
 * That is what this plan's Phase 1 scope asks for; Tasks 19-20's tabs inherit
 * the same shape, so if any of them fetches something heavier this should
 * become a background fetch that swaps the widget's message on completion.
 */
public class WalletTab implements VaultTab {
    private static final int LABEL_MAX_WIDTH = 280;
    private static final int LABEL_SIDE_MARGIN = 20;
    private static final int LABEL_HEIGHT = 9;

    @Override
    public String label() {
        return "Wallet";
    }

    @Override
    public void build(VaultScreen screen) {
        Component message;
        try {
            VaultApiClient.WalletResponse wallet = screen.client().getWallet();
            message = Component.literal("Coins: " + wallet.balance());
        } catch (InterruptedException e) {
            // Don't swallow the interrupt: re-assert it so whatever owns this
            // thread's interruption policy still sees it.
            Thread.currentThread().interrupt();
            message = Component.literal("Wallet unavailable (interrupted).");
        } catch (Exception e) {
            // The plan allows a blank tab here, but a blank tab is
            // indistinguishable from a broken one during the manual checkpoint,
            // so say why instead.
            message = Component.literal("Wallet unavailable: " + e.getMessage());
        }

        // StringWidget's 2-arg constructor sizes itself to the text but places
        // itself at (0, 0) — it has no auto-layout, so without an explicit
        // setPosition it renders in the screen's top-left corner, under the
        // title. setMaxWidth clamps both the drawn text and getWidth(), which
        // keeps a long error message from running off both edges and keeps the
        // centering below honest.
        StringWidget label = new StringWidget(message, screen.font());
        label.setMaxWidth(Math.min(LABEL_MAX_WIDTH, Math.max(80, screen.width - 2 * LABEL_SIDE_MARGIN)));
        label.setPosition(screen.width / 2 - label.getWidth() / 2, screen.height / 2 - LABEL_HEIGHT / 2);
        screen.addRenderableWidget(label);
    }
}
