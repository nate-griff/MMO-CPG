package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.ItemDisplay;
import dev.nategriff.mmocpg.VaultApiClient;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.Repairable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Bukkit stacks as the vault describes them, and back. The mod's StackRules and GivePlanner, for Paper. */
final class PaperItems {
    /** The slots items are given into: the hotbar and the main inventory. */
    static final int STORAGE_SLOTS = 36;
    private static final int OFF_HAND_SLOT = 40;

    private PaperItems() {}

    static boolean isWornSlot(int slot) {
        return slot >= STORAGE_SLOTS && slot != OFF_HAND_SLOT;
    }

    /**
     * Whether the vault keeps everything on a stack: its wear and its vanilla
     * enchantments. The anvil's repair cost is dropped on purpose. A plain stack with
     * only those put on it has to be the same as this one; a name, trim, contents, a
     * plugin's data or anything else makes it differ, and such a stack is never taken.
     */
    static boolean dataKept(ItemStack stack) {
        ItemStack plain = ItemStack.of(stack.getType(), stack.getAmount());
        ItemMeta meta = stack.getItemMeta();
        ItemMeta kept = plain.getItemMeta();
        if (meta == null || kept == null) {
            return plain.isSimilar(stack);
        }
        if (meta instanceof Damageable worn && worn.hasDamage() && kept instanceof Damageable copy) {
            copy.setDamage(worn.getDamage());
        }
        if (meta instanceof Repairable repaired && repaired.hasRepairCost() && kept instanceof Repairable copy) {
            copy.setRepairCost(repaired.getRepairCost());
        }
        for (Map.Entry<Enchantment, Integer> enchantment : meta.getEnchants().entrySet()) {
            // An enchantment is stored by its path alone, and comes back as vanilla.
            if (!NamespacedKey.MINECRAFT.equals(enchantment.getKey().getKey().getNamespace())) {
                return false;
            }
            kept.addEnchant(enchantment.getKey(), enchantment.getValue(), true);
        }
        plain.setItemMeta(kept);
        return plain.isSimilar(stack);
    }

    /** A stack as the vault's import call describes it. */
    static VaultApiClient.ImportItem toImportItem(ItemStack stack) {
        ItemMeta meta = stack.getItemMeta();
        Long currentDurability = null;
        Long maxDurability = null;
        int max = stack.getType().getMaxDurability();
        if (max > 0 && meta instanceof Damageable worn) {
            maxDurability = (long) max;
            currentDurability = (long) max - worn.getDamage();
        }
        List<VaultApiClient.EnchantmentReport> enchantments = new ArrayList<>();
        if (meta != null) {
            meta.getEnchants().forEach((enchantment, level) -> enchantments.add(
                new VaultApiClient.EnchantmentReport(enchantment.getKey().getKey(), level)));
        }
        return new VaultApiClient.ImportItem(stack.getType().getKey().toString(), stack.getAmount(),
            currentDurability, maxDurability, enchantments);
    }

    /** The game's item for an id such as {@code minecraft:diamond}, if it has it. */
    static Optional<Material> material(String nativeItemId) {
        Material material = nativeItemId == null ? null : Material.matchMaterial(nativeItemId);
        return material == null || material.isAir() || !material.isItem()
            || !material.getKey().toString().equals(nativeItemId) ? Optional.empty() : Optional.of(material);
    }

    /**
     * One of the item, with its wear and enchantments, or empty if this game lacks
     * the item or one of its enchantments. Giving it without one would lose it.
     */
    static Optional<ItemStack> build(VaultApiClient.SessionItem sessionItem) {
        Optional<Material> material = material(sessionItem.nativeItemId());
        if (material.isEmpty()) {
            return Optional.empty();
        }
        ItemStack stack = ItemStack.of(material.get(), 1);
        ItemMeta meta = stack.getItemMeta();
        if (meta == null) {
            return Optional.empty();
        }
        boolean changed = false;
        Registry<Enchantment> registry = RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT);
        if (sessionItem.item().tags() != null) {
            for (String tag : sessionItem.item().tags()) {
                if (tag == null || !tag.startsWith(ItemDisplay.ENCHANT_TAG_PREFIX)) {
                    continue;
                }
                String[] parts = tag.split(":");
                if (parts.length != ItemDisplay.ENCHANT_TAG_PARTS || parts[1].isEmpty()) {
                    continue;
                }
                NamespacedKey key = NamespacedKey.fromString(NamespacedKey.MINECRAFT + ":" + parts[1]);
                Enchantment enchantment = key == null ? null : registry.get(key);
                if (enchantment == null) {
                    return Optional.empty();
                }
                int level;
                try {
                    level = Integer.parseInt(parts[2]);
                } catch (NumberFormatException e) {
                    continue;
                }
                if (level >= ItemDisplay.MIN_ENCHANT_LEVEL && level <= ItemDisplay.MAX_ENCHANT_LEVEL) {
                    meta.addEnchant(enchantment, level, true);
                    changed = true;
                }
            }
        }
        Double durability = sessionItem.durabilityFraction();
        int max = material.get().getMaxDurability();
        if (durability != null && max > 0 && meta instanceof Damageable worn) {
            worn.setDamage(max - (int) Math.round(Math.clamp(durability, 0.0, 1.0) * max));
            changed = true;
        }
        if (changed) {
            stack.setItemMeta(meta);
        }
        return Optional.of(stack);
    }

    /**
     * Adds up to {@code quantity} of the item to matching stacks and then to empty
     * slots of the main inventory. Returns what did not fit. Never drops anything.
     */
    static long insert(PlayerInventory inventory, ItemStack one, long quantity) {
        int stackSize = one.getMaxStackSize();
        long left = quantity;
        for (int slot = 0; slot < STORAGE_SLOTS && left > 0; slot++) {
            ItemStack held = inventory.getItem(slot);
            if (held != null && !held.isEmpty() && held.isSimilar(one)) {
                int added = (int) Math.min(left, Math.max(0, stackSize - held.getAmount()));
                held.setAmount(held.getAmount() + added);
                inventory.setItem(slot, held);
                left -= added;
            }
        }
        for (int slot = 0; slot < STORAGE_SLOTS && left > 0; slot++) {
            ItemStack held = inventory.getItem(slot);
            if (held == null || held.isEmpty()) {
                int added = (int) Math.min(left, stackSize);
                inventory.setItem(slot, one.asQuantity(added));
                left -= added;
            }
        }
        return left;
    }
}
