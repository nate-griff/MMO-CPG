package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.ItemDisplay;
import dev.nategriff.mmocpg.VaultApiClient;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.ItemEnchantments;

import java.util.Optional;

/** Turns a session item into a stack, by the same rules as the client's give command, and finds room for it. */
final class GivePlanner {
    private GivePlanner() {}

    /**
     * One of the item, with its wear and enchantments, or empty if this game lacks
     * the item or one of its enchantments. Giving it without one would lose it.
     */
    static Optional<ItemStack> build(VaultApiClient.SessionItem sessionItem, Registry<Enchantment> enchantments) {
        Identifier itemId = sessionItem.nativeItemId() == null ? null : Identifier.tryParse(sessionItem.nativeItemId());
        Optional<Holder.Reference<Item>> item = itemId == null ? Optional.empty() : BuiltInRegistries.ITEM.get(itemId);
        if (item.isEmpty()) {
            return Optional.empty();
        }
        ItemStack stack = new ItemStack(item.get(), 1);
        if (stack.isEmpty()) {
            return Optional.empty();
        }
        ItemEnchantments.Mutable levels = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
        if (sessionItem.item().tags() != null) {
            for (String tag : sessionItem.item().tags()) {
                if (!addEnchantment(tag, enchantments, levels)) {
                    return Optional.empty();
                }
            }
        }
        if (!levels.keySet().isEmpty()) {
            stack.set(DataComponents.ENCHANTMENTS, levels.toImmutable());
        }
        Double durability = sessionItem.durabilityFraction();
        if (durability != null && stack.isDamageableItem()) {
            int max = stack.getMaxDamage();
            stack.setDamageValue(max - (int) Math.round(Math.clamp(durability, 0.0, 1.0) * max));
        }
        return Optional.of(stack);
    }

    /** False if the tag names an enchantment this game does not have. A malformed tag names none. */
    private static boolean addEnchantment(
        String tag, Registry<Enchantment> enchantments, ItemEnchantments.Mutable levels
    ) {
        if (tag == null || !tag.startsWith(ItemDisplay.ENCHANT_TAG_PREFIX)) {
            return true;
        }
        String[] parts = tag.split(":");
        if (parts.length != ItemDisplay.ENCHANT_TAG_PARTS || parts[1].isEmpty()) {
            return true;
        }
        Identifier id = Identifier.tryParse("minecraft:" + parts[1]);
        Optional<Holder.Reference<Enchantment>> enchantment = id == null ? Optional.empty() : enchantments.get(id);
        if (enchantment.isEmpty()) {
            return false;
        }
        int level;
        try {
            level = Integer.parseInt(parts[2]);
        } catch (NumberFormatException e) {
            return true;
        }
        if (level >= ItemDisplay.MIN_ENCHANT_LEVEL && level <= ItemDisplay.MAX_ENCHANT_LEVEL) {
            levels.set(enchantment.get(), level);
        }
        return true;
    }

    /**
     * Adds up to {@code quantity} of the item to matching stacks and then to empty
     * slots of the main inventory. Returns what did not fit. Never drops anything.
     */
    static long insert(Inventory inventory, ItemStack one, long quantity) {
        int stackSize = one.getMaxStackSize();
        long left = quantity;
        for (int slot = 0; slot < Inventory.INVENTORY_SIZE && left > 0; slot++) {
            ItemStack held = inventory.getItem(slot);
            if (!held.isEmpty() && ItemStack.isSameItemSameComponents(held, one)) {
                int added = (int) Math.min(left, Math.max(0, stackSize - held.getCount()));
                held.grow(added);
                left -= added;
            }
        }
        for (int slot = 0; slot < Inventory.INVENTORY_SIZE && left > 0; slot++) {
            if (inventory.getItem(slot).isEmpty()) {
                int added = (int) Math.min(left, stackSize);
                inventory.setItem(slot, one.copyWithCount(added));
                left -= added;
            }
        }
        inventory.setChanged();
        return left;
    }
}
