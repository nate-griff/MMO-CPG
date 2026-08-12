package dev.nategriff.mmocpg;

import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.player.Inventory;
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
 * <p>Removal, by contrast, is deliberately <em>not</em> a local mutation — see
 * {@link #removeImportedStack} for why a client-only mod has to go through the
 * server to empty a slot.
 *
 * <p>Note on naming: Minecraft 26.2 ships unobfuscated using Mojang's own
 * package/class names, so this reads {@code net.minecraft.client.player.LocalPlayer}
 * / {@code net.minecraft.world.entity.player.Inventory} /
 * {@code net.minecraft.world.item.ItemStack}, not the Yarn-community names
 * ({@code ClientPlayerEntity}, {@code PlayerInventory},
 * {@code net.minecraft.item.ItemStack}) older Fabric docs use.
 */
public class InventoryScanner {
    private InventoryScanner() {}

    /**
     * A scanned inventory stack paired with the raw inventory slot it came
     * from. {@code slotIndex} is a local-only concept used to call
     * back into {@link #removeImportedStack(LocalPlayer, int)} for exactly the
     * stack that was imported — it is not part of {@link VaultApiClient.ImportItem}
     * because that type is a wire-format DTO serialized into the HTTP
     * request body sent to the vault, and a local slot index has no
     * business going over the network.
     */
    public record ScannedStack(int slotIndex, VaultApiClient.ImportItem item) {}

    public static List<ScannedStack> scanForImport(LocalPlayer player) {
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

    /**
     * Called once per successfully-imported stack, right after the vault confirms
     * the mint, to destroy the physical item now that the vault owns it.
     *
     * <h2>Why this sends a command instead of just emptying the stack</h2>
     *
     * <p>This mod is {@code "environment": "client"} (see {@code fabric.mod.json}) —
     * it has no server-side half, not even in singleplayer, where the integrated
     * server is a logically separate environment reached over the ordinary network
     * protocol. {@link LocalPlayer}'s inventory is the client's own prediction and
     * rendering copy; the authoritative stacks live on the server's
     * {@code ServerPlayer}. Mutating the client copy directly (the old
     * {@code getItem(slot).setCount(0)}) never reaches the server, so the next
     * routine server-to-client inventory sync — which happens on almost any player
     * action — silently restores the stack. The item would come back while the
     * vault kept the minted copy: a permanent duplication, the exact failure the
     * whole checkout/import flow exists to prevent.
     *
     * <p>So the removal is routed through the server the same way a player typing
     * into chat does it: {@code LocalPlayer.connection} is a public
     * {@code ClientPacketListener} whose {@code sendCommand(String)} is what
     * {@code ChatScreen} calls for any message starting with {@code /} (passing
     * {@code msg.substring(1)}), which is why the string built below carries no
     * leading slash. The server parses and executes it against the real
     * {@code ServerPlayer} and broadcasts the resulting container change back, so
     * the slot is genuinely, authoritatively empty.
     *
     * <p>Note this inherits vanilla's permission gate: {@code /item} is registered
     * with {@code Commands.LEVEL_GAMEMASTERS}, so it only takes effect where the
     * player has permission level 2 (cheats enabled in singleplayer, op on a
     * server). Where it does not, the removal simply does not happen and the
     * server's state is untouched — no silent local desync.
     *
     * @param slotIndex a raw {@link Inventory} index as produced by
     *                  {@link #scanForImport}, translated to the command
     *                  argument's own slot-name scheme by {@link #commandSlotName}
     * @param useNamespacedCommands see {@link dev.nategriff.mmocpg.VaultConfig#load}
     *                              — {@code false} on vanilla, {@code true} only
     *                              for a Bukkit-family server with a plugin
     *                              shadowing {@code /item}
     */
    public static void removeImportedStack(LocalPlayer player, int slotIndex, boolean useNamespacedCommands) {
        player.connection.sendCommand(buildRemoveCommand(slotIndex, useNamespacedCommands));
    }

    /**
     * Builds {@link #removeImportedStack}'s command string without sending it,
     * so its exact grammar is testable the same way {@code CheckoutTab.buildGiveCommand}
     * is — the {@code minecraft:} prefix toggle is otherwise unverifiable
     * without a live server. {@code minecraft:air} in the {@code with} argument
     * is a resource-location item id, not a command name, so it stays
     * namespaced unconditionally regardless of {@code useNamespacedCommands}.
     */
    static String buildRemoveCommand(int slotIndex, boolean useNamespacedCommands) {
        String itemCommandName = useNamespacedCommands ? "minecraft:item" : "item";
        return itemCommandName + " replace entity @s " + commandSlotName(slotIndex) + " with minecraft:air";
    }

    /**
     * Translates a raw {@link Inventory} slot index (0-42) into the slot name the
     * {@code /item} command's slot argument expects.
     *
     * <p>The two schemes are not the same numbering, and treating them as one is
     * the easy way to delete the wrong item. {@code Inventory} builds its
     * {@code EQUIPMENT_SLOT_MAPPING} from {@code EquipmentSlot.getIndex(36)} for
     * the four armour slots plus hardcoded 40/41/42 for offhand/body/saddle, while
     * the command argument's names come from {@code SlotRanges}, which feeds the
     * same {@code getIndex(base)} formula entirely different bases (98 for
     * {@code weapon.*}, 100 for {@code armor.*}, 105 for {@code armor.body}, 106
     * for {@code saddle}). Only the flat 0-35 storage range happens to agree
     * numerically, because {@code SlotRanges} registers {@code container.N} at
     * offset 0.
     *
     * @throws IllegalArgumentException if the index is outside the range this
     *         mapping was verified against. Deliberately loud rather than falling
     *         through to {@code "container." + slotIndex}: {@code container.} is
     *         registered all the way up to 53, so a future version that grows
     *         {@code Inventory} past 42 would otherwise quietly point the command
     *         at some unrelated slot and destroy the wrong stack.
     */
    private static String commandSlotName(int slotIndex) {
        return switch (slotIndex) {
            case 36 -> "armor.feet";   // EquipmentSlot.FEET.getIndex(36)
            case 37 -> "armor.legs";   // EquipmentSlot.LEGS.getIndex(36)
            case 38 -> "armor.chest";  // EquipmentSlot.CHEST.getIndex(36)
            case 39 -> "armor.head";   // EquipmentSlot.HEAD.getIndex(36)
            case Inventory.SLOT_OFFHAND -> "weapon.offhand";
            case Inventory.SLOT_BODY_ARMOR -> "armor.body";
            case Inventory.SLOT_SADDLE -> "saddle";
            default -> {
                if (slotIndex < 0 || slotIndex >= Inventory.INVENTORY_SIZE) {
                    throw new IllegalArgumentException("unmapped inventory slot index: " + slotIndex);
                }
                yield "container." + slotIndex;
            }
        };
    }
}
