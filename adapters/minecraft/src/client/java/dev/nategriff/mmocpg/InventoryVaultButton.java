package dev.nategriff.mmocpg;

import dev.nategriff.mmocpg.client.mixin.AbstractContainerScreenAccessor;
import dev.nategriff.mmocpg.gui.VaultScreen;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.input.InputWithModifiers;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * A button on the player's inventory that opens the vault screen, so that the key
 * is only a shortcut.
 *
 * <p>On the survival inventory it sits beside the recipe book's button. The
 * creative inventory has no free spot inside, so there it is just to the right.
 */
public final class InventoryVaultButton {
    public static final String NAME = "Open vault";
    private static final int WIDTH = 20;
    private static final int HEIGHT = 18;

    private InventoryVaultButton() {
    }

    public static void register(LinkManager linkManager, WalletHud walletHud) {
        ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
            if (!(screen instanceof InventoryScreen) && !(screen instanceof CreativeModeInventoryScreen)) {
                return;
            }
            Icon button = new Icon(() -> open(client, linkManager, walletHud));
            place(button, screen);
            Screens.getWidgets(screen).add(button);
            // The recipe book moves the panel without setting the screen up again.
            ScreenEvents.beforeExtract(screen).register((shown, graphics, mouseX, mouseY, delta) -> place(button, shown));
        });
    }

    private static void place(Icon button, Screen screen) {
        AbstractContainerScreenAccessor panel = (AbstractContainerScreenAccessor) screen;
        if (screen instanceof InventoryScreen) {
            button.setX(panel.mmocpg$leftPos() + 128);
            button.setY(panel.mmocpg$topPos() + 61);
        } else {
            button.setX(panel.mmocpg$leftPos() + panel.mmocpg$imageWidth() + 3);
            button.setY(panel.mmocpg$topPos() + 4);
        }
    }

    private static void open(Minecraft client, LinkManager linkManager, WalletHud walletHud) {
        if (client.player != null) {
            // Closed the ordinary way first, so that whatever is on the cursor or in the
            // crafting grid goes back into the inventory, where Import can see it.
            client.player.closeContainer();
        }
        client.gui.setScreen(new VaultScreen(linkManager, walletHud));
    }

    private static final class Icon extends AbstractButton {
        private final ItemStack icon = new ItemStack(Items.ENDER_CHEST);
        private final Runnable onPress;

        private Icon(Runnable onPress) {
            super(0, 0, WIDTH, HEIGHT, Component.literal(NAME));
            this.onPress = onPress;
            setTooltip(Tooltip.create(Component.literal(NAME)));
        }

        @Override
        public void onPress(InputWithModifiers input) {
            onPress.run();
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
            extractDefaultSprite(graphics);
            graphics.item(icon, getX() + 2, getY() + 1);
        }

        @Override
        protected void updateWidgetNarration(NarrationElementOutput output) {
            defaultButtonNarrationText(output);
        }
    }
}
