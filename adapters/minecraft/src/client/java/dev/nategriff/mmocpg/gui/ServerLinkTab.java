package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.ServerGateway;
import dev.nategriff.mmocpg.VaultConfig;
import dev.nategriff.mmocpg.net.Payloads;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.ConfirmLinkScreen;
import net.minecraft.network.chat.Component;

/** Shows the code with which the player approves this server on their vault's dashboard. */
final class ServerLinkTab implements VaultTab {
    private static final int TEXT_WIDTH = 280;

    private final ServerGateway gateway;
    private VaultScreen screen;
    private Button linkButton;
    private Button copyButton;
    private Button browserButton;

    ServerLinkTab(ServerGateway gateway) {
        this.gateway = gateway;
    }

    @Override
    public String label() {
        return "Link";
    }

    @Override
    public void build(VaultScreen screen) {
        this.screen = screen;
        linkButton = null;
        copyButton = null;
        browserButton = null;
        if (gateway.outOfDate() || gateway.status() != null && gateway.status().linked()) {
            return;
        }
        int middle = screen.width / 2;
        linkButton = Button.builder(Component.literal("Link this server to your vault"), b -> gateway.requestLink())
            .bounds(middle - 100, screen.height / 2 - 30, 200, 20).build();
        screen.addRenderableWidget(linkButton);
        Payloads.LinkCode code = gateway.linkCode();
        if (code != null) {
            copyButton = Button.builder(Component.literal("Copy code"),
                    b -> Minecraft.getInstance().keyboardHandler.setClipboard(code.code()))
                .bounds(middle - 119, screen.height / 2 + 44, 90, 20).build();
            screen.addRenderableWidget(copyButton);
            // The address comes from the server, so the game shows it before it opens.
            if (VaultConfig.isValidBaseUrl(code.dashboardUrl())) {
                browserButton = Button.builder(Component.literal("Open in browser"),
                        ConfirmLinkScreen.confirmLink(screen, code.dashboardUrl(), false))
                    .bounds(middle - 21, screen.height / 2 + 44, 140, 20).build();
                screen.addRenderableWidget(browserButton);
            }
        }
        refreshButtons();
    }

    private void refreshButtons() {
        boolean works = gateway.linkCode() != null;
        if (linkButton != null) {
            linkButton.active = !gateway.askingForCode() && !works;
        }
        if (copyButton != null) {
            copyButton.active = works;
        }
        if (browserButton != null) {
            browserButton.active = works;
        }
    }

    static String message(ServerGateway gateway) {
        Payloads.Status status = gateway.status();
        if (gateway.outOfDate()) {
            return ServerGateway.UPDATE_THE_MOD;
        }
        if (status != null && status.linked()) {
            return "Linked to the vault of " + status.playerName() + ". To unlink, remove this server on the dashboard."
                + (status.problem().isEmpty() ? "" : " " + status.problem());
        }
        Payloads.LinkCode code = gateway.linkCode();
        if (code != null) {
            return "Enter this code on the dashboard: " + code.code() + "\n" + code.dashboardUrl()
                + "\nOnly approve a server you trust: it can then use your vault while you are offline.";
        }
        if (gateway.askingForCode()) {
            return "Asking the server for a code...";
        }
        if (status == null) {
            return "Asking the server about your vault...";
        }
        return status.problem().isEmpty() ? "This server is not linked to your vault yet." : status.problem();
    }

    @Override
    public void renderExtra(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        if (screen == null) {
            return;
        }
        refreshButtons();
        int width = Math.min(TEXT_WIDTH, screen.width - 40);
        graphics.textWithWordWrap(screen.font(), Component.literal(message(gateway)),
            screen.width / 2 - width / 2, screen.height / 2 - 4, width, ServerTab.COLOR_TEXT);
    }
}
