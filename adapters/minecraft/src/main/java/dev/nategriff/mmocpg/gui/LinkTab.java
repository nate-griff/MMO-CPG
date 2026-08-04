package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.LinkManager;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;

/**
 * The device-code link flow's tab: one button that kicks off
 * {@link LinkManager#startLinking}, plus a status line that carries the code
 * the player has to type into the dashboard.
 */
public class LinkTab implements VaultTab {
    private static final int STATUS_MAX_WIDTH = 280;
    private static final int STATUS_SIDE_MARGIN = 20;
    private static final int OPAQUE_WHITE = 0xFFFFFFFF;

    /**
     * Written from {@link LinkManager}'s poll thread (its three callbacks all
     * fire there, per Task 16's threading contract) and read from the render
     * thread in {@link #renderExtra}. {@code volatile} for exactly the reason
     * {@code LinkManager} documents for its own cross-thread fields: without
     * it the JMM gives the render thread no happens-before edge, so it may
     * observe the stale message indefinitely rather than merely a little late
     * — which for this field means the link code never appearing on screen.
     */
    private volatile String statusMessage = "Not linked to a vault yet.";

    /**
     * The screen this tab was last built against. {@link #renderExtra} is not
     * handed the screen, but it needs its font and dimensions to draw the
     * status line, so {@link #build} stashes it here. Null only in the window
     * before the first {@code build()}, which {@code Screen.init(w, h)}
     * guarantees runs before the first frame — {@link #renderExtra} still
     * null-checks it rather than trusting that ordering.
     */
    private VaultScreen screen;

    @Override
    public String label() {
        return "Link";
    }

    @Override
    public void build(VaultScreen screen) {
        this.screen = screen;
        LinkManager linkManager = screen.linkManager();
        if (linkManager.getState() == LinkManager.State.LINKED) {
            statusMessage = "Linked! Reopen this screen to see your vault.";
            return;
        }
        screen.addRenderableWidget(Button.builder(Component.literal("Link this game to your vault"), b -> {
            statusMessage = "Requesting a code...";
            linkManager.startLinking(
                code -> statusMessage = "Enter this code on the dashboard: " + code,
                () -> statusMessage = "Linked! Reopen this screen.",
                err -> statusMessage = "Link failed: " + err.getMessage()
            );
        }).bounds(screen.width / 2 - 100, screen.height / 2 - 10, 200, 20).build());
    }

    @Override
    public void renderExtra(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        VaultScreen currentScreen = this.screen;
        if (currentScreen == null) {
            return;
        }
        // Word-wrapped rather than a single centered line: the failure branch
        // puts a whole VaultApiException message ("vault API error 500: <body>")
        // in here, which would otherwise run off both edges of the screen.
        int wrapWidth = Math.min(STATUS_MAX_WIDTH, Math.max(80, currentScreen.width - 2 * STATUS_SIDE_MARGIN));
        graphics.textWithWordWrap(
            currentScreen.font(),
            Component.literal(statusMessage),
            currentScreen.width / 2 - wrapWidth / 2,
            currentScreen.height / 2 + 16,
            wrapWidth,
            OPAQUE_WHITE
        );
    }
}
