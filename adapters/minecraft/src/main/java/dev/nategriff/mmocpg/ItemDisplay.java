package dev.nategriff.mmocpg;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The one place a vault item is turned into words a player can act on.
 *
 * <p>Every in-game list used to print a row as {@code Sword (T10) x1}, which
 * names the shape of the thing and nothing else: it cannot tell a plain iron
 * sword from the netherite one the player spent a week enchanting, and a
 * checkout list of three identical {@code Sword} rows is not a list a player
 * can choose from. This builds the missing half — {@code Enchanted Netherite
 * Sword (Sharpness V, Unbreaking III)} — from the fields the vault already
 * sends (issue #24).
 *
 * <h2>Why this mirrors {@code dashboard/src/itemDisplay.ts} case for case</h2>
 *
 * <p>The dashboard and this mod describe the <em>same</em> vault rows, so the
 * two have to agree on what an item is called or the player is left doing the
 * translation themselves — which is the whole complaint issue #24 opened with.
 * There is no shared code to lean on across a Go/TypeScript/Java split, so the
 * agreement is maintained the only way it can be: the same rules, in the same
 * order, with {@code ItemDisplayTest} and {@code itemDisplay.test.ts} carrying
 * the same cases. A change to one is a change to both.
 *
 * <h2>Why the tier is not in here</h2>
 *
 * <p>Every call site renders {@code T<tier>} itself, next to the name rather
 * than inside it. The tier is the one number that survives the trip to another
 * game, so it reads as a badge on the row and not as part of what the item is
 * called; folding it in here would also make it impossible for a view to place
 * it anywhere else.
 *
 * <h2>Why this is not in the {@code gui} package</h2>
 *
 * <p>It is pure string work over a DTO — no widgets, no font, no screen — so it
 * tests under plain JUnit with no game bootstrap at all, and both
 * {@code MyVaultTab} and {@code CheckoutTab} can share it without either owning
 * it.
 */
public final class ItemDisplay {
    /**
     * An enchantment tag is {@code enchant:<id>:<level>} with a bare path for
     * the id ({@code sharpness}, not {@code minecraft:sharpness}) — see
     * {@link InventoryScanner}'s note on why the namespace is stripped on the
     * way in, which is exactly what makes this split land on three parts.
     *
     * <p>These constants live here rather than on the one class that happens to
     * have needed them first because two unrelated readers now parse the same
     * tags: this formatter and {@code CheckoutTab.enchantmentsOverride}. Two
     * copies of "what a tag looks like" is two chances to fix a bug in only one
     * of them.
     */
    public static final String ENCHANT_TAG_PREFIX = "enchant:";
    /** @see #ENCHANT_TAG_PREFIX */
    public static final int ENCHANT_TAG_PARTS = 3;

    /**
     * {@code ItemEnchantments}'s level codec is {@code Codec.intRange(1, 255)},
     * so 1 is the lowest level the vault can legitimately be holding: a tag
     * claiming 0 or less is malformed and is dropped rather than rendered as an
     * empty roman numeral.
     */
    public static final int MIN_ENCHANT_LEVEL = 1;
    /**
     * The other end of that codec's range. Used by
     * {@code CheckoutTab.enchantmentsOverride}, which must not emit a level the
     * codec would reject — and deliberately <em>not</em> used here; see
     * {@link #readEnchantments} for why a display drops less than a command
     * does.
     */
    public static final int MAX_ENCHANT_LEVEL = 255;

    /**
     * Roman numerals run out at 3999: there is no additive way to write 4000
     * with this symbol set. Unreachable from real data given
     * {@link #MAX_ENCHANT_LEVEL}, but a corrupt or future-format tag has to
     * degrade to something readable instead of looping or emitting a wall of
     * {@code M}s.
     */
    private static final int MAX_ROMAN = 3999;

    private static final int[] ROMAN_VALUES = {1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1};
    private static final String[] ROMAN_SYMBOLS =
        {"M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I"};

    private ItemDisplay() {}

    /**
     * The human-readable name for a vault item: {@code Netherite Sword},
     * {@code Enchanted Netherite Sword (Sharpness V, Unbreaking III)}, or just
     * {@code Coal}.
     *
     * <p>Mirrors {@code formatItemName} in {@code dashboard/src/itemDisplay.ts}.
     * Nothing here can throw or print {@code "null"}: this runs inside a render
     * pass, where an exception costs the whole screen, and every field it reads
     * arrives through Gson and so can legitimately be absent.
     */
    public static String name(VaultApiClient.CanonicalItem item) {
        if (item == null) {
            return "";
        }
        String base = baseName(item.material(), item.subcategory());
        List<String> enchantments = readEnchantments(item.tags());
        if (enchantments.isEmpty()) {
            return base;
        }
        return "Enchanted " + base + " (" + String.join(", ", enchantments) + ")";
    }

    /**
     * {@code <Material> <Subcategory>}, or whichever of the two is actually
     * there. The TypeScript side tests {@code item.material} for truthiness, so
     * an empty string means "no material" over there and has to mean the same
     * here — otherwise the identical row renders with a leading space in game
     * and without one in the browser.
     */
    private static String baseName(String material, String subcategory) {
        boolean hasMaterial = material != null && !material.isEmpty();
        boolean hasSubcategory = subcategory != null && !subcategory.isEmpty();
        if (hasMaterial && hasSubcategory) {
            return material + " " + subcategory;
        }
        if (hasMaterial) {
            return material;
        }
        return hasSubcategory ? subcategory : "";
    }

    /**
     * Reads the {@code enchant:<id>:<level>} tags off an item, in tag order.
     *
     * <p>Malformed tags are skipped one at a time rather than failing the whole
     * name, and the skip conditions are deliberately
     * {@code CheckoutTab.enchantmentsOverride}'s: same three-part split, same
     * {@link Integer#parseInt} with the {@link NumberFormatException} caught,
     * same explicit empty-id check (which is not redundant there —
     * {@code Identifier.isValidPath("")} is vacuously true, so {@code
     * enchant::5} would otherwise survive). One bad tag costs one enchantment,
     * on both sides.
     *
     * <p>The one condition this does <em>not</em> share is
     * {@link #MAX_ENCHANT_LEVEL}, and the difference is the point rather than
     * drift. {@code enchantmentsOverride} is building a {@code give} command, so
     * a level the codec rejects fails the whole component parse and the player
     * gets nothing — dropping it is the only safe move. Here the output is a
     * label: a level the vault should not be holding is still a level the vault
     * <em>is</em> holding, and silently describing that item as unenchanted
     * would hide the anomaly from the only person who could report it. It
     * degrades to {@code Lv <n>} instead, exactly as the TypeScript side does.
     */
    private static List<String> readEnchantments(List<String> tags) {
        if (tags == null) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (String tag : tags) {
            if (tag == null || !tag.startsWith(ENCHANT_TAG_PREFIX)) {
                continue;
            }
            String[] parts = tag.split(":");
            if (parts.length != ENCHANT_TAG_PARTS) {
                continue;
            }
            if (parts[1].isEmpty()) {
                continue;
            }
            int level;
            try {
                level = Integer.parseInt(parts[2]);
            } catch (NumberFormatException e) {
                // Also the ceiling on how large a level this can describe at
                // all: a tag past Integer.MAX_VALUE is dropped rather than
                // rendered, which is a difference from the TypeScript side no
                // real payload can reach (the vault writes what the codec
                // allows, and that stops at 255).
                continue;
            }
            if (level < MIN_ENCHANT_LEVEL) {
                continue;
            }
            names.add(humanizeEnchantmentId(parts[1]) + " " + formatEnchantmentLevel(level));
        }
        return names;
    }

    /**
     * Turns a bare enchantment id into a readable name: {@code fire_protection}
     * becomes {@code Fire Protection}.
     *
     * <p>A generic transform rather than a lookup table, on purpose. Every
     * vanilla id is already snake_case English, and enchantments are
     * datapack-driven — a table would have to be extended for every modded or
     * datapack enchantment the vault ever sees, and would render the ones it did
     * not know about as nothing at all.
     *
     * <p>{@link Locale#ROOT} on both case conversions, not the default locale:
     * on a Turkish client {@code "i".toUpperCase()} is {@code "İ"}, which would
     * make the same item read differently depending on the player's system
     * settings.
     */
    private static String humanizeEnchantmentId(String id) {
        StringBuilder out = new StringBuilder(id.length());
        for (String word : id.split("_")) {
            if (word.isEmpty()) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append(' ');
            }
            out.append(Character.toUpperCase(word.charAt(0)))
                .append(word.substring(1).toLowerCase(Locale.ROOT));
        }
        return out.toString();
    }

    /**
     * Renders a level as a roman numeral the way the game's own tooltips do,
     * falling back to {@code Lv <n>} for anything the numerals cannot express.
     * Never throws and always terminates — see {@link #MAX_ROMAN}.
     */
    private static String formatEnchantmentLevel(int level) {
        if (level < MIN_ENCHANT_LEVEL || level > MAX_ROMAN) {
            return "Lv " + level;
        }
        StringBuilder out = new StringBuilder();
        int remaining = level;
        for (int i = 0; i < ROMAN_VALUES.length; i++) {
            while (remaining >= ROMAN_VALUES[i]) {
                out.append(ROMAN_SYMBOLS[i]);
                remaining -= ROMAN_VALUES[i];
            }
        }
        return out.toString();
    }
}
