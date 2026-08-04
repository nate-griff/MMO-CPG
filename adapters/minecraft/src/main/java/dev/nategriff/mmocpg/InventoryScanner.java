package dev.nategriff.mmocpg;

import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.ItemEnchantments;

import java.util.ArrayList;
import java.util.List;

/**
 * Reads a player's live inventory into ImportItem candidates the vault's
 * catalog can look up. Scanning is driven by {@link Inventory#getContainerSize()},
 * which covers every slot in the player's {@code Inventory} container (main
 * inventory plus whatever equipment slots that container exposes on the
 * running game version) — no ender chest, per the spec's stated Phase 1
 * scope. The exact slot count and layout are whatever the current Minecraft
 * version defines, not enumerated here, since that has changed across
 * versions before; any index without a real stack safely comes back as
 * {@code ItemStack.EMPTY} and is skipped, so the loop stays correct even if
 * it does again.
 *
 * <p>Note on naming: Minecraft 26.2 ships unobfuscated using Mojang's own
 * package/class names, so this reads {@code net.minecraft.world.entity.player.Player}
 * / {@code Inventory} / {@code net.minecraft.world.item.ItemStack}, not the
 * Yarn-community names ({@code PlayerEntity}, {@code PlayerInventory},
 * {@code net.minecraft.item.ItemStack}) older Fabric docs use.
 */
public class InventoryScanner {
    private InventoryScanner() {}

    /**
     * A scanned inventory stack paired with the raw inventory slot it came
     * from. {@code slotIndex} is a client-side-only concept used to call
     * back into {@link #removeImportedStack(Player, int)} for exactly the
     * stack that was imported — it is not part of {@link VaultApiClient.ImportItem}
     * because that type is a wire-format DTO serialized into the HTTP
     * request body sent to the vault, and a local slot index has no
     * business going over the network.
     */
    public record ScannedStack(int slotIndex, VaultApiClient.ImportItem item) {}

    public static List<ScannedStack> scanForImport(Player player) {
        List<ScannedStack> results = new ArrayList<>();
        Inventory inventory = player.getInventory();
        for (int i = 0; i < inventory.getContainerSize(); i++) {
            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty()) {
                continue;
            }
            results.add(new ScannedStack(i, toImportItem(stack)));
        }
        return results;
    }

    private static VaultApiClient.ImportItem toImportItem(ItemStack stack) {
        String nativeItemId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();

        Long currentDurability = null;
        Long maxDurability = null;
        if (stack.isDamageableItem()) {
            maxDurability = (long) stack.getMaxDamage();
            currentDurability = maxDurability - stack.getDamageValue();
        }

        List<VaultApiClient.EnchantmentReport> enchantments = new ArrayList<>();
        ItemEnchantments itemEnchantments = EnchantmentHelper.getEnchantmentsForCrafting(stack);
        for (var entry : itemEnchantments.entrySet()) {
            Holder<Enchantment> holder = entry.getKey();
            int level = entry.getIntValue();
            // .getPath() (not .toString()) — the vault stores/parses tags as
            // "enchant:<id>:<level>" (see the spec's tag format and Task 7's
            // fmt.Sprintf), a bare path like "sharpness" with no "minecraft:"
            // namespace prefix, or a real enchantment's tag would parse back
            // into 4 colon-separated parts instead of 3 in Task 20's claim
            // logic. Identifier.of("sharpness") defaults to the "minecraft"
            // namespace on the way back in, so round-tripping the bare path
            // loses nothing for vanilla enchantments.
            ResourceKey<Enchantment> key = holder.unwrapKey().orElseThrow();
            Identifier identifier = key.identifier();
            enchantments.add(new VaultApiClient.EnchantmentReport(identifier.getPath(), level));
        }

        return new VaultApiClient.ImportItem(nativeItemId, stack.getCount(), currentDurability, maxDurability, enchantments);
    }

    /** Called once per successfully-imported stack, right after the vault confirms the mint. */
    public static void removeImportedStack(Player player, int slotIndex) {
        player.getInventory().getItem(slotIndex).setCount(0);
    }
}
