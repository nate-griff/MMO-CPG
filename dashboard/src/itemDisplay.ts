import type { CanonicalItem } from "./api";

/**
 * The parts of a {@link CanonicalItem} a display name is built from. Narrower
 * than the full item so callers holding a partial row — and tests — can format a
 * name without inventing an owner id or a stats block.
 */
export type DisplayableItem = Pick<CanonicalItem, "subcategory" | "material" | "tags">;

/** Tags carrying an enchantment look like `enchant:<id>:<level>`. */
const ENCHANT_TAG_PREFIX = "enchant";
const ENCHANT_TAG_PARTS = 3;

/**
 * `ItemEnchantments`'s level codec is `Codec.intRange(1, 255)`, so 1 is the
 * lowest level the vault can legitimately hold. A tag claiming 0 or lower is
 * malformed and gets dropped rather than rendered as an empty roman numeral.
 */
const MIN_ENCHANT_LEVEL = 1;

/**
 * Roman numerals run out at 3999 — there is no additive way to write 4000 with
 * this symbol set. The vault's codec caps levels at 255 so this is unreachable
 * with real data, but a corrupt or future-format tag must degrade to something
 * readable instead of silently producing garbage.
 */
const MAX_ROMAN = 3999;

const ROMAN_NUMERALS: ReadonlyArray<readonly [number, string]> = [
  [1000, "M"],
  [900, "CM"],
  [500, "D"],
  [400, "CD"],
  [100, "C"],
  [90, "XC"],
  [50, "L"],
  [40, "XL"],
  [10, "X"],
  [9, "IX"],
  [5, "V"],
  [4, "IV"],
  [1, "I"],
];

/**
 * Renders a positive integer as a roman numeral, falling back to `Lv <n>` for
 * anything outside the range the numerals can express. Never throws: an
 * unreadable level is still better than a crashed item list.
 */
export function formatEnchantmentLevel(level: number): string {
  if (!Number.isInteger(level) || level < MIN_ENCHANT_LEVEL || level > MAX_ROMAN) {
    return `Lv ${level}`;
  }
  let remaining = level;
  let out = "";
  for (const [value, numeral] of ROMAN_NUMERALS) {
    while (remaining >= value) {
      out += numeral;
      remaining -= value;
    }
  }
  return out;
}

/**
 * Turns a bare enchantment id into a readable name: `fire_protection` becomes
 * `Fire Protection`. Deliberately a generic transform rather than a lookup
 * table — every vanilla id is already snake_case English, and a table would
 * need maintenance for every datapack enchantment the vault ever sees.
 */
function humanizeEnchantmentId(id: string): string {
  return id
    .split("_")
    .filter((word) => word.length > 0)
    .map((word) => word.charAt(0).toUpperCase() + word.slice(1).toLowerCase())
    .join(" ");
}

/**
 * Reads the `enchant:<id>:<level>` tags off an item, in tag order.
 *
 * Malformed tags are skipped one at a time rather than failing the whole name —
 * the same posture the mod's {@code CheckoutTab.enchantmentsOverride} takes when
 * building a give command: one bad tag should cost one enchantment, not the
 * entire row.
 */
function readEnchantments(tags: readonly string[]): string[] {
  const names: string[] = [];
  for (const tag of tags) {
    if (typeof tag !== "string") continue;
    const parts = tag.split(":");
    if (parts.length !== ENCHANT_TAG_PARTS) continue;
    if (parts[0] !== ENCHANT_TAG_PREFIX) continue;
    const id = parts[1];
    if (id.length === 0) continue;
    // Strict digits rather than Number(): " 5" and "5.5" both coerce happily and
    // neither is a level the vault could have written.
    if (!/^\d+$/.test(parts[2])) continue;
    const level = Number(parts[2]);
    if (level < MIN_ENCHANT_LEVEL) continue;
    names.push(`${humanizeEnchantmentId(id)} ${formatEnchantmentLevel(level)}`);
  }
  return names;
}

/**
 * Puts the spaces back into a stored name for display: `AcaciaLog` reads
 * `Acacia Log`. Only for showing it; the vault matches the stored form exactly,
 * so requests and editable fields must keep it.
 */
export function spaceWords(name: string): string {
  return name.replace(/(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])/g, " ");
}

/**
 * Builds the human-readable name for a vault item, e.g. `Netherite Sword`,
 * `Enchanted Netherite Sword (Sharpness V, Unbreaking III)`, or just `Coal`.
 *
 * Tier is deliberately *not* folded in here: it is a cross-game concept that
 * every call site renders as its own badge, so keeping it out leaves each view
 * free to place it where it reads best.
 */
export function formatItemName(item: DisplayableItem): string {
  const base = spaceWords(item.material ? `${item.material} ${item.subcategory}` : item.subcategory);
  const enchantments = Array.isArray(item.tags) ? readEnchantments(item.tags) : [];
  if (enchantments.length === 0) return base;
  return `Enchanted ${base} (${enchantments.join(", ")})`;
}
