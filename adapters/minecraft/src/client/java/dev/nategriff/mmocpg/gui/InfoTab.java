package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.ModKeybindings;
import dev.nategriff.mmocpg.ServerGateway;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.Style;

import java.util.ArrayList;
import java.util.List;

/**
 * What the screen does, in words. It is opened from the "?" in the panel's
 * bottom corner, so it has no tab of its own.
 */
final class InfoTab implements VaultTab {
    private static final int LINE_HEIGHT = 10;

    private final List<String> lines = new ArrayList<>();
    private VaultScreen screen;
    private int scroll;

    @Override
    public String label() {
        return "Help";
    }

    @Override
    public void build(VaultScreen screen) {
        this.screen = screen;
        scroll = 0;
        lines.clear();
        int width = screen.chest().innerWidth() - 10;
        for (String paragraph : paragraphs(ServerGateway.active(), ModKeybindings.openKeyName())) {
            if (!lines.isEmpty()) {
                lines.add("");
            }
            for (FormattedText line : screen.font().getSplitter().splitLines(paragraph, width, Style.EMPTY)) {
                lines.add(line.getString());
            }
        }
    }

    /**
     * The page's paragraphs.
     *
     * @param serverMode whether the server does the vault work, which decides who may move items
     * @param key the name of the key that opens the screen
     */
    static List<String> paragraphs(boolean serverMode, String key) {
        List<String> paragraphs = new ArrayList<>(List.of(
            "Your vault holds items and coins outside any one game. Press " + key
                + ", or use the button in your inventory, to open this screen. Hover over an item to see its "
                + "details, and use the mouse wheel to scroll.",
            "My Vault: everything the vault holds for you.",
            "Import: tick stacks you carry and send them to your vault. A dimmed stack has something the vault "
                + "cannot keep, so it stays with you.",
            "Checkout: tick items in your vault, start a checkout, then press Claim to get them. What does not "
                + "fit in your inventory stays in the vault.",
            "Shop: choose an item and 1, 16 or 64, then press Buy or Sell. What you buy goes to your vault, so "
                + "check it out to get it here. Vault or Inventory says where Sell takes the items from. "
                + "\"Sell inventory\" sells what you carry that the shop buys, and keeps worn and enchanted items.",
            "Link: connects this game to your vault with a code that you approve on the vault's website.",
            "Tiers: " + TierHelp.EXPLANATION));
        if (!serverMode) {
            paragraphs.add("Moving items in or out of your inventory needs cheats on in singleplayer, or operator "
                + "status on a server that does not run this mod.");
        }
        return paragraphs;
    }

    private int visible() {
        Chest chest = screen.chest();
        return Math.min(lines.size(), Math.max(1, (chest.bottomRowY() - 4 - chest.controlsY()) / LINE_HEIGHT));
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (screen == null || scrollY == 0) {
            return false;
        }
        int target = ScrollWindow.clamp(scroll + (scrollY > 0 ? -2 : 2), lines.size(), visible());
        if (target == scroll) {
            return false;
        }
        scroll = target;
        return true;
    }

    @Override
    public void renderExtra(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        if (screen == null) {
            return;
        }
        Chest chest = screen.chest();
        int visible = visible();
        for (int i = 0; i < visible; i++) {
            Chest.drawText(graphics, screen.font(), lines.get(scroll + i), chest.innerLeft() + 2,
                chest.controlsY() + i * LINE_HEIGHT, Chest.TEXT);
        }
        ScrollWindow.drawAt(graphics, chest.innerLeft() + chest.innerWidth() - 4, chest.controlsY(),
            visible * LINE_HEIGHT, scroll, visible, lines.size());
    }
}
