package dev.nategriff.mmocpg.gui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.input.InputWithModifiers;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * One slot of the grid: an item's picture, how many there are, and a tooltip
 * with the rest. A ticking slot works as a checkbox does; the others are chosen
 * by clicking them.
 *
 * <p>A slot that cannot be used keeps its tooltip, which says why.
 */
public final class SlotButton extends AbstractButton {
    private static final int HOVER = 0x60FFFFFF;
    private static final int DIMMED = 0xA08B8B8B;
    private static final int TICK = 0xFF3BE05A;

    private final ItemStack icon;
    private final String count;
    private final List<Component> tooltip = new ArrayList<>();
    private final Consumer<SlotButton> onPress;
    private final boolean ticking;
    private boolean selected;

    SlotButton(
        int x, int y, String name, ItemStack icon, long quantity, boolean ticking, boolean selected,
        List<String> details, Consumer<SlotButton> onPress
    ) {
        super(x, y, Chest.SLOT, Chest.SLOT, Component.literal(name));
        this.icon = icon;
        this.count = countLabel(quantity);
        this.ticking = ticking;
        this.selected = selected;
        this.onPress = onPress;
        this.tooltip.add(Component.literal(name));
        for (String detail : details) {
            this.tooltip.add(Component.literal(detail));
        }
    }

    /** What is written over the picture: nothing for one, and short forms for counts a slot cannot hold. */
    static String countLabel(long quantity) {
        if (quantity <= 1) {
            return "";
        }
        if (quantity < 1000) {
            return Long.toString(quantity);
        }
        if (quantity < 1_000_000) {
            return quantity / 1000 + "k";
        }
        return quantity / 1_000_000 + "m";
    }

    /** Whether it is ticked, or is the chosen one. */
    public boolean selected() {
        return selected;
    }

    void setSelected(boolean selected) {
        this.selected = selected;
    }

    @Override
    public void onPress(InputWithModifiers input) {
        if (ticking) {
            selected = !selected;
        }
        onPress.accept(this);
    }

    @Override
    protected void extractContents(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        int x = getX();
        int y = getY();
        Font font = Minecraft.getInstance().font;
        Chest.drawSlot(graphics, x, y);
        if (selected && ticking) {
            graphics.fill(x + 1, y + 1, x + Chest.SLOT - 1, y + Chest.SLOT - 1, 0x6030C040);
        }
        graphics.item(icon, x + 1, y + 1);
        graphics.itemDecorations(font, icon, x + 1, y + 1, count);
        if (!active) {
            graphics.nextStratum();
            graphics.fill(x + 1, y + 1, x + Chest.SLOT - 1, y + Chest.SLOT - 1, DIMMED);
        }
        if (selected) {
            graphics.nextStratum();
            graphics.outline(x, y, Chest.SLOT, Chest.SLOT, ticking ? TICK : Chest.SELECTED);
        }
        if (isHovered()) {
            graphics.fill(x + 1, y + 1, x + Chest.SLOT - 1, y + Chest.SLOT - 1, HOVER);
            graphics.setComponentTooltipForNextFrame(font, tooltip, mouseX, mouseY);
        }
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput output) {
        defaultButtonNarrationText(output);
    }
}
