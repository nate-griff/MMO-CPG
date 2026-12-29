package dev.nategriff.mmocpg.server;

import dev.nategriff.mmocpg.StackRules;
import dev.nategriff.mmocpg.VaultApiClient;

/**
 * One stack as the server sees it.
 *
 * @param dataKept whether the vault can keep everything on it
 * @param worn     whether the slot holds worn equipment
 */
public record StackView(
    int slot, String nativeItemId, int count, boolean dataKept, boolean worn, VaultApiClient.ImportItem item
) {
    boolean isStill(StackView seen) {
        return dataKept && slot == seen.slot && StackRules.sameStack(item, seen.item);
    }

    boolean enchanted() {
        return item.enchantments() != null && !item.enchantments().isEmpty();
    }
}
