package dev.nategriff.mmocpg.gui;

import dev.nategriff.mmocpg.ItemDisplay;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.List;
import java.util.Optional;

/** The game's own pictures for the items on the screen. */
final class ItemIcons {
    private ItemIcons() {}

    /**
     * The picture for a native item id, with the glint if it is enchanted. A
     * sheet of paper stands in where the id is missing, as it is from a vault
     * that does not send it, or names nothing this game has.
     */
    static ItemStack of(String nativeItemId, List<String> tags) {
        Identifier id = nativeItemId == null || nativeItemId.isEmpty() ? null : Identifier.tryParse(nativeItemId);
        Optional<Holder.Reference<Item>> item = id == null ? Optional.empty() : BuiltInRegistries.ITEM.get(id);
        ItemStack stack = item.isEmpty() ? new ItemStack(Items.PAPER) : new ItemStack(item.get(), 1);
        if (tags != null && tags.stream().anyMatch(tag -> tag != null && tag.startsWith(ItemDisplay.ENCHANT_TAG_PREFIX))) {
            stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, true);
        }
        return stack;
    }

    static ItemStack of(String nativeItemId) {
        return of(nativeItemId, null);
    }

    /** The stack as the player carries it, so that it looks as it does in their inventory. */
    static ItemStack carried(int slotIndex, String nativeItemId) {
        Minecraft minecraft = Minecraft.getInstance();
        LocalPlayer player = minecraft == null ? null : minecraft.player;
        if (player != null) {
            ItemStack stack = player.getInventory().getItem(slotIndex);
            if (!stack.isEmpty() && BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals(nativeItemId)) {
                return stack.copy();
            }
        }
        return of(nativeItemId);
    }
}
