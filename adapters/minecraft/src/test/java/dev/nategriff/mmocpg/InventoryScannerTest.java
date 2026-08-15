package dev.nategriff.mmocpg;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * Covers {@link InventoryScanner#buildRemoveCommand} and {@link
 * InventoryScanner#buildReduceCommand} (issue #58), the two pieces of this
 * class's command-string logic that are both load-bearing and otherwise
 * unverifiable without a live server — see issue #40 for the former and #58's
 * brief for the latter, including the decompiled-26.2 grammar evidence {@link
 * InventoryScanner#reduceImportedStack}'s javadoc records. {@code
 * commandSlotName}'s own slot-index mapping is exercised indirectly here
 * (slot 0) but is not the point of this test class.
 *
 * <p>No {@code Bootstrap.bootStrap()} or real {@code ItemStack} is needed for
 * the reduce-command tests, unlike {@code CheckoutTabTest}'s equivalent
 * coverage for {@code buildGiveCommand}: {@link VaultApiClient.ImportItem}
 * already carries exact durability and enchantment data (see {@link
 * InventoryScanner#damageOverride(VaultApiClient.ImportItem)}'s and {@link
 * InventoryScanner#enchantmentsOverride(VaultApiClient.ImportItem)}'s own
 * javadoc for why), so there is no reference {@code ItemStack} or
 * registry lookup in the path being tested.
 */
class InventoryScannerTest {

    private static final String COAL = "minecraft:coal";
    private static final String IRON_SWORD = "minecraft:iron_sword";
    private static final String DIAMOND_SWORD = "minecraft:diamond_sword";

    private static VaultApiClient.ImportItem item(
        String nativeItemId, long quantity, Long currentDurability, Long maxDurability,
        List<VaultApiClient.EnchantmentReport> enchantments
    ) {
        return new VaultApiClient.ImportItem(nativeItemId, quantity, currentDurability, maxDurability, enchantments);
    }

    private static VaultApiClient.ImportItem plainItem(String nativeItemId, long quantity) {
        return item(nativeItemId, quantity, null, null, List.of());
    }

    @Test
    void defaultUsesPlainItemCommand() {
        String command = InventoryScanner.buildRemoveCommand(0, false);

        assertEquals("item replace entity @s container.0 with minecraft:air", command);
    }

    @Test
    void namespacedCommandsFlagPrefixesItemWithMinecraft() {
        String command = InventoryScanner.buildRemoveCommand(0, true);

        assertEquals("minecraft:item replace entity @s container.0 with minecraft:air", command);
    }

    /** {@code minecraft:air} is a resource-location item id, not a command name — it never toggles. */
    @Test
    void airArgumentStaysNamespacedRegardlessOfFlag() {
        assertEquals(
            InventoryScanner.buildRemoveCommand(0, false).contains("with minecraft:air"),
            InventoryScanner.buildRemoveCommand(0, true).contains("with minecraft:air")
        );
    }

    // -- buildReduceCommand (issue #58) --------------------------------------

    @Test
    void plainStackableItemGetsNoComponentBracketsInReduceCommand() {
        String command = InventoryScanner.buildReduceCommand(0, plainItem(COAL, 9), 8, false);

        assertEquals("item replace entity @s container.0 with minecraft:coal 8", command);
    }

    @Test
    void namespacedCommandsFlagPrefixesItemInReduceCommand() {
        String command = InventoryScanner.buildReduceCommand(0, plainItem(COAL, 9), 8, true);

        assertEquals("minecraft:item replace entity @s container.0 with minecraft:coal 8", command);
    }

    /**
     * The reported bug's own worked example: x1 against a stack of 9 leaves 8
     * behind, in slot 0.
     */
    @Test
    void reducingASingleUnitOffANineStackLeavesEight() {
        String command = InventoryScanner.buildReduceCommand(0, plainItem(COAL, 9), 8, false);

        assertEquals("item replace entity @s container.0 with minecraft:coal 8", command);
    }

    @Test
    void slotIndexUsesTheSameCommandSlotNameMappingAsRemove() {
        String command = InventoryScanner.buildReduceCommand(36, plainItem(COAL, 9), 8, false);

        assertEquals("item replace entity @s armor.feet with minecraft:coal 8", command);
    }

    /**
     * {@code currentDurability}/{@code maxDurability} are exact integers read
     * straight off the live stack, not a fraction, so this is a plain
     * subtraction rather than the round()-based conversion {@code
     * CheckoutTab.damageOverride} needs for the vault's wire-format fraction.
     */
    @Test
    void damagedItemGetsAbsoluteDamageTaken() {
        String command = InventoryScanner.buildReduceCommand(
            0, item(IRON_SWORD, 1, 125L, 250L, List.of()), 1, false);

        assertEquals("item replace entity @s container.0 with minecraft:iron_sword[minecraft:damage=125] 1", command);
    }

    @Test
    void pristineItemGetsZeroDamage() {
        String command = InventoryScanner.buildReduceCommand(
            0, item(IRON_SWORD, 1, 250L, 250L, List.of()), 1, false);

        assertEquals("item replace entity @s container.0 with minecraft:iron_sword[minecraft:damage=0] 1", command);
    }

    /** A non-damageable item has no damage component, so a null durability pair is dropped, not emitted as 0. */
    @Test
    void nonDamageableItemHasNoDamageComponent() {
        String command = InventoryScanner.buildReduceCommand(0, plainItem(COAL, 9), 8, false);

        assertEquals("item replace entity @s container.0 with minecraft:coal 8", command);
    }

    @Test
    void damageOverrideIsNullWhenDurabilityDataIsAbsent() {
        assertNull(InventoryScanner.damageOverride(plainItem(COAL, 1)));
    }

    /** Same bare id-to-level map syntax {@code CheckoutTab.enchantmentsOverride} verified against 26.2 — no {@code levels} wrapper. */
    @Test
    void enchantedItemUsesBareIdToLevelMap() {
        String command = InventoryScanner.buildReduceCommand(0,
            item(DIAMOND_SWORD, 1, null, null, List.of(new VaultApiClient.EnchantmentReport("sharpness", 5))), 1, false);

        assertEquals(
            "item replace entity @s container.0 with minecraft:diamond_sword[minecraft:enchantments={\"minecraft:sharpness\":5}] 1",
            command);
    }

    @Test
    void multipleEnchantmentsAreCommaSeparated() {
        String command = InventoryScanner.buildReduceCommand(0,
            item(DIAMOND_SWORD, 1, null, null, List.of(
                new VaultApiClient.EnchantmentReport("sharpness", 5),
                new VaultApiClient.EnchantmentReport("unbreaking", 3)
            )), 1, false);

        assertEquals(
            "item replace entity @s container.0 with "
                + "minecraft:diamond_sword[minecraft:enchantments={\"minecraft:sharpness\":5,\"minecraft:unbreaking\":3}] 1",
            command);
    }

    @Test
    void damagedAndEnchantedItemCarriesBothComponents() {
        String command = InventoryScanner.buildReduceCommand(0,
            item(IRON_SWORD, 1, 125L, 250L, List.of(new VaultApiClient.EnchantmentReport("sharpness", 5))), 1, false);

        assertEquals(
            "item replace entity @s container.0 with minecraft:iron_sword"
                + "[minecraft:damage=125,minecraft:enchantments={\"minecraft:sharpness\":5}] 1",
            command);
    }

    @Test
    void enchantmentsOverrideIsNullWhenListIsEmptyOrNull() {
        assertNull(InventoryScanner.enchantmentsOverride(plainItem(COAL, 1)));
        assertNull(InventoryScanner.enchantmentsOverride(item(COAL, 1, null, null, null)));
    }

    /**
     * {@code ItemEnchantments.CODEC}'s {@code LEVEL_CODEC} is {@code
     * Codec.intRange(1, 255)}, mirroring {@code CheckoutTab.enchantmentsOverride}'s
     * identical guard; not a realistic case for data read straight off a live
     * item, but defended anyway since one bad entry would otherwise fail the
     * whole component and take the whole command down with it.
     */
    @Test
    void outOfRangeEnchantmentLevelIsDropped() {
        String command = InventoryScanner.buildReduceCommand(0,
            item(DIAMOND_SWORD, 1, null, null, List.of(
                new VaultApiClient.EnchantmentReport("sharpness", 999),
                new VaultApiClient.EnchantmentReport("unbreaking", 3)
            )), 1, false);

        assertEquals(
            "item replace entity @s container.0 with minecraft:diamond_sword[minecraft:enchantments={\"minecraft:unbreaking\":3}] 1",
            command);
    }

    /** Every entry being unusable must produce no component at all, not an empty {@code minecraft:enchantments={}}. */
    @Test
    void allEnchantmentsUnusableLeavesNoBracketSection() {
        String command = InventoryScanner.buildReduceCommand(0,
            item(DIAMOND_SWORD, 1, null, null, List.of(
                new VaultApiClient.EnchantmentReport("", 5),
                new VaultApiClient.EnchantmentReport(null, 5),
                new VaultApiClient.EnchantmentReport("sharpness", 0)
            )), 1, false);

        assertEquals("item replace entity @s container.0 with minecraft:diamond_sword 1", command);
    }
}
