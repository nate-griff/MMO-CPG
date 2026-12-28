package dev.nategriff.mmocpg;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The Java half of issue #24's shared item-name format.
 *
 * <p>Case for case the same file as {@code dashboard/src/itemDisplay.test.ts},
 * and deliberately so: the dashboard and the mod describe the same vault rows,
 * so a player who reads "Enchanted Netherite Sword (Sharpness V)" in the browser
 * has to read exactly that in game. Anything the two sides format differently is
 * a bug in whichever one drifted, and these assertions are the only thing that
 * would catch it — there is no shared code between them to lean on.
 *
 * <p>Needs no game: {@link ItemDisplay} is pure string work over a DTO, which is
 * why it lives outside the {@code gui} package in the first place.
 */
class ItemDisplayTest {
    /**
     * Everything except the three fields a name is built from is filler —
     * {@link ItemDisplay} must never reach for the rest, and the tier assertion
     * below is what pins that.
     */
    private static VaultApiClient.CanonicalItem item(String subcategory, String material, List<String> tags) {
        return new VaultApiClient.CanonicalItem(
            "item-1", "Weapon", subcategory, 10, material, tags, 1, "Stored");
    }

    @Test
    void usesTheBareSubcategoryWhenTheItemHasNoMaterial() {
        assertEquals("Coal", ItemDisplay.name(item("Coal", null, List.of())));
    }

    @Test
    void putsTheMaterialInFrontOfTheSubcategory() {
        assertEquals("Netherite Sword", ItemDisplay.name(item("Sword", "Netherite", List.of())));
    }

    @Test
    void marksASingleEnchantmentAndNamesItWithARomanNumeralLevel() {
        assertEquals("Enchanted Netherite Sword (Sharpness V)",
            ItemDisplay.name(item("Sword", "Netherite", List.of("enchant:sharpness:5"))));
    }

    @Test
    void listsMultipleEnchantmentsInTagOrder() {
        assertEquals("Enchanted Netherite Sword (Sharpness V, Unbreaking III)",
            ItemDisplay.name(item("Sword", "Netherite",
                List.of("enchant:sharpness:5", "enchant:unbreaking:3"))));
    }

    /** A generic transform, not a lookup table — see {@link ItemDisplay}'s note on datapack enchantments. */
    @Test
    void humanizesUnderscoredEnchantmentIds() {
        assertEquals("Enchanted Diamond Chestplate (Fire Protection IV)",
            ItemDisplay.name(item("Chestplate", "Diamond", List.of("enchant:fire_protection:4"))));
    }

    /**
     * One bad tag costs one enchantment, never the whole name — the same posture
     * {@code CheckoutTab.enchantmentsOverride} takes when it builds a give
     * command, and the same list of malformations the TypeScript test uses.
     */
    @Test
    void skipsMalformedTagsIndividuallyWithoutLosingTheGoodOnes() {
        assertEquals("Enchanted Diamond Pickaxe (Fortune II)",
            ItemDisplay.name(item("Pickaxe", "Diamond", List.of(
                "enchant:sharpness",            // too few parts
                "enchant:efficiency:5:extra",   // too many parts
                "enchant::3",                   // empty enchantment id
                "enchant:unbreaking:abc",       // non-numeric level
                "enchant:mending:0",            // level below the codec's minimum of 1
                "enchant:fortune:2"             // the one good tag
            ))));
    }

    @Test
    void staysUnenchantedWhenEveryEnchantmentTagIsMalformed() {
        assertEquals("Iron Sword",
            ItemDisplay.name(item("Sword", "Iron", List.of("enchant:sharpness", "enchant::"))));
    }

    @Test
    void ignoresTagsThatAreNotEnchantments() {
        assertEquals("Coal", ItemDisplay.name(item("Coal", null, List.of("origin:minecraft", "tradeable"))));
    }

    /** {@code ItemEnchantments}'s level codec is {@code Codec.intRange(1, 255)}, so 255 is reachable. */
    @Test
    void rendersTheCodecsMaximumLevelAsARomanNumeral() {
        assertEquals("Enchanted Sword (Sharpness CCLV)",
            ItemDisplay.name(item("Sword", null, List.of("enchant:sharpness:255"))));
    }

    @Test
    void buildsEverySubtractivePairAtTheTopOfTheRomanRange() {
        assertEquals("Enchanted Sword (Sharpness MMMCMXCIX)",
            ItemDisplay.name(item("Sword", null, List.of("enchant:sharpness:3999"))));
    }

    /**
     * Roman numerals stop at 3999. A tag past that cannot come from this game,
     * but a corrupt or future-format one must still degrade to something
     * readable rather than looping, throwing, or emitting a wall of {@code M}s.
     */
    @Test
    void fallsBackToAPlainLevelForNumbersRomanNumeralsCannotExpress() {
        assertEquals("Enchanted Sword (Sharpness Lv 4000)",
            ItemDisplay.name(item("Sword", null, List.of("enchant:sharpness:4000"))));
        assertDoesNotThrow(() -> ItemDisplay.name(item("Sword", null, List.of("enchant:sharpness:99999999"))));
    }

    /** Gson leaves an omitted array null — the vault's Go side marshals an empty slice that way. */
    @Test
    void survivesAMissingTagList() {
        assertEquals("Coal", ItemDisplay.name(item("Coal", null, null)));
    }

    /** And an omitted string, which would otherwise print the four characters "null". */
    @Test
    void neverPrintsTheWordNullForAnAbsentField() {
        assertFalse(ItemDisplay.name(item(null, "Netherite", List.of())).contains("null"));
        assertFalse(ItemDisplay.name(item(null, null, List.of())).contains("null"));
        assertEquals("", ItemDisplay.name(null));
    }

    /**
     * The TypeScript side tests {@code item.material} for truthiness, so an
     * empty string there means "no material". A Java {@code ""} has to mean the
     * same thing or the two sides would render the same row differently — this
     * one with a leading space.
     */
    @Test
    void treatsAnEmptyMaterialAsNoMaterial() {
        assertEquals("Sword", ItemDisplay.name(item("Sword", "", List.of())));
    }

    /** A null inside the list is a Gson possibility too, and must not take the name down. */
    @Test
    void survivesANullTag() {
        assertEquals("Enchanted Iron Sword (Sharpness V)",
            ItemDisplay.name(item("Sword", "Iron", Arrays.asList(null, "enchant:sharpness:5"))));
    }

    /**
     * Tier is the one thing this must not fold in. It is a cross-game number
     * every call site renders as its own badge ({@code T10}, the item grid's
     * chip), so burying it inside the description would either duplicate it or
     * hide it depending on the view.
     */
    @Test
    void neverIncludesTheTier() {
        String name = ItemDisplay.name(item("Sword", "Netherite", List.of("enchant:sharpness:5")));

        assertEquals("Enchanted Netherite Sword (Sharpness V)", name);
        assertFalse(name.contains("10"), "the item's tier must not appear in its name: " + name);
    }
}
