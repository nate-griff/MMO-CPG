package dev.nategriff.mmocpg;

import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.ItemEnchantments;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** What the vault can hold of an item stack. Runs on the client and on a dedicated server. */
public final class StackRules {
    private StackRules() {}

    /** Whether a slot holds worn equipment. The offhand is held, not worn. */
    public static boolean isWornSlot(int slotIndex) {
        return slotIndex >= Inventory.INVENTORY_SIZE && slotIndex != Inventory.SLOT_OFFHAND;
    }

    /**
     * What a stack carries that the vault does not store, such as a custom name,
     * armor trim or contents, or {@code null} if it would come back as it is. The
     * mod never removes such a stack. Only damage and vanilla enchantments are
     * stored; the anvil's repair cost is dropped on purpose, since losing it
     * only helps the player.
     */
    public static String dataNotKept(ItemStack stack) {
        // Both what the stack sets and what it takes away from the item's own.
        var patch = stack.getComponentsPatch().split();
        List<DataComponentType<?>> changed = new ArrayList<>(patch.added().keySet());
        changed.addAll(patch.removed());
        for (DataComponentType<?> type : changed) {
            if (type != DataComponents.DAMAGE && type != DataComponents.ENCHANTMENTS
                && type != DataComponents.REPAIR_COST) {
                return String.valueOf(BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(type))
                    .replace("minecraft:", "").replace('_', ' ');
            }
        }
        for (var entry : EnchantmentHelper.getEnchantmentsForCrafting(stack).entrySet()) {
            // An enchantment is stored by its path alone, and comes back as vanilla.
            if (!entry.getKey().unwrapKey().map(key -> "minecraft".equals(key.identifier().getNamespace()))
                .orElse(false)) {
                return "modded enchantment";
            }
        }
        return null;
    }

    /** Equality of two scans of a stack, ignoring the order of its enchantments. */
    public static boolean sameStack(VaultApiClient.ImportItem a, VaultApiClient.ImportItem b) {
        return a != null && b != null
            && a.nativeItemId().equals(b.nativeItemId())
            && a.quantity() == b.quantity()
            && Objects.equals(a.currentDurability(), b.currentDurability())
            && Objects.equals(a.maxDurability(), b.maxDurability())
            && new HashSet<>(a.enchantments()).equals(new HashSet<>(b.enchantments()));
    }

    /** A stack as the vault's import call describes it. */
    public static VaultApiClient.ImportItem toImportItem(ItemStack stack) {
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
}
