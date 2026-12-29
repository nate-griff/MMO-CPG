import { describe, it, expect } from "vitest";
import { formatItemName, spaceWords, type DisplayableItem } from "./itemDisplay";

function item(overrides: Partial<DisplayableItem> = {}): DisplayableItem {
  return { subcategory: "Sword", tags: [], ...overrides };
}

describe("spaceWords", () => {
  it("splits a stored name into words", () => {
    expect(spaceWords("AcaciaLog")).toBe("Acacia Log");
    expect(spaceWords("PaleOakPlanks")).toBe("Pale Oak Planks");
  });

  it("leaves a single word and an already spaced name alone", () => {
    expect(spaceWords("Coal")).toBe("Coal");
    expect(spaceWords("Netherite Sword")).toBe("Netherite Sword");
  });
});

describe("formatItemName", () => {
  it("uses the bare subcategory when the item has no material", () => {
    expect(formatItemName(item({ subcategory: "Coal" }))).toBe("Coal");
  });

  it("puts the material in front of the subcategory", () => {
    expect(formatItemName(item({ subcategory: "Sword", material: "Netherite" }))).toBe(
      "Netherite Sword",
    );
  });

  it("marks a single enchantment and names it with a roman numeral level", () => {
    expect(
      formatItemName(
        item({ subcategory: "Sword", material: "Netherite", tags: ["enchant:sharpness:5"] }),
      ),
    ).toBe("Enchanted Netherite Sword (Sharpness V)");
  });

  it("lists multiple enchantments in tag order", () => {
    expect(
      formatItemName(
        item({
          subcategory: "Sword",
          material: "Netherite",
          tags: ["enchant:sharpness:5", "enchant:unbreaking:3"],
        }),
      ),
    ).toBe("Enchanted Netherite Sword (Sharpness V, Unbreaking III)");
  });

  it("humanizes underscored enchantment ids", () => {
    expect(
      formatItemName(
        item({
          subcategory: "Chestplate",
          material: "Diamond",
          tags: ["enchant:fire_protection:4"],
        }),
      ),
    ).toBe("Enchanted Diamond Chestplate (Fire Protection IV)");
  });

  it("skips malformed tags individually without losing the good ones", () => {
    expect(
      formatItemName(
        item({
          subcategory: "Pickaxe",
          material: "Diamond",
          tags: [
            "enchant:sharpness", // too few parts
            "enchant:efficiency:5:extra", // too many parts
            "enchant::3", // empty enchantment id
            "enchant:unbreaking:abc", // non-numeric level
            "enchant:mending:0", // level below the codec's minimum of 1
            "enchant:fortune:2", // the one good tag
          ],
        }),
      ),
    ).toBe("Enchanted Diamond Pickaxe (Fortune II)");
  });

  it("stays unenchanted when every enchantment tag is malformed", () => {
    expect(
      formatItemName(
        item({ subcategory: "Sword", material: "Iron", tags: ["enchant:sharpness", "enchant::"] }),
      ),
    ).toBe("Iron Sword");
  });

  it("ignores tags that are not enchantments", () => {
    expect(
      formatItemName(item({ subcategory: "Coal", tags: ["origin:minecraft", "tradeable"] })),
    ).toBe("Coal");
  });

  it("renders the codec's maximum level as a roman numeral", () => {
    expect(formatItemName(item({ subcategory: "Sword", tags: ["enchant:sharpness:255"] }))).toBe(
      "Enchanted Sword (Sharpness CCLV)",
    );
  });

  it("builds every subtractive pair at the top of the roman range", () => {
    expect(formatItemName(item({ subcategory: "Sword", tags: ["enchant:sharpness:3999"] }))).toBe(
      "Enchanted Sword (Sharpness MMMCMXCIX)",
    );
  });

  it("falls back to a plain level for numbers roman numerals cannot express", () => {
    expect(formatItemName(item({ subcategory: "Sword", tags: ["enchant:sharpness:4000"] }))).toBe(
      "Enchanted Sword (Sharpness Lv 4000)",
    );
    expect(() =>
      formatItemName(item({ subcategory: "Sword", tags: ["enchant:sharpness:99999999"] })),
    ).not.toThrow();
  });

  it("survives a missing tag list", () => {
    // The Go side marshals an empty slice as null, so `tags` can arrive absent
    // even though the TypeScript type says otherwise.
    expect(
      formatItemName({ subcategory: "Coal" } as unknown as DisplayableItem),
    ).toBe("Coal");
  });
});
